/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.ndk.internal

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.lang.IllegalStateException

internal data class NdkCrashLog(
    val signal: Int,
    val timestamp: Long,
    val timeSinceAppStartMs: Long?,
    val signalName: String,
    val message: String,
    val stacktrace: String,
    val processId: Long? = null,
    val inForeground: Boolean? = null,
    val binaryImages: JsonArray? = null
) {

    internal fun toJson(): String {
        val jsonObject = JsonObject()
        jsonObject.addProperty(SIGNAL_KEY_NAME, signal)
        jsonObject.addProperty(SIGNAL_NAME_KEY_NAME, signalName)
        jsonObject.addProperty(TIMESTAMP_KEY_NAME, timestamp)
        jsonObject.addProperty(TIME_SINCE_APP_START_MS_NAME, timeSinceAppStartMs)
        jsonObject.addProperty(MESSAGE_KEY_NAME, message)
        jsonObject.addProperty(STACKTRACE_KEY_NAME, stacktrace)
        processId?.let { jsonObject.addProperty(PROCESS_ID_KEY_NAME, it) }
        inForeground?.let { jsonObject.addProperty(IN_FOREGROUND_KEY_NAME, it) }
        binaryImages?.let { jsonObject.add(BINARY_IMAGES_KEY_NAME, it) }
        return jsonObject.toString()
    }

    companion object {

        internal const val SIGNAL_KEY_NAME = "signal"
        internal const val TIMESTAMP_KEY_NAME = "timestamp"
        internal const val TIME_SINCE_APP_START_MS_NAME = "time_since_app_start_ms"
        internal const val MESSAGE_KEY_NAME = "message"
        internal const val SIGNAL_NAME_KEY_NAME = "signal_name"
        internal const val STACKTRACE_KEY_NAME = "stacktrace"
        internal const val PROCESS_ID_KEY_NAME = "process_id"
        internal const val IN_FOREGROUND_KEY_NAME = "in_foreground"
        private const val BINARY_IMAGES_KEY_NAME = "binary_images"

        @Suppress("UnsafeThirdPartyFunctionCall")
        @Throws(JsonParseException::class, IllegalStateException::class)
        internal fun fromJson(jsonString: String): NdkCrashLog {
            val jsonObject = JsonParser.parseString(jsonString).asJsonObject
            return NdkCrashLog(
                jsonObject.get(SIGNAL_KEY_NAME).asInt,
                jsonObject.get(TIMESTAMP_KEY_NAME).asLong,
                jsonObject.get(TIME_SINCE_APP_START_MS_NAME)
                    ?.let { if (it is JsonNull) null else it.asLong },
                jsonObject.get(SIGNAL_NAME_KEY_NAME).asString,
                jsonObject.get(MESSAGE_KEY_NAME).asString,
                jsonObject.get(STACKTRACE_KEY_NAME).asString,
                jsonObject.get(PROCESS_ID_KEY_NAME)?.takeUnless { it is JsonNull }?.asLong,
                jsonObject.get(IN_FOREGROUND_KEY_NAME)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                    ?.asBoolean,
                jsonObject.get(BINARY_IMAGES_KEY_NAME)?.takeIf { it.isJsonArray }?.asJsonArray
            )
        }
    }
}
