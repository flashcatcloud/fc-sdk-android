/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.crash

import com.datadog.android.rum.internal.domain.scope.RumViewManagerScope
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

/** Shared identity rules for crashes first recovered late and crashes that age while queued. */
internal object LateCrashIdentity {
    fun derivedId(identity: String, kind: String): String {
        val parts = JsonArray().apply {
            add("flashcat-late-crash-v1")
            add(kind)
            add(identity)
        }
        return UUID.nameUUIDFromBytes(parts.toString().toByteArray(Charsets.UTF_8)).toString()
    }

    // Standalone supplemental events use the same label for name and URL. Older native
    // reports have no foreground flag and keep the historical launch label.
    fun supplementalViewName(inForeground: Boolean?): String =
        if (inForeground == false) {
            RumViewManagerScope.RUM_BACKGROUND_VIEW_NAME
        } else {
            RumViewManagerScope.RUM_APP_LAUNCH_VIEW_NAME
        }

    fun redate(
        event: JsonObject,
        identity: String,
        date: Long,
        crashedAt: Long,
        alreadyCounted: Boolean,
        supplementalViewName: String?
    ) {
        val payload = JsonParser.parseString(event.get("data").asString).asJsonObject
        val viewId = derivedId(identity, "view")
        payload.addProperty("date", date)
        payload.objectOrCreate("session").addProperty("id", derivedId(identity, "session"))
        val view = payload.objectOrCreate("view")
        view.addProperty("id", viewId)
        if (supplementalViewName != null) {
            view.addProperty("name", supplementalViewName)
            view.addProperty("url", supplementalViewName)
        }
        if (payload.get("type")?.asString == "view") {
            payload.objectOrCreate("session").addProperty("is_active", false)
            view.addProperty("time_spent", 0)
            view.addProperty("is_active", false)
            view.objectOrCreate("action").addProperty("count", 0)
            view.objectOrCreate("resource").addProperty("count", 0)
            view.objectOrCreate("crash").addProperty("count", if (alreadyCounted) 0 else 1)
            view.objectOrCreate("error").addProperty("count", if (alreadyCounted) 0 else 1)
            payload.objectOrCreate("_dd").addProperty("document_version", 1)
            val metadata = event.get("metadata")?.asString?.takeIf { it.isNotEmpty() }
                ?.let { JsonParser.parseString(it).asJsonObject } ?: JsonObject()
            metadata.addProperty("type", "view")
            metadata.addProperty("viewId", viewId)
            metadata.addProperty("documentVersion", 1)
            event.addProperty("metadata", metadata.toString())
        } else if (payload.get("type")?.asString == "error") {
            payload.objectOrCreate("crash").addProperty("crashed_at_ms", crashedAt)
        }
        event.addProperty("data", payload.toString())
    }

    private fun JsonObject.objectOrCreate(name: String): JsonObject =
        getAsJsonObject(name) ?: JsonObject().also { add(name, it) }
}
