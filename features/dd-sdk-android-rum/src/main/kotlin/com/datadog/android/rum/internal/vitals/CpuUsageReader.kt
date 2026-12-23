/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.vitals

import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.datadog.android.api.InternalLogger
import com.datadog.android.core.internal.persistence.file.readBytesSafe
import java.io.File

/** Process and main-thread user + system CPU seconds, independent of the legacy user ticks. */
internal class CpuUsageReader(
    private val internalLogger: InternalLogger,
    private val processStat: File = File("/proc/self/stat"),
    private val mainThreadStat: File = File("/proc/self/task/${Process.myPid()}/stat"),
    private val ticksPerSecond: Long = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(-1),
    private val clock: () -> Double = { SystemClock.elapsedRealtimeNanos() / NANOS_PER_SECOND }
) {
    fun read(): CpuUsageSample? {
        if (ticksPerSecond <= 0) return null
        val process = readTicks(processStat) ?: return null
        val main = readTicks(mainThreadStat) ?: return null
        return CpuUsageSample(process / ticksPerSecond, main / ticksPerSecond, clock())
    }

    private fun readTicks(file: File): Double? {
        val text = file.readBytesSafe(internalLogger)?.toString(Charsets.UTF_8) ?: return null
        return cpuTicks(text)
    }

    internal companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000.0
        private const val USER_TIME_INDEX = 11

        // comm (field 2) may contain spaces and parentheses. Fields after its LAST ')' start at state (3).
        fun cpuTicks(stat: String, includeSystem: Boolean = true): Double? {
            val end = stat.lastIndexOf(')')
            if (end < 0) return null
            // Stop at stime. Avoid compiling a regex and splitting every field on every sample.
            var start = end + 1
            repeat(USER_TIME_INDEX) {
                while (start < stat.length && stat[start].isWhitespace()) start++
                while (start < stat.length && !stat[start].isWhitespace()) start++
            }
            fun nextTicks(): Long? {
                while (start < stat.length && stat[start].isWhitespace()) start++
                val first = start
                while (start < stat.length && !stat[start].isWhitespace()) start++
                return stat.substring(first, start).toLongOrNull()?.takeIf { it >= 0 }
            }
            val user = nextTicks() ?: return null
            if (!includeSystem) return user.toDouble()
            val system = nextTicks() ?: return null
            return user.toDouble() + system
        }
    }
}
