/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.error.internal

import android.content.Context
import com.datadog.android.api.InternalLogger
import com.datadog.android.api.feature.Feature
import com.datadog.android.api.feature.FeatureSdkCore
import com.datadog.android.core.InternalSdkCore
import com.datadog.android.core.feature.event.JvmCrash
import com.datadog.android.core.feature.event.ThreadDump
import com.datadog.android.core.internal.thread.waitToIdle
import com.datadog.android.core.internal.utils.isInitialized
import com.datadog.android.core.internal.utils.triggerUploadWorker
import com.datadog.android.internal.utils.asString
import com.datadog.android.internal.utils.loggableStackTrace
import java.lang.ref.WeakReference
import java.util.concurrent.ThreadPoolExecutor

internal class DatadogExceptionHandler(
    private val sdkCore: FeatureSdkCore,
    appContext: Context
) : Thread.UncaughtExceptionHandler {

    private val contextRef = WeakReference(appContext)

    @Volatile
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    // region Thread.UncaughtExceptionHandler

    override fun uncaughtException(t: Thread, e: Throwable) {
        try {
            ingestUncaughtException(t, e)
        } catch (@Suppress("TooGenericExceptionCaught") fatal: Throwable) {
            try {
                sdkCore.internalLogger.log(
                    InternalLogger.Level.ERROR,
                    listOf(InternalLogger.Target.MAINTAINER, InternalLogger.Target.TELEMETRY),
                    { PROCESSING_FAILURE_MESSAGE },
                    fatal
                )
            } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") _: Throwable) {
                // do nothing, we did our best
            }
        } finally {
            // Always do this one last; this will shut down the VM
            previousHandler?.uncaughtException(t, e)
        }
    }

    // endregion

    // region DatadogExceptionHandler

    fun register() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current === this) return
        previousHandler = current
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    // endregion

    // region Internal

    private fun ingestUncaughtException(t: Thread, e: Throwable) {
        val threads = getThreadDumps(t, e)

        // write a RUM Error too
        val rumFeature = sdkCore.getFeature(Feature.RUM_FEATURE_NAME)
        if (rumFeature != null) {
            rumFeature.sendEvent(
                JvmCrash.Rum(
                    throwable = e,
                    message = createCrashMessage(e),
                    threads = threads
                )
            )
        } else {
            sdkCore.internalLogger.log(
                InternalLogger.Level.INFO,
                InternalLogger.Target.USER,
                { MISSING_RUM_FEATURE_INFO }
            )
        }

        // TODO RUM-3794 If DatadogExceptionHandler goes into dedicated module (module of 1 class
        //  only?), we have to wait for the write in some other way
        // give some time to the persistence executor service to finish its tasks
        if (sdkCore is InternalSdkCore) {
            // Cold starts can leave the crash write queued behind storage initialization.
            // Finish as soon as writes drain, but never block the next handler indefinitely.
            val timeout = if (rumFeature != null) RUM_CRASH_WRITE_TIMEOUT_MS else MAX_WAIT_FOR_IDLE_TIME_IN_MS
            val idled = (sdkCore.getPersistenceExecutorService() as? ThreadPoolExecutor)
                ?.waitToIdle(timeout, sdkCore.internalLogger, sdkCore.timeProvider) ?: true
            if (!idled) {
                sdkCore.internalLogger.log(
                    InternalLogger.Level.WARN,
                    InternalLogger.Target.USER,
                    { EXECUTOR_NOT_IDLED_WARNING_MESSAGE }
                )
            }
        }

        // trigger a task to send the logs ASAP
        contextRef.get()?.let {
            if (isInitialized(it)) {
                triggerUploadWorker(it, sdkCore.name, sdkCore.internalLogger)
            }
        }
    }

    private fun createCrashMessage(throwable: Throwable): String {
        val rawMessage = throwable.message
        return if (rawMessage.isNullOrBlank()) {
            val className = throwable.javaClass.canonicalName ?: throwable.javaClass.simpleName
            "$MESSAGE: $className"
        } else {
            rawMessage
        }
    }

    private fun getThreadDumps(crashedThread: Thread, e: Throwable): List<ThreadDump> {
        return mutableListOf(
            ThreadDump(
                crashed = true,
                name = crashedThread.name,
                state = crashedThread.state.asString(),
                stack = e.loggableStackTrace()
            )
        ) + safeGetAllStacktraces()
            .filterKeys { it != crashedThread }
            .filterValues { it.isNotEmpty() }
            .map { (thread, stackTrace) ->
                ThreadDump(
                    name = thread.name,
                    state = thread.state.asString(),
                    stack = stackTrace.loggableStackTrace(),
                    crashed = false
                )
            }
    }

    private fun safeGetAllStacktraces(): Map<Thread, Array<StackTraceElement>> {
        return try {
            Thread.getAllStackTraces()
        } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
            // coroutines machinery can throw errors here
            sdkCore.internalLogger.log(
                InternalLogger.Level.ERROR,
                InternalLogger.Target.MAINTAINER,
                { "Failed to get all threads dump" },
                t
            )
            emptyMap()
        }
    }

    // endregion

    companion object {
        // If you change these you will have to propagate the changes
        // also into the datadog-native-lib.cpp file inside the dd-sdk-android-ndk module.
        internal const val LOGGER_NAME = CrashReportsFeature.CRASH_FEATURE_NAME
        internal const val MESSAGE = "Application crash detected"
        internal const val MAX_WAIT_FOR_IDLE_TIME_IN_MS = 100L
        internal const val RUM_CRASH_WRITE_TIMEOUT_MS = 1_000L
        internal const val EXECUTOR_NOT_IDLED_WARNING_MESSAGE =
            "Datadog SDK is in an unexpected state due to an ongoing crash. " +
                "Some events could be lost."
        internal const val MISSING_LOGS_FEATURE_INFO =
            "Logs feature is not registered, won't report crash as log."
        internal const val MISSING_RUM_FEATURE_INFO =
            "RUM feature is not registered, won't report crash as RUM event."
        internal const val PROCESSING_FAILURE_MESSAGE = "Failed to process uncaught exception."
    }
}
