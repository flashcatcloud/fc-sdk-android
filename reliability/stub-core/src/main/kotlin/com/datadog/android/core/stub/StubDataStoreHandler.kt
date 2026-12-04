/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.core.stub

import com.datadog.android.api.storage.datastore.DataStoreHandler
import com.datadog.android.api.storage.datastore.DataStoreReadCallback
import com.datadog.android.api.storage.datastore.DataStoreWriteCallback
import com.datadog.android.core.internal.persistence.Deserializer
import com.datadog.android.core.persistence.Serializer
import com.datadog.android.core.persistence.datastore.DataStoreContent
import java.util.concurrent.ConcurrentHashMap

/** In-memory datastore with synchronous callbacks, isolated to one stub feature scope. */
@Suppress("CheckInternal")
internal class StubDataStoreHandler : DataStoreHandler {
    private val entries = ConcurrentHashMap<String, Pair<Int, String>>()

    override fun <T : Any> setValue(
        key: String,
        data: T,
        version: Int,
        callback: DataStoreWriteCallback?,
        serializer: Serializer<T>
    ) {
        val serialized = serializer.serialize(data)
        if (serialized == null) {
            callback?.onFailure()
            return
        }
        entries[key] = version to serialized
        callback?.onSuccess()
    }

    override fun <T : Any> value(
        key: String,
        version: Int?,
        callback: DataStoreReadCallback<T>,
        deserializer: Deserializer<String, T>
    ) {
        val entry = entries[key]
        val content = if (entry != null && (version == null || version == entry.first)) {
            DataStoreContent(entry.first, deserializer.deserialize(entry.second))
        } else {
            null
        }
        callback.onSuccess(content)
    }

    override fun removeValue(key: String, callback: DataStoreWriteCallback?) {
        entries.remove(key)
        callback?.onSuccess()
    }

    override fun clearAllData() {
        entries.clear()
    }
}
