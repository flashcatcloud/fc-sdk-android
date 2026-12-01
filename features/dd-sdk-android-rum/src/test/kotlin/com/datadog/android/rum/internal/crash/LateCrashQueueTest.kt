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
            key: String, data: T, version: Int, callback: DataStoreWriteCallback?, serializer: Serializer<T>
        ) {
            if (failWrites) callback?.onFailure() else {
                entries[key] = version to checkNotNull(serializer.serialize(data))
                callback?.onSuccess()
            }
        }
        override fun <T : Any> value(
            key: String, version: Int?, callback: DataStoreReadCallback<T>, deserializer: Deserializer<String, T>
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

}
