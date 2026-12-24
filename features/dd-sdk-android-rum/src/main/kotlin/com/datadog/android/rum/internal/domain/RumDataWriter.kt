/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.domain

import androidx.annotation.WorkerThread
import com.datadog.android.api.storage.DataWriter
import com.datadog.android.api.storage.EventBatchWriter
import com.datadog.android.api.storage.EventType
import com.datadog.android.api.storage.RawBatchEvent
import com.datadog.android.core.InternalSdkCore
import com.datadog.android.core.persistence.Serializer
import com.datadog.android.core.persistence.serializeToByteArray
import com.datadog.android.rum.internal.domain.event.RumEventMeta
import com.datadog.android.rum.model.ViewEvent

// The clock correction belongs to the view. It can change even before the storage worker runs.
internal interface RumEventWriter : DataWriter<Any> {
    override fun write(writer: EventBatchWriter, element: Any, eventType: EventType): Boolean =
        writeWithViewOffset(writer, element, eventType, null)

    fun writeWithViewOffset(
        writer: EventBatchWriter,
        element: Any,
        eventType: EventType,
        viewOffsetMs: Long?
    ): Boolean
}

internal class RumDataWriter(
    internal val eventSerializer: Serializer<Any>,
    private val eventMetaSerializer: Serializer<RumEventMeta>,
    private val sdkCore: InternalSdkCore,
    private val onCrashWritten: (RawBatchEvent) -> Unit = {},
    private val lateCrashSerializer: Serializer<Any> = eventSerializer
) : RumEventWriter {

    // region DataWriter

    @WorkerThread
    override fun writeWithViewOffset(
        writer: EventBatchWriter,
        element: Any,
        eventType: EventType,
        viewOffsetMs: Long?
    ): Boolean {
        val batchEvent = serialize(element) ?: return false
        val result = writeSerialized(writer, batchEvent, eventType)
        if (result) {
            onDataWritten(element, batchEvent.data, viewOffsetMs)
        }
        return result
    }

    // endregion

    // region Internal

    /**
     * FLASHCAT FORK - runs the event mappers and serializes, exactly as [write] does before it
     * writes. Null when a mapper dropped the event. Split out so that [WithheldEventWriter] can hold
     * what the batch would have received, judged after the mappers had their say.
     */
    @WorkerThread
    internal fun serialize(element: Any): RawBatchEvent? {
        val byteArray = eventSerializer.serializeToByteArray(
            element,
            sdkCore.internalLogger
        ) ?: return null

        return if (element is ViewEvent) {
            val hasAccessibility = element.view.accessibility != null

            val eventMeta = RumEventMeta.View(
                viewId = element.view.id,
                documentVersion = element.dd.documentVersion,
                hasAccessibility = hasAccessibility
            )
            val serializedEventMeta =
                eventMetaSerializer.serializeToByteArray(eventMeta, sdkCore.internalLogger)
                    ?: EMPTY_BYTE_ARRAY
            RawBatchEvent(
                data = byteArray,
                metadata = serializedEventMeta
            )
        } else {
            RawBatchEvent(data = byteArray)
        }
    }

    /** No side effects on the live last-view slot; exceptions leave the incident retryable. */
    internal fun serializeLateCrash(element: Any, allowDropping: Boolean = false): RawBatchEvent? {
        val serializer = if (allowDropping) lateCrashSerializer else eventSerializer
        val data = serializer.serialize(element)?.toByteArray(Charsets.UTF_8) ?: return null
        val metadata = if (element is ViewEvent) {
            eventMetaSerializer.serialize(
                RumEventMeta.View(element.view.id, element.dd.documentVersion, element.view.accessibility != null)
            )?.toByteArray(Charsets.UTF_8)
        } else {
            null
        }
        return RawBatchEvent(data, metadata ?: EMPTY_BYTE_ARRAY)
    }

    /** FLASHCAT FORK - writes an event [serialize] already produced. */
    @WorkerThread
    internal fun writeSerialized(writer: EventBatchWriter, batchEvent: RawBatchEvent, eventType: EventType): Boolean {
        synchronized(this) {
            val written = writer.write(batchEvent, null, eventType)
            if (written && eventType == EventType.CRASH) onCrashWritten(batchEvent)
            return written
        }
    }

    /**
     * FLASHCAT FORK - forgets the view written locally for the native crash reporter: the session
     * it belongs to was thrown away, and a crash reported against it at the next launch would
     * bring to the intake a session that never errored.
     */
    @WorkerThread
    internal fun deleteLastViewEvent() {
        sdkCore.deleteLastViewEvent()
    }

    @WorkerThread
    internal fun onDataWritten(data: Any, rawData: ByteArray, viewOffsetMs: Long? = null) {
        if (data !is ViewEvent) return
        // Only the local snapshot needs the offset. Keep the mapped upload and held bytes intact.
        // The serializer produces a non-empty JSON object. Avoid a second parse/serialize per update.
        val snapshot = if (viewOffsetMs != null && rawData.size > 2 && rawData.first() == '{'.code.toByte()) {
            val prefix = "{\"$VIEW_OFFSET_KEY\":$viewOffsetMs,".toByteArray()
            val bytes = prefix.copyOf(prefix.size + rawData.size - 1)
            rawData.copyInto(bytes, destinationOffset = prefix.size, startIndex = 1)
        } else {
            rawData
        }
        sdkCore.writeLastViewEvent(snapshot)
    }

    // endregion

    companion object {
        internal const val VIEW_OFFSET_KEY = "_dd_last_view_offset_ms"
        val EMPTY_BYTE_ARRAY = ByteArray(0)
    }
}
