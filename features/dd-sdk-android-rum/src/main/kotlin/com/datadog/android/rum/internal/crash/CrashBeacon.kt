/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.crash

import android.net.TrafficStats
import com.datadog.android.api.InternalLogger
import com.datadog.android.api.context.DatadogContext
import com.datadog.android.api.feature.Feature
import com.datadog.android.internal.utils.safeGetThreadId
import com.datadog.android.privacy.TrackingConsent
import com.datadog.android.rum.internal.domain.RumContext
import com.datadog.android.rum.internal.domain.scope.RumSessionScope
import com.datadog.android.rum.internal.domain.scope.toErrorSchemaType
import com.datadog.android.rum.model.ErrorEvent
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * FLASHCAT FORK - the crash beacon.
 *
 * When the app crashes in the foreground, a beacon is sent while the crash ends the process, so the
 * crash is counted even if the app is never opened again. It carries the crash stack in
 * `crash_stack`, shortened so the body stays within the intake's 8KB limit. The full report still
 * follows on the next launch, under [crashId] as `error.id`, and carries what became of the beacon
 * in `error.beacon`. The intake merges the two by that id.
 *
 * A JVM crash reaches us from an uncaught exception handler. It can use ordinary JVM code, but
 * reading SDK state can still block. Sending runs on the beacon thread after the JVM report has
 * been persisted. Its outcome is saved separately and attached when the report is uploaded.
 * The wait is bounded; networking must never delay saving the full crash report.
 *
 * The request runs on a thread created at startup: a crash caused by running out of memory or
 * threads must not depend on creating one.
 */
internal class CrashBeacon(
    /** `<RUM intake>/crash?client_token=...`. */
    private val url: String,
    private val applicationId: String,
    private val callFactory: Call.Factory,
    private val executor: ExecutorService,
    private val internalLogger: InternalLogger,
    /** Updated outside the crash handler; reading these values cannot wait on preferences. */
    private val configuration: Configuration,
    /** Whether the app is in the foreground right now, see [isUserVisible]. */
    private val isInForeground: () -> Boolean,
    private val hasCustomErrorEventMapper: Boolean = false,
    private val clock: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
) {

    /**
     * The id this process's crash is reported under, drawn at startup rather than at the crash.
     * Only the first crash of a process gets it - see [send].
     */
    val crashId: String = UUID.randomUUID().toString()

    private val claimed = AtomicBoolean(false)

    init {
        // Started now: a crash caused by running out of memory or threads cannot start one.
        if (!hasCustomErrorEventMapper) (executor as? ThreadPoolExecutor)?.prestartCoreThread()
    }

    /**
     * Whether a crash may send a beacon as far as the console and the configuration say, and how
     * long it waits for one: what a native crash, which cannot ask at the crash, is armed with ahead
     * of it. Reads only in-memory fields.
     */
    fun armState(): Pair<Boolean, Int> {
        val enabled = configuration.enabled != false && !hasCustomErrorEventMapper
        return enabled to timeoutMs().toInt()
    }

    internal fun timeoutMs(): Long =
        (configuration.timeoutMs?.takeIf { it in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS } ?: DEFAULT_TIMEOUT_MS).toLong()

    /** Reserve before persisting a JVM crash, so concurrent Java/native crashes cannot share its id. */
    fun reserve(): Reservation? = if (claimed.compareAndSet(false, true)) Reservation(this) else null

    internal class Reservation internal constructor(internal val owner: CrashBeacon) {
        internal val used = AtomicBoolean(false)
    }

    /** Stops the beacon thread with the SDK. */
    fun shutdown() {
        executor.shutdownNow()
    }

    /**
     * Sends the beacon of the crash happening now, waits for it within the timeout, and tells what
     * became of it. The recoverable crash report must already be persisted under [crashId].
     *
     * The crashed thread only submits and waits: reading the SDK context, deciding whether to send,
     * building and sending the request all run on the beacon thread, inside the bound. Nothing here
     * throws, so a failing beacon can never cost the crash its report.
     *
     * Returns null for any crash after the first one of this process, which a host handler can let
     * survive: one id counts one crash, so later crashes are written under ids of their own and send
     * no beacon.
     *
     * @param datadogContext reads the SDK context, with the RUM feature context, at the crash.
     * @param crashType the exception class, or the signal name of a native crash.
     * @param crashTimeMs the crash time on the device clock, the one the crash is written with.
     * @param timeSinceAppStartMs the crash time since the process started, as written with the crash.
     * @param onCrashId called with [crashId] before anything is sent, for a crash whose report is
     * written after the beacon and has to know the id first. If it throws, nothing is sent.
     * @param onDispatch called on the beacon thread with the beacon's corrected date just before the
     * request leaves, for a report written later that must carry the same date (the intake merges
     * the two by the launch day it derives from it).
     * @param waitMarginMs taken off the wait, for a caller that itself waits on a clock that
     * started earlier (the native signal handler) and must learn the outcome before it stops.
     * @param waitTimeoutMs remaining wait, from the configuration frozen for this crash.
     * @param reservation the JVM crash's id reservation, made before persisting the full report.
     * @param persistedForeground the JVM report's visibility snapshot, before the write.
     * @param persistedDate the JVM report's already persisted date, immune to later clock/view changes.
     * @param stack the crash stack, the same text the full report stores. Shortened to keep the body
     * within [MAX_BEACON_BYTES]. Empty sends no `crash_stack`.
     * @param binaryImages optional JSON array of ELF images from the same native report.
     * @param sourceType the stack's symbolication type: `android` for JVM crashes, `ndk` for native crashes.
     */
    @Suppress("TooGenericExceptionCaught", "LongParameterList", "ReturnCount")
    fun send(
        datadogContext: () -> DatadogContext?,
        crashType: String,
        message: String,
        crashTimeMs: Long,
        timeSinceAppStartMs: Long,
        onCrashId: (String) -> Unit = {},
        onDispatch: (Long) -> Unit = {},
        waitMarginMs: Long = 0L,
        waitTimeoutMs: Long? = null,
        reservation: Reservation? = null,
        persistedDate: Long? = null,
        persistedForeground: Boolean? = null,
        stack: String = "",
        sourceType: String = "android",
        binaryImages: String? = null
    ): Result? {
        val claim = reservation ?: reserve() ?: return null
        if (claim.owner !== this || !claim.used.compareAndSet(false, true)) return null
        // A native ErrorEvent is mapped on the next launch; JVM events are already mapped.
        // Keep the shared opt-out for custom mappers: never send an unfiltered partial event.
        if (hasCustomErrorEventMapper) return Result(ErrorEvent.Beacon(STATUS_SKIPPED, 0L), null)
        // Decided here, on the crashed thread, before anything is submitted: a background crash, or
        // one the console turned beacons off for, must not wait on the beacon thread at all.
        if (configuration.enabled == false || persistedForeground == false || !safeIsInForeground()) {
            return Result(ErrorEvent.Beacon(STATUS_SKIPPED, 0L), null)
        }
        val start = clock()
        try {
            onCrashId(crashId)
        } catch (e: Throwable) {
            // The report would not carry the id a sent beacon counted the crash under: one crash
            // would be counted twice. Better not to send.
            return Result(ErrorEvent.Beacon(status = STATUS_FAILED, duration = clock() - start), null)
        }
        val timeoutMs = ((waitTimeoutMs ?: timeoutMs()) - waitMarginMs).coerceAtLeast(0L)
        if (timeoutMs == 0L) return Result(ErrorEvent.Beacon(STATUS_TIMEOUT, clock() - start), null)
        val dispatch = AtomicReference<Dispatch>(Dispatch.Pending)
        var future: Future<String>? = null
        val status = try {
            @Suppress("UnsafeThirdPartyFunctionCall") // every failure is caught below
            val submitted = executor.submit<String> {
                try {
                    attempt(
                        datadogContext,
                        crashType,
                        message,
                        crashTimeMs,
                        timeSinceAppStartMs,
                        timeoutMs,
                        dispatch,
                        onDispatch,
                        persistedDate,
                        stack,
                        sourceType,
                        binaryImages
                    )
                } catch (e: Throwable) {
                    // Logging belongs inside the bound too: a logger can itself wait on SDK state.
                    internalLogger.log(
                        InternalLogger.Level.WARN,
                        InternalLogger.Target.MAINTAINER,
                        { SEND_FAILED_MESSAGE },
                        e
                    )
                    STATUS_FAILED
                }
            }
            future = submitted
            @Suppress("UnsafeThirdPartyFunctionCall") // every failure is caught below
            submitted.get(maxOf(0L, timeoutMs - (clock() - start)), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            STATUS_TIMEOUT
        } catch (e: Throwable) {
            // Out of memory is a common way to crash; nothing about a beacon may make it worse.
            STATUS_FAILED
        }
        // Claim the timestamp even on timeout if a request may already have left. Conversely, a
        // context read that resumes after this point must not send a beacon without that timestamp
        // on the report. The CAS in attempt() makes these two outcomes mutually exclusive.
        val crashDate = (dispatch.getAndSet(Dispatch.Finished) as? Dispatch.Ready)?.date
        future?.cancel(true)
        val duration = if (status == STATUS_SKIPPED) 0L else clock() - start
        return Result(ErrorEvent.Beacon(status = status, duration = duration), crashDate)
    }

    /** Runs on the beacon thread. */
    @Suppress("ReturnCount", "LongParameterList")
    private fun attempt(
        readContext: () -> DatadogContext?,
        crashType: String,
        message: String,
        crashTimeMs: Long,
        timeSinceAppStartMs: Long,
        timeoutMs: Long,
        dispatch: AtomicReference<Dispatch>,
        onDispatch: (Long) -> Unit,
        persistedDate: Long?,
        stack: String,
        sourceType: String,
        binaryImages: String?
    ): String {
        val datadogContext = readContext() ?: return STATUS_FAILED
        val rumContext = RumContext.fromFeatureContext(
            datadogContext.featuresContext[Feature.RUM_FEATURE_NAME].orEmpty()
        )
        // Only a crash in a session RUM tracks: the crash is written for those alone, and a beacon
        // without one would count a crash that never reaches the crash list or the rate.
        if (configuration.enabled == false ||
            datadogContext.trackingConsent != TrackingConsent.GRANTED ||
            !rumContext.isSessionActive ||
            (
                rumContext.sessionState != RumSessionScope.State.TRACKED &&
                    rumContext.sessionState != RumSessionScope.State.WITHHELD
                ) ||
            !isInForeground()
        ) {
            return STATUS_SKIPPED
        }
        val offset = if (rumContext.viewId != null) {
            rumContext.viewTimestampOffset
        } else {
            datadogContext.time.serverTimeOffsetMs
        }
        val date = persistedDate ?: (crashTimeMs + offset)
        val body = payload(
            datadogContext,
            rumContext,
            crashType,
            message,
            date,
            timeSinceAppStartMs,
            stack,
            sourceType,
            binaryImages
        )
        // Persist the date before claiming dispatch. Failure must stop the request, just like an
        // id write failure. If persistence outlives the wait, the CAS prevents a late request.
        onDispatch(date)
        if (!dispatch.compareAndSet(Dispatch.Pending, Dispatch.Ready(date))) return STATUS_TIMEOUT
        return post(body, timeoutMs)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun safeIsInForeground(): Boolean = try {
        isInForeground()
    } catch (e: Throwable) {
        false
    }

    private fun post(body: String, timeoutMs: Long): String {
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        // Tagged like the uploads: an untagged socket is a StrictMode violation in the host app.
        @Suppress("UnsafeThirdPartyFunctionCall") // only records a tag for this thread
        TrafficStats.setThreadStatsTag(Thread.currentThread().safeGetThreadId().toInt())
        val call = callFactory.newCall(request)
        // A little under the crashed thread's wait, so the outcome is known before it stops waiting.
        call.timeout().timeout(maxOf(MIN_CALL_TIMEOUT_MS, timeoutMs - CALL_TIMEOUT_MARGIN_MS), TimeUnit.MILLISECONDS)
        return try {
            call.execute().use { response ->
                if (response.isSuccessful) STATUS_SENT else STATUS_FAILED
            }
        } catch (e: InterruptedIOException) {
            STATUS_TIMEOUT
        }
    }

    @Suppress("LongParameterList", "TooGenericExceptionCaught")
    internal fun payload(
        datadogContext: DatadogContext,
        rumContext: RumContext,
        crashType: String,
        message: String,
        date: Long,
        timeSinceAppStartMs: Long,
        stack: String = "",
        sourceType: String = "android",
        binaryImages: String? = null
    ): String {
        // This exact corrected date is also passed to the crash report. A view change or clock
        // sync while the request is in flight must not change the ledger's launch-date key.
        val deviceInfo = datadogContext.deviceInfo
        val user = datadogContext.userInfo
        val images = if (sourceType == "ndk" && binaryImages != null) beaconImages(binaryImages) else null
        fun encode(includedStack: String): String = JSONObject().apply {
            put("crash_id", crashId)
            put("application_id", applicationId)
            put("launch_time", date - timeSinceAppStartMs)
            put("date", date)
            put("crash_type", crashType)
            put("crash_message", message.take(MAX_MESSAGE_LENGTH))
            put("session_id", rumContext.sessionId)
            // Only foreground crashes pass both visibility checks in send and attempt.
            put("in_foreground", true)
            put("session_sampled", !rumContext.sampledForError)
            // FLASHCAT FORK - a session kept only on error is not part of the sample: the crash
            // ledger leaves it out. Without the full report the intake cannot look the session up,
            // so the beacon says it. Omitted for a sampled session, like on the view.
            if (rumContext.sampledForError) put(SESSION_SAMPLED_FOR_ERROR, true)
            putOpt("view_id", rumContext.viewId)
            putOpt("view_url", rumContext.viewUrl)
            putOpt("view_name", rumContext.viewName)
            putOpt("usr_anonymous_id", user.anonymousId)
            putOpt("usr_id", user.id)
            put("version", datadogContext.version)
            put("build_version", datadogContext.versionCode.toString())
            put("env", datadogContext.env)
            put("service", datadogContext.service)
            put("os_name", deviceInfo.osName)
            put("os_version", deviceInfo.osVersion)
            put("device_model", deviceInfo.deviceModel)
            put("device_type", deviceInfo.deviceType.toErrorSchemaType().toJson().asString)
            put("sdk_version", datadogContext.sdkVersion)
            put("source", datadogContext.source)
            put("source_type", sourceType)
            put("arch", deviceInfo.architecture)
            putOpt("build_id", datadogContext.appBuildId)
            // The same text as the full report's error.stack. Left out when there is none, or when
            // even a truncated stack would push the body past the intake limit.
            if (includedStack.isNotEmpty()) {
                put(CRASH_STACK, includedStack)
                putOpt("crash_binary_images", images)
            }
        }.toString()

        // Out of memory is a common way to crash: a stack that cannot be added must not cost the
        // crash its count.
        return try {
            encode(stackWithinBeacon(stack, ::encode))
        } catch (e: Throwable) {
            encode("")
        }
    }

    internal data class Result(val beacon: ErrorEvent.Beacon, val crashDate: Long?)

    internal class Configuration(
        @Volatile var enabled: Boolean? = null,
        @Volatile var timeoutMs: Int? = null
    )

    private sealed class Dispatch {
        object Pending : Dispatch()
        data class Ready(val date: Long) : Dispatch()
        object Finished : Dispatch()
    }

    internal companion object {
        internal const val STATUS_SENT = "sent"
        internal const val STATUS_TIMEOUT = "timeout"
        internal const val STATUS_FAILED = "failed"
        internal const val STATUS_SKIPPED = "skipped"

        internal const val DEFAULT_TIMEOUT_MS = 1_000

        /** The same field name as the views' `session.sampled_for_error`, on every platform. */
        internal const val SESSION_SAMPLED_FOR_ERROR = "session_sampled_for_error"

        /**
         * The foreground rule of crash beacons, the same for JVM and native crashes: a process the
         * user can see - in front, or visible in split screen or picture in picture. A foreground
         * service alone does not count: there is no screen the user saw crash.
         */
        fun isUserVisible(importance: Int): Boolean =
            importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        private const val MIN_TIMEOUT_MS = 500
        private const val MAX_TIMEOUT_MS = 2_000
        private const val CALL_TIMEOUT_MARGIN_MS = 100L
        private const val MIN_CALL_TIMEOUT_MS = 100L
        private const val MAX_MESSAGE_LENGTH = 256

        /** The intake rejects a beacon larger than this. The stack is shortened to stay inside it. */
        internal const val MAX_BEACON_BYTES = 8 * 1024
        internal const val CRASH_STACK = "crash_stack"

        // Prioritize the stack. Never send a partial list that might hide a conflicting ID.
        @Suppress("TooGenericExceptionCaught")
        private fun beaconImages(raw: String): JSONArray? {
            if (raw.length > MAX_BEACON_BYTES) return null
            return try {
                val images = JSONArray(raw)
                val appImages = JSONArray()
                for (i in 0 until images.length()) {
                    val image = images.getJSONObject(i)
                    if (!image.optBoolean("is_system")) appImages.put(image)
                }
                appImages.takeIf {
                    it.length() > 0 && it.toString().toByteArray(Charsets.UTF_8).size <= MAX_BEACON_BYTES / 4
                }
            } catch (_: Throwable) {
                // Image parsing is optional, even during an out-of-memory crash.
                null
            }
        }

        internal const val STACK_TRUNCATED_MARK = "\n\t... stack truncated"
        private const val CAUSED_BY = "\nCaused by: "

        /**
         * The longest clip of [stack] (see [clipStack]) whose JSON body still fits in
         * [MAX_BEACON_BYTES]. Empty when there is no stack, or when no clip fits.
         *
         * Every character takes at least one byte, so no candidate is longer than the limit: a
         * 64KB stack is never copied whole into a body.
         */
        internal fun stackWithinBeacon(stack: String, encode: (String) -> String): String {
            if (stack.isEmpty()) return ""
            fun fits(candidate: String) = candidate.isNotEmpty() &&
                encode(candidate).toByteArray(Charsets.UTF_8).size <= MAX_BEACON_BYTES
            if (stack.length <= MAX_BEACON_BYTES && fits(stack)) return stack
            var low = 0
            var high = minOf(stack.length - 1, MAX_BEACON_BYTES)
            var best = ""
            while (low <= high) {
                val mid = (low + high) ushr 1
                val candidate = clipStack(stack, mid)
                if (fits(candidate)) {
                    best = candidate
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            return best
        }

        /**
         * At most [maxChars] of [stack], cut on line boundaries when possible: the frames where the
         * crash was raised and the last `Caused by:` section (the root cause of a JVM crash).
         * Each section gets half the room initially, then gives unused room to the other one.
         * A marker follows each section only when frames were actually dropped there.
         */
        internal fun clipStack(stack: String, maxChars: Int): String {
            if (maxChars <= 0 || stack.isEmpty()) return ""
            if (stack.length <= maxChars) return stack
            if (maxChars <= STACK_TRUNCATED_MARK.length) return ""
            val causeStart = stack.lastIndexOf(CAUSED_BY)
            if (causeStart <= 0 || maxChars < 2 * (STACK_TRUNCATED_MARK.length + 1) + 1) {
                return clipSection(stack, 0, stack.length, maxChars)
            }
            val initialTail = clipSection(stack, causeStart + 1, stack.length, (maxChars - 1) / 2)
            val head = clipSection(stack, 0, causeStart, maxChars - initialTail.length - 1)
            val tail = clipSection(stack, causeStart + 1, stack.length, maxChars - head.length - 1)
            return head + "\n" + tail
        }

        private fun clipSection(text: String, from: Int, to: Int, maxChars: Int): String {
            if (to - from <= maxChars) return text.substring(from, to)
            val end = lineCut(text, from, maxChars - STACK_TRUNCATED_MARK.length)
            return text.substring(from, end) + STACK_TRUNCATED_MARK
        }

        /** The end of at most [maxLength] chars of [text] from [from], on a line break if any. */
        private fun lineCut(text: String, from: Int, maxLength: Int): Int {
            if (maxLength <= 0) return from
            val end = from + maxLength
            if (end >= text.length) return text.length
            if (text[end] == '\n') return end
            val lineEnd = text.lastIndexOf('\n', end - 1)
            return if (lineEnd > from) lineEnd else end
        }

        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        internal const val SEND_FAILED_MESSAGE = "Unable to send the crash beacon."

        /** The crash beacon goes next to the RUM intake, like the remote configuration. */
        fun buildUrl(intakeUrl: String, clientToken: String): String =
            intakeUrl.trimEnd('/') + "/crash?client_token=" + URLEncoder.encode(clientToken, "UTF-8")
    }
}
