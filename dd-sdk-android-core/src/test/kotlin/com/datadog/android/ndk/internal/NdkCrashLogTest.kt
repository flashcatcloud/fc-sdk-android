/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.ndk.internal

import com.datadog.android.utils.forge.Configurator
import com.google.gson.JsonParser
import fr.xgouchet.elmyr.annotation.Forgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.Extensions
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.quality.Strictness

@Extensions(
    ExtendWith(MockitoExtension::class),
    ExtendWith(ForgeExtension::class)
)
@MockitoSettings(strictness = Strictness.LENIENT)
@ForgeConfiguration(Configurator::class)
internal class NdkCrashLogTest {

    @Test
    fun `M deserialize an NdkCrashLog W required`(@Forgery fakeNdkCrashLog: NdkCrashLog) {
        // GIVEN
        val serializedLog = fakeNdkCrashLog.toJson()

        // WHEN
        val deserializedLog: NdkCrashLog = NdkCrashLog.fromJson(serializedLog)

        // THEN
        assertThat(deserializedLog).isEqualTo(fakeNdkCrashLog)
    }

    @Test
    fun `M preserve foreground and background W round trip`(@Forgery crash: NdkCrashLog) {
        listOf(true, false).forEach { foreground ->
            val json = crash.copy(inForeground = foreground).toJson()
            assertThat(json).contains("\"in_foreground\":$foreground")
            assertThat(NdkCrashLog.fromJson(json).inForeground).isEqualTo(foreground)
        }
    }

    @Test
    fun `M preserve crashed process ID W round trip`(@Forgery crash: NdkCrashLog) {
        val withPid = crash.copy(processId = 12345L)
        assertThat(NdkCrashLog.fromJson(withPid.toJson())).isEqualTo(withPid)
    }

    @Test
    fun `M retain ELF images W recovering the native report`(@Forgery crash: NdkCrashLog) {
        val images = JsonParser.parseString(
            """[{"uuid":"00112233445566778899aabbccddeeff01234567","name":"libapp.so","is_system":false}]"""
        ).asJsonArray
        val raw = JsonParser.parseString(crash.toJson()).asJsonObject
        raw.add("binary_images", images)
        val recovered = NdkCrashLog.fromJson(raw.toString())
        assertThat(recovered.binaryImages).isEqualTo(images)
        assertThat(NdkCrashLog.fromJson(recovered.toJson())).isEqualTo(recovered)
        raw.addProperty("binary_images", "invalid")
        assertThat(NdkCrashLog.fromJson(raw.toString())).isEqualTo(crash)
    }

    @Test
    fun `M read legacy native crash W process ID is absent`(@Forgery crash: NdkCrashLog) {
        val legacy = crash.copy(processId = null, inForeground = null)
        assertThat(legacy.toJson()).doesNotContain("process_id", "in_foreground", "binary_images")
        assertThat(NdkCrashLog.fromJson(legacy.toJson())).isEqualTo(legacy)
    }
}
