/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.vitals

import com.datadog.android.api.InternalLogger
import com.datadog.android.core.internal.persistence.file.readBytesSafe
import java.io.File

/**
 * Reads the CPU `utime` based on the `/proc/self/stat` file.
 * cf. documentation https://man7.org/linux/man-pages/man5/procfs.5.html
 */
internal class CPUVitalReader(
    internal val statFile: File = STAT_FILE,
    internal val internalLogger: InternalLogger
) : VitalReader {

    override fun readVitalData(): Double? {
        val stat = statFile.readBytesSafe(internalLogger)?.toString(Charsets.UTF_8) ?: return null
        return CpuUsageReader.cpuTicks(stat, includeSystem = false)
    }

    companion object {

        private const val STAT_PATH = "/proc/self/stat"
        internal val STAT_FILE = File(STAT_PATH)
    }
}
