/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.crash

import com.datadog.android.api.storage.RawBatchEvent
import com.datadog.android.api.storage.datastore.DataStoreHandler
import com.datadog.android.api.storage.datastore.DataStoreReadCallback
import com.datadog.android.api.storage.datastore.DataStoreWriteCallback
import com.datadog.android.core.internal.persistence.Deserializer
import com.datadog.android.core.persistence.Serializer
import com.datadog.android.core.persistence.datastore.DataStoreContent
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.TimeUnit

/**
 * Durable handoff to the regular uploader. The feature datastore uses the SDK's encryption.
 * Each operation includes its asynchronous callbacks, so a second crash cannot overwrite a
 * first one's journal update. Completed identities remain as bounded tombstones.
 */
internal class LateCrashQueue(
    private val store: DataStoreHandler,
    private val key: String,
    private val canWrite: () -> Boolean,
    private val now: () -> Long,
    private val write: (List<RawBatchEvent>, (Boolean) -> Unit) -> Unit
) {
    private val operations = ArrayDeque<() -> Unit>()
    private var revision = 0

    fun resume() = enqueue {
        if (!canWrite()) {
            clear()
            finish()
            return@enqueue
        }
        read { records ->
            if (records == null) {
                finish()
            } else if (records.size() == 0) {
                clear()
                finish()
            } else {
                // Sweep expired data from both generations, including the fallback copy.
                save(records) { firstSaved ->
                    if (!firstSaved) finish() else save(records) { secondSaved ->
                        if (secondSaved) records.entrySet().filter { !it.value.asJsonObject.get("done").asBoolean }
                            .forEach { (id, _) -> submit(id, { null }) {} }
                        finish()
                    }
                }
            }
        }
    }

    fun clear() = enqueue {
        // Deletes and subsequent reads share the datastore's serial persistence executor.
        // removeValue does not invoke its callback when the entry is already absent.
        store.removeValue("$key.0")
        store.removeValue("$key.1")
        finish()
    }

    fun submit(
        id: String,
        prepare: () -> List<RawBatchEvent>?,
        crashedAtMs: Long? = null,
        serverOffsetMs: Long = 0,
        consumed: () -> Unit
    ) = enqueue {
        if (!canWrite()) {
            finish()
        } else {
            read { records ->
                if (records == null) {
                    finish()
                } else {
                    submit(records, id, prepare, crashedAtMs, serverOffsetMs, consumed)
                }
            }
        }
    }

    private fun submit(
        records: JsonObject,
        id: String,
        prepare: () -> List<RawBatchEvent>?,
        crashedAtMs: Long?,
        serverOffsetMs: Long,
        consumed: () -> Unit
    ) {
        val existing = records.getAsJsonObject(id)
        if (existing?.get("done")?.asBoolean == true) {
            consumed()
            finish()
            return
        }
        if (existing != null) {
            deliver(records, id, consumed)
            return
        }
        // Never evict an unacknowledged crash to make room for a new one.
        if (records.size() >= MAX_RECORDS) {
            val oldestDone = records.entrySet().firstOrNull { it.value.asJsonObject.get("done").asBoolean }
            if (oldestDone == null) {
                finish()
                return
            }
            records.remove(oldestDone.key)
        }
        val events = try {
            prepare()
        } catch (_: Exception) {
            finish()
            return
        }
        val record = JsonObject().apply {
            addProperty("created", now())
            crashedAtMs?.let {
                addProperty("crashed_at", it)
                addProperty("offset", serverOffsetMs)
                addProperty("dated_at", if (now() - it > MAX_EVENT_AGE_MS) now() else it)
            }
            addProperty("done", events == null)
            add("events", JsonArray().apply {
                events?.forEach { event ->
                    add(JsonObject().apply {
                        addProperty("data", String(event.data, Charsets.UTF_8))
                        event.metadata.let { addProperty("metadata", String(it, Charsets.UTF_8)) }
                    })
                }
            })
        }
        records.add(id, record)
        save(records) { success ->
            if (!success) finish() else if (events == null) {
                consumed()
                finish()
            } else {
                deliver(records, id, consumed)
            }
        }
    }

    private fun deliver(records: JsonObject, id: String, consumed: () -> Unit) {
        if (!canWrite()) {
            finish()
            return
        }
        val record = records.getAsJsonObject(id)
        val datedAt = record.get("dated_at")?.asLong
        if (datedAt != null && now() - datedAt > MAX_EVENT_AGE_MS) {
            val date = now()
            record.getAsJsonArray("events").forEach { value ->
                val event = value.asJsonObject
                val payload = JsonParser.parseString(event.get("data").asString).asJsonObject
                payload.addProperty("date", date + record.get("offset").asLong)
                if (payload.get("type")?.asString == "error") {
                    payload.add("crash", JsonObject().apply {
                        addProperty("crashed_at_ms", record.get("crashed_at").asLong)
                    })
                }
                event.addProperty("data", payload.toString())
            }
            record.addProperty("dated_at", date)
            save(records) { saved -> if (saved) deliver(records, id, consumed) else finish() }
            return
        }
        val events = records.getAsJsonObject(id).getAsJsonArray("events").map {
            val event = it.asJsonObject
            RawBatchEvent(
                event.get("data").asString.toByteArray(Charsets.UTF_8),
                event.get("metadata")?.asString?.toByteArray(Charsets.UTF_8) ?: byteArrayOf()
            )
        }
        write(events) { success ->
            if (!success) {
                finish()
            } else {
                records.getAsJsonObject(id).apply {
                    addProperty("done", true)
                    add("events", JsonArray())
                }
                save(records) { saved ->
                    if (saved) consumed()
                    finish()
                }
            }
        }
    }

    private fun read(callback: (JsonObject?) -> Unit) {
        // Alternating generations keep the last valid snapshot if a process dies mid-write.
        readSlot("$key.0") { first, firstFailed ->
            readSlot("$key.1") { second, secondFailed ->
                val latest = listOfNotNull(first?.takeUnless { firstFailed }, second?.takeUnless { secondFailed }).maxByOrNull { it.versionCode }
                if (latest == null && (firstFailed || secondFailed)) {
                    callback(null)
                } else {
                    revision = latest?.versionCode ?: 0
                    val records = latest?.data ?: JsonObject()
                    val expired = records.entrySet().filter {
                        now() - it.value.asJsonObject.get("created").asLong > RETENTION_MS
                    }.map { it.key }
                    expired.forEach(records::remove)
                    callback(records)
                }
            }
        }
    }

    private fun readSlot(slot: String, callback: (DataStoreContent<JsonObject>?, Boolean) -> Unit) {
        store.value(slot, callback = object : DataStoreReadCallback<JsonObject> {
            override fun onSuccess(dataStoreContent: DataStoreContent<JsonObject>?) =
                callback(dataStoreContent, dataStoreContent != null && dataStoreContent.data == null)
            override fun onFailure() = callback(null, true)
        }, deserializer = object : Deserializer<String, JsonObject> {
            override fun deserialize(model: String): JsonObject? = try {
                JsonParser.parseString(model).asJsonObject.also { records ->
                    records.entrySet().forEach { (_, value) ->
                        val record = value.asJsonObject
                        record.get("created").asLong
                        record.get("done").asBoolean
                        record.getAsJsonArray("events").forEach { it.asJsonObject.get("data").asString }
                    }
                }
            } catch (_: RuntimeException) {
                null
            }
        })
    }

    private fun save(records: JsonObject, result: (Boolean) -> Unit) {
        revision++
        store.setValue("$key.${revision % 2}", records, version = revision,
            callback = callback(result), serializer = object : Serializer<JsonObject> {
                override fun serialize(model: JsonObject): String = model.toString()
            })
    }

    private fun callback(result: (Boolean) -> Unit) = object : DataStoreWriteCallback {
        override fun onSuccess() = result(true)
        override fun onFailure() = result(false)
    }

    private fun enqueue(operation: () -> Unit) {
        val start = synchronized(operations) {
            operations.addLast(operation)
            operations.size == 1
        }
        if (start) operation()
    }

    private fun finish() {
        val next = synchronized(operations) {
            operations.removeFirst()
            operations.firstOrNull()
        }
        next?.invoke()
    }

    private companion object {
        const val MAX_RECORDS = 8
        val MAX_EVENT_AGE_MS = TimeUnit.HOURS.toMillis(23)
        val RETENTION_MS = TimeUnit.DAYS.toMillis(7)
    }
}
