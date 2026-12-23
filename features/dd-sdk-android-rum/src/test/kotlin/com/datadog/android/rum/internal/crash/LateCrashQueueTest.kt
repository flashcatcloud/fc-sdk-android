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
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class LateCrashQueueTest {
    private val store = MemoryStore()
    private val writes = mutableListOf<List<String>>()
    private var allowed = true
    private var succeeds = true
    private var consumed = 0
    private var prepared = 0
    private var clock = 1000L

    private fun queue() = LateCrashQueue(store, "test", { allowed }, { clock }) { events, done ->
        writes.add(events.map { String(it.data) })
        done(succeeds)
    }

    private fun prepare(): List<RawBatchEvent> {
        prepared++
        return listOf(RawBatchEvent("view".toByteArray()), RawBatchEvent("error".toByteArray()))
    }

    @Test
    fun `M persist before writing and acknowledge only success`() {
        val queue = queue()
        succeeds = false
        queue.submit("crash", ::prepare) { consumed++ }
        assertThat(store.entries).isNotEmpty
        assertThat(consumed).isZero()
        succeeds = true
        queue().submit("crash", ::prepare) { consumed++ }
        assertThat(prepared).isEqualTo(1)
        assertThat(writes).containsExactly(listOf("view", "error"), listOf("view", "error"))
        assertThat(consumed).isEqualTo(1)
        queue().submit("crash", ::prepare) { consumed++ }
        assertThat(prepared).isEqualTo(1)
        assertThat(writes).hasSize(2)
        assertThat(consumed).isEqualTo(2)
    }

    @Test
    fun `M resume without source and keep mapped payload stable`() {
        succeeds = false
        queue().submit("crash", ::prepare) { consumed++ }
        succeeds = true
        queue().resume()
        assertThat(writes).containsExactly(listOf("view", "error"), listOf("view", "error"))
        assertThat(prepared).isEqualTo(1)
    }

    @Test
    fun `M never write when journal persistence fails`() {
        store.failWrites = true
        queue().submit("crash", ::prepare) { consumed++ }
        assertThat(writes).isEmpty()
        assertThat(consumed).isZero()
    }

    @Test
    fun `M stop processing filtered crash without writing a view`() {
        queue().submit("filtered", { null }) { consumed++ }
        queue().submit("filtered", ::prepare) { consumed++ }
        assertThat(writes).isEmpty()
        assertThat(prepared).isZero()
        assertThat(consumed).isEqualTo(2)
    }

    @Test
    fun `M clear pending reports when consent is withdrawn`() {
        succeeds = false
        val queue = queue()
        queue.submit("crash", ::prepare) { consumed++ }
        allowed = false
        queue.clear()
        queue.resume()
        assertThat(store.entries).isEmpty()
        assertThat(writes).hasSize(1)
    }

    @Test
    fun `M preserve pending incidents when bounded journal is full`() {
        succeeds = false
        val queue = queue()
        repeat(9) { queue.submit("crash-$it", ::prepare) { consumed++ } }
        assertThat(prepared).isEqualTo(8)
        assertThat(writes).hasSize(8)
        assertThat(consumed).isZero()
    }

    @Test
    fun `M continue after a mapper throws without acknowledging its incident`() {
        val queue = queue()
        queue.submit("bad", { error("mapper failure") }) { consumed++ }
        queue.submit("good", ::prepare) { consumed++ }
        assertThat(writes).hasSize(1)
        assertThat(consumed).isEqualTo(1)
    }

    @Test
    fun `M recover the earlier generation after a torn journal write`() {
        succeeds = false
        val queue = queue()
        queue.submit("one", ::prepare) {}
        queue.submit("two", ::prepare) {}
        val latest = store.entries.maxBy { it.value.first }
        store.entries[latest.key] = latest.value.first to "truncated"
        succeeds = true
        queue().resume()
        assertThat(writes).hasSize(3)
    }

    @Test
    fun `M refresh expired pending timestamps while preserving incident identity`() {
        succeeds = false
        val payload = "{\"type\":\"error\",\"date\":1000,\"error\":{\"id\":\"stable\"}}"
        queue().submit("crash", { listOf(RawBatchEvent(payload.toByteArray())) }, crashedAtMs = 1000L) {}
        clock += java.util.concurrent.TimeUnit.HOURS.toMillis(24)
        succeeds = true
        queue().resume()
        val retried = com.google.gson.JsonParser.parseString(writes.last().single()).asJsonObject
        assertThat(retried.get("date").asLong).isEqualTo(clock)
        assertThat(retried.getAsJsonObject("error").get("id").asString).isEqualTo("stable")
        assertThat(retried.getAsJsonObject("crash").get("crashed_at_ms").asLong).isEqualTo(1000L)
    }

    private class MemoryStore : DataStoreHandler {
        val entries = mutableMapOf<String, Pair<Int, String>>()
        var failWrites = false
        var failReads = false
        override fun <T : Any> setValue(
            key: String,
            data: T,
            version: Int,
            callback: DataStoreWriteCallback?,
            serializer: Serializer<T>
        ) {
            if (failWrites) {
                callback?.onFailure()
            } else {
                entries[key] = version to checkNotNull(serializer.serialize(data))
                callback?.onSuccess()
            }
        }
        override fun <T : Any> value(
            key: String,
            version: Int?,
            callback: DataStoreReadCallback<T>,
            deserializer: Deserializer<String, T>
        ) {
            if (failReads) {
                callback.onFailure()
                return
            }
            callback.onSuccess(entries[key]?.let { DataStoreContent(it.first, deserializer.deserialize(it.second)) })
        }
        override fun removeValue(key: String, callback: DataStoreWriteCallback?) {
            entries.remove(key)
            callback?.onSuccess()
        }
        override fun clearAllData() = entries.clear()
    }

    @Test
    fun `M first torn journal should recover for next incident`() {
        store.entries["test.1"] = 1 to "{truncated"
        val recovered = queue()
        recovered.resume()
        recovered.submit("two", ::prepare) { consumed++ }
        assertThat(consumed).isEqualTo(1)
    }

    @Test
    fun `M two corrupt journals should recover for next incident`() {
        store.entries["test.0"] = 2 to "{truncated"
        store.entries["test.1"] = 1 to "{truncated"
        val recovered = queue()
        recovered.resume()
        recovered.submit("two", ::prepare) { consumed++ }
        assertThat(consumed).isEqualTo(1)
    }

    @Test
    fun `M explicit cleanup recovers corrupt journal`() {
        store.entries["test.1"] = 1 to "{truncated"
        val recovered = queue()
        recovered.clear()
        recovered.submit("two", ::prepare) { consumed++ }
        assertThat(consumed).isEqualTo(1)
    }

    @Test
    fun `M rebuild unreadable journals W store reports read failure`() {
        store.failReads = true
        queue().submit("crash", ::prepare) { consumed++ }
        assertThat(consumed).isEqualTo(1)
        store.failReads = false
        queue().submit("crash", ::prepare) { consumed++ }
        assertThat(consumed).isEqualTo(2)
        assertThat(prepared).isEqualTo(1)
        assertThat(writes).hasSize(1)
    }

    @Test
    fun `M keep both events in Background W a supplemental crash expires in the queue`() {
        val view = """{"type":"view","session":{"sampled_for_error":true},"view":{"name":"Checkout"}}"""
        val error = """{"type":"error","view":{"in_foreground":false,"name":"Checkout"}}"""
        succeeds = false
        queue().submit(
            "crash",
            { listOf(RawBatchEvent(view.toByteArray()), RawBatchEvent(error.toByteArray())) },
            crashedAtMs = clock
        ) { consumed++ }

        clock += java.util.concurrent.TimeUnit.HOURS.toMillis(24)
        succeeds = true
        queue().resume()

        assertThat(writes).hasSize(2)
        assertThat(writes.last()).hasSize(2)
        writes.last().forEach {
            val sentView = com.google.gson.JsonParser.parseString(it).asJsonObject.getAsJsonObject("view")
            assertThat(sentView.get("name").asString).isEqualTo("Background")
            assertThat(sentView.get("url").asString).isEqualTo("Background")
        }
    }

    @Test
    fun `M move aged pending crash to stable standalone identities and metadata`() {
        val view = """
            {
              "type": "view",
              "date": 1000,
              "session": {
                "id": "original",
                "sampled_for_error": false
              },
              "view": {
                "id": "old-view",
                "name": "Checkout",
                "time_spent": 10000000
              },
              "_dd": {
                "configuration": {
                  "session_sample_rate": 100
                },
                "document_version": 42
              }
            }
        """.trimIndent()
        val error = """
            {
              "type": "error",
              "date": 1000,
              "session": {
                "id": "original"
              },
              "view": {
                "id": "old-view"
              },
              "error": {
                "id": "stable-error"
              }
            }
        """.trimIndent()
        val metadata = """{"type":"view","viewId":"old-view","documentVersion":42,"hasAccessibility":true}"""
        val captured = mutableListOf<List<RawBatchEvent>>()
        fun newQueue() = LateCrashQueue(store, "test", { true }, { clock }) { events, done ->
            captured.add(events)
            done(false)
        }
        newQueue().submit(
            "stable-error",
            { listOf(RawBatchEvent(error.toByteArray())) },
            crashedAtMs = 1000L,
            alreadyCounted = true,
            prepareExpiry = {
                listOf(RawBatchEvent(view.toByteArray(), metadata.toByteArray()), RawBatchEvent(error.toByteArray()))
            }
        ) {}
        clock += java.util.concurrent.TimeUnit.HOURS.toMillis(24)
        newQueue().resume()
        val events = captured.last()
        val sentView = com.google.gson.JsonParser.parseString(String(events[0].data)).asJsonObject
        val sentError = com.google.gson.JsonParser.parseString(String(events[1].data)).asJsonObject
        val meta = com.google.gson.JsonParser.parseString(String(events[0].metadata)).asJsonObject
        val expectedView = LateCrashIdentity.derivedId("stable-error", "view")
        assertThat(sentView.getAsJsonObject("view").get("id").asString).isEqualTo(expectedView)
        assertThat(sentError.getAsJsonObject("view").get("id").asString).isEqualTo(expectedView)
        assertThat(meta.get("viewId").asString).isEqualTo(expectedView)
        assertThat(meta.get("documentVersion").asLong).isEqualTo(1)
        assertThat(meta.get("hasAccessibility").asBoolean).isTrue()
        assertThat(sentView.getAsJsonObject("view").get("time_spent").asLong).isZero()
        assertThat(sentView.getAsJsonObject("view").getAsJsonObject("crash").get("count").asInt).isZero()
        assertThat(sentView.getAsJsonObject("view").get("name").asString).isEqualTo("Checkout")
        assertThat(sentView.getAsJsonObject("session").get("sampled_for_error").asBoolean).isFalse()
        val session = sentView.getAsJsonObject("session").get("id").asString
        assertThat(session).isEqualTo(LateCrashIdentity.derivedId("stable-error", "session"))
        assertThat(sentError.getAsJsonObject("error").get("id").asString).isEqualTo("stable-error")
        clock += java.util.concurrent.TimeUnit.HOURS.toMillis(24)
        newQueue().resume()
        val retried = com.google.gson.JsonParser.parseString(String(captured.last()[0].data)).asJsonObject
        assertThat(retried.getAsJsonObject("session").get("id").asString).isEqualTo(session)
        assertThat(retried.getAsJsonObject("view").get("id").asString).isEqualTo(expectedView)
    }

    @Test
    fun `M continue after writer throws`() {
        var throws = true
        val failures = mutableListOf<String>()
        val q =
            LateCrashQueue(store, "test", { true }, { clock }, logFailure = { m, _ -> failures.add(m) }) { _, done ->
                if (throws) throw IllegalStateException("writer")
                done(true)
            }
        q.submit("one", ::prepare) { consumed++ }
        throws = false
        q.submit("two", ::prepare) { consumed++ }
        assertThat(consumed).isEqualTo(1)
        assertThat(failures).hasSize(1)
    }

    @Test
    fun `M continue after invalid pending payload without acknowledging it`() {
        succeeds = false
        queue().submit("bad", ::prepare, crashedAtMs = 1000L) {}
        clock += java.util.concurrent.TimeUnit.HOURS.toMillis(24)
        succeeds = true
        val q = queue()
        q.resume()
        q.submit("good", ::prepare) { consumed++ }
        assertThat(consumed).isEqualTo(1)
    }

    @Test
    fun `M timeout missing callback and ignore late or duplicate callbacks`() {
        val timeouts = mutableListOf<() -> Unit>()
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        val q = LateCrashQueue(store, "test", { true }, { clock }, scheduleTimeout = { timeout ->
            timeouts.add(timeout)
            val cancel: () -> Unit = {}
            cancel
        }) { _, done -> callbacks.add(done) }
        q.submit("one", ::prepare) { consumed++ }
        q.submit("two", ::prepare) { consumed++ }
        timeouts[0]()
        assertThat(callbacks).hasSize(2)
        callbacks[0](true)
        assertThat(consumed).isZero()
        callbacks[1](true)
        callbacks[1](true)
        timeouts[1]()
        assertThat(consumed).isEqualTo(1)
        q.submit("three", ::prepare) { consumed++ }
        assertThat(callbacks).hasSize(3)
        callbacks[2](true)
        assertThat(consumed).isEqualTo(2)
        // The timed-out incident was not accidentally marked done by its late callback.
        q.submit("one", ::prepare) { consumed++ }
        assertThat(callbacks).hasSize(4)
    }
}
