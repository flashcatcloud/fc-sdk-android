/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.core.stub

import com.datadog.android.api.storage.datastore.DataStoreReadCallback
import com.datadog.android.api.storage.datastore.DataStoreWriteCallback
import com.datadog.android.core.internal.persistence.Deserializer
import com.datadog.android.core.persistence.Serializer
import com.datadog.android.core.persistence.datastore.DataStoreContent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions

internal class StubDataStoreHandlerTest {
    private val store = StubDataStoreHandler()
    private val serializer = object : Serializer<String> {
        override fun serialize(model: String) = "encoded:$model"
    }
    private val deserializer = object : Deserializer<String, String> {
        override fun deserialize(model: String) = model.removePrefix("encoded:")
    }

    @Test
    fun `M complete missing reads with empty content`() {
        assertThat(read("missing")).isNull()
    }

    @Test
    fun `M round trip serialized values and respect entry versions`() {
        val callback = mock<DataStoreWriteCallback>()
        store.setValue("key", "value", 2, callback, serializer)
        verify(callback).onSuccess()
        verifyNoMoreInteractions(callback)
        assertThat(read("key")).isEqualTo(DataStoreContent(2, "value"))
        assertThat(read("key", 2)).isEqualTo(DataStoreContent(2, "value"))
        assertThat(read("key", 1)).isNull()
        val otherStore = StubDataStoreHandler()
        val otherCallback = mock<DataStoreReadCallback<String>>()
        otherStore.value("key", null, otherCallback, deserializer)
        verify(otherCallback).onSuccess(null)
    }

    @Test
    fun `M preserve previous value when serialization fails`() {
        store.setValue("key", "old", 1, null, serializer)
        val callback = mock<DataStoreWriteCallback>()
        val failingSerializer = object : Serializer<String> {
            override fun serialize(model: String): String? = null
        }
        store.setValue("key", "new", 2, callback, failingSerializer)
        verify(callback).onFailure()
        verifyNoMoreInteractions(callback)
        assertThat(read("key")).isEqualTo(DataStoreContent(1, "old"))
    }

    @Test
    fun `M remove entries and clear storage`() {
        store.setValue("one", "first", 0, null, serializer)
        store.setValue("two", "second", 0, null, serializer)
        val callback = mock<DataStoreWriteCallback>()
        store.removeValue("one", callback)
        verify(callback).onSuccess()
        assertThat(read("one")).isNull()
        assertThat(read("two")).isEqualTo(DataStoreContent(0, "second"))
        store.clearAllData()
        assertThat(read("two")).isNull()
    }

    private fun read(key: String, version: Int? = null): DataStoreContent<String>? {
        var completed = false
        var result: DataStoreContent<String>? = null
        store.value(
            key,
            version,
            object : DataStoreReadCallback<String> {
                override fun onSuccess(dataStoreContent: DataStoreContent<String>?) {
                    completed = true
                    result = dataStoreContent
                }
                override fun onFailure() {
                    error("Unexpected datastore read failure")
                }
            },
            deserializer
        )
        check(completed) { "Read callback was never invoked" }
        return result
    }
}
