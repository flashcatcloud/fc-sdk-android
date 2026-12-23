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
import java.util.concurrent.atomic.AtomicBoolean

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
    private val scheduleTimeout: ((() -> Unit) -> (() -> Unit))? = null,
    private val logFailure: (String, Throwable?) -> Unit = { _, _ -> },
    private val write: (List<RawBatchEvent>, (Boolean) -> Unit) -> Unit
) {
    private val operations = ArrayDeque<Operation>()
    private var revision = 0

    fun resume() = enqueue {
        if (!canWrite()) {
            clear()
            finish()
            return@enqueue
        }
        read { records ->
            if (records.size() == 0) {
                clear()
                finish()
            } else {
                // Sweep expired data from both generations, including the fallback copy.
                save(records) { firstSaved ->
                    if (!firstSaved) {
                        finish()
                    } else {
                        save(records) { secondSaved ->
                            if (secondSaved) {
                                records.entrySet().filter { !it.value.asJsonObject.get("done").asBoolean }
                                    .forEach { (id, _) -> submit(id, { null }) {} }
                            }
                            finish()
                        }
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
        alreadyCounted: Boolean = false,
        prepareExpiry: (() -> List<RawBatchEvent>?)? = null,
        consumed: () -> Unit
    ) = enqueue {
        if (!canWrite()) {
            clear()
            finish()
        } else {
            read { records ->
                submit(records, id, prepare, crashedAtMs, serverOffsetMs, alreadyCounted, prepareExpiry, consumed)
            }
        }
    }

    private fun submit(
        records: JsonObject,
        id: String,
        prepare: () -> List<RawBatchEvent>?,
        crashedAtMs: Long?,
        serverOffsetMs: Long,
        alreadyCounted: Boolean,
        prepareExpiry: (() -> List<RawBatchEvent>?)?,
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
                logFailure("Late crash journal is full; retaining the source for retry", null)
                finish()
                return
            }
            records.remove(oldestDone.key)
        }
        val events = try {
            prepare()
        } catch (e: Exception) {
            logFailure("Unable to map late crash; retaining the source for retry", e)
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
            addProperty("already_counted", alreadyCounted)
            add("events", encodeEvents(events))
            if (events != null) prepareExpiry?.invoke()?.let { add("expiry_events", encodeEvents(it)) }
        }
        records.add(id, record)
        save(records) { success ->
            if (!success) {
                finish()
            } else if (events == null) {
                consumed()
                finish()
            } else {
                deliver(records, id, consumed)
            }
        }
    }

    // The view carries the sampling decision, while only the error records foreground state.
    // Read both before renaming either event so delivery order cannot change the result.
    private fun supplementalViewName(events: JsonArray): String? {
        var supplemental = false
        var inForeground: Boolean? = null
        events.forEach { event ->
            val payload = JsonParser.parseString(event.asJsonObject.get("data").asString).asJsonObject
            when (payload.get("type")?.asString) {
                "view" -> supplemental = payload.getAsJsonObject("session")
                    ?.get("sampled_for_error")?.asBoolean == true
                "error" -> inForeground = payload.getAsJsonObject("view")?.get("in_foreground")
                    ?.takeIf { it.isJsonPrimitive }?.asBoolean
            }
        }
        return if (supplemental) LateCrashIdentity.supplementalViewName(inForeground) else null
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
            val events = record.getAsJsonArray("expiry_events") ?: record.getAsJsonArray("events")
            val label = supplementalViewName(events)
            events.forEach { value ->
                LateCrashIdentity.redate(
                    value.asJsonObject,
                    id,
                    date + record.get("offset").asLong,
                    record.get("crashed_at").asLong,
                    record.get("already_counted")?.asBoolean ?: false,
                    label
                )
            }
            record.add("events", events)
            record.remove("expiry_events")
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
        write(
            events,
            guarded { success ->
                if (!success) {
                    finish()
                } else {
                    records.getAsJsonObject(id).apply {
                        addProperty("done", true)
                        add("events", JsonArray())
                        remove("expiry_events")
                    }
                    save(records) { saved ->
                        if (saved) consumed()
                        finish()
                    }
                }
            }
        )
    }

    private fun read(callback: (JsonObject) -> Unit) {
        // Alternating generations keep the last valid snapshot if a process dies mid-write.
        readSlot("$key.0") { first, firstFailed ->
            readSlot("$key.1") { second, secondFailed ->
                val latest = listOfNotNull(
                    first?.takeUnless { firstFailed },
                    second?.takeUnless { secondFailed }
                ).maxByOrNull { it.versionCode }
                // A torn first write (or unreadable encryption) has no fallback generation.
                // Start a new journal so retained sources and future incidents can be retried.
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

    private fun readSlot(slot: String, callback: (DataStoreContent<JsonObject>?, Boolean) -> Unit) {
        val completed = guarded<Pair<DataStoreContent<JsonObject>?, Boolean>> { (content, failed) ->
            callback(content, failed)
        }
        store.value(
            slot,
            callback = object : DataStoreReadCallback<JsonObject> {
                override fun onSuccess(dataStoreContent: DataStoreContent<JsonObject>?) =
                    completed(dataStoreContent to (dataStoreContent != null && dataStoreContent.data == null))
                override fun onFailure() = completed(null to true)
            },
            deserializer = object : Deserializer<String, JsonObject> {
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
            }
        )
    }

    private fun save(records: JsonObject, result: (Boolean) -> Unit) {
        revision++
        store.setValue(
            "$key.${revision % 2}",
            records,
            version = revision,
            callback = callback(result),
            serializer = object : Serializer<JsonObject> {
                override fun serialize(model: JsonObject): String = model.toString()
            }
        )
    }

    private fun callback(result: (Boolean) -> Unit): DataStoreWriteCallback {
        val completed = guarded(result)
        return object : DataStoreWriteCallback {
            override fun onSuccess() = completed(true)
            override fun onFailure() = completed(false)
        }
    }

    private fun encodeEvents(events: List<RawBatchEvent>?): JsonArray = JsonArray().apply {
        events?.forEach { event ->
            add(
                JsonObject().apply {
                    addProperty("data", String(event.data, Charsets.UTF_8))
                    addProperty("metadata", String(event.metadata, Charsets.UTF_8))
                }
            )
        }
    }

    private class Operation(val action: () -> Unit) {
        var finished = false
        var cancelTimeout: (() -> Unit)? = null
    }

    // Every callback belongs to one operation. A timeout or duplicate/late callback must never
    // acknowledge a crash, change the journal, or remove the next operation from the queue.
    private fun <T> guarded(callback: (T) -> Unit): (T) -> Unit {
        val operation = synchronized(operations) { operations.first() }
        val called = AtomicBoolean(false)
        return { value ->
            if (called.compareAndSet(false, true)) run(operation) { callback(value) }
        }
    }

    private fun run(operation: Operation, action: () -> Unit) = synchronized(operation) {
        if (!operation.finished) {
            try {
                action()
            } catch (e: Exception) {
                logFailure("Late crash operation failed; retaining data for retry", e)
                finish(operation)
            }
        }
    }

    private fun enqueue(action: () -> Unit) {
        val operation = Operation(action)
        val start = synchronized(operations) {
            operations.addLast(operation)
            operations.size == 1
        }
        if (start) start(operation)
    }

    private fun start(operation: Operation) = run(operation) {
        operation.cancelTimeout = scheduleTimeout?.invoke {
            run(operation) {
                logFailure("Late crash operation timed out; retaining data for retry", null)
                finish(operation)
            }
        }
        if (!operation.finished) operation.action()
    }

    private fun finish(operation: Operation = synchronized(operations) { operations.first() }) {
        val next = synchronized(operation) {
            if (operation.finished) return
            operation.finished = true
            runCatching { operation.cancelTimeout?.invoke() }
            synchronized(operations) {
                check(operations.first() === operation)
                operations.removeFirst()
                operations.firstOrNull()
            }
        }
        next?.let(::start)
    }

    private companion object {
        const val MAX_RECORDS = 8
        val MAX_EVENT_AGE_MS = TimeUnit.HOURS.toMillis(23)
        val RETENTION_MS = TimeUnit.DAYS.toMillis(7)
    }
}
