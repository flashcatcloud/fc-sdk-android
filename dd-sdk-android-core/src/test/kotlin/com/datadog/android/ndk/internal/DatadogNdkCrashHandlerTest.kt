/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.ndk.internal

import com.datadog.android.api.InternalLogger
import com.datadog.android.api.feature.Feature
import com.datadog.android.api.feature.FeatureScope
import com.datadog.android.api.feature.FeatureSdkCore
import com.datadog.android.core.internal.persistence.Deserializer
import com.datadog.android.core.internal.persistence.file.FileReader
import com.datadog.android.privacy.TrackingConsent
import com.datadog.android.utils.forge.Configurator
import com.datadog.android.utils.verifyLog
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import fr.xgouchet.elmyr.Forge
import fr.xgouchet.elmyr.annotation.Forgery
import fr.xgouchet.elmyr.annotation.StringForgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.Extensions
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentCaptor
import org.mockito.Captor
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.firstValue
import org.mockito.kotlin.lastValue
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.mockito.quality.Strictness
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService

@Extensions(
    ExtendWith(MockitoExtension::class),
    ExtendWith(ForgeExtension::class)
)
@MockitoSettings(strictness = Strictness.LENIENT)
@ForgeConfiguration(Configurator::class)
internal class DatadogNdkCrashHandlerTest {

    private lateinit var testedHandler: DatadogNdkCrashHandler

    @Mock
    lateinit var mockExecutorService: ExecutorService

    @Mock
    lateinit var mockNdkCrashLogDeserializer: Deserializer<String, NdkCrashLog>

    @Mock
    lateinit var mockSdkCore: FeatureSdkCore

    @Mock
    lateinit var mockLogsFeatureScope: FeatureScope

    @Mock
    lateinit var mockRumFeatureScope: FeatureScope

    @Mock
    lateinit var mockInternalLogger: InternalLogger

    @Mock
    lateinit var mockEnvFileReader: FileReader<ByteArray>

    @Mock
    lateinit var mockLastRumViewEventProvider: () -> JsonObject?

    lateinit var fakeNdkCacheDir: File

    @Forgery
    lateinit var fakeNdkCrashLog: NdkCrashLog

    @Captor
    lateinit var captureRunnable: ArgumentCaptor<Runnable>

    @TempDir
    lateinit var tempDir: File

    @BeforeEach
    fun `set up`() {
        fakeNdkCacheDir = File(tempDir, DatadogNdkCrashHandler.NDK_CRASH_REPORTS_FOLDER_NAME)
        whenever(mockEnvFileReader.readData(any())) doAnswer {
            it.getArgument<File>(0).readBytes()
        }

        whenever(
            mockSdkCore.getFeature(Feature.LOGS_FEATURE_NAME)
        ) doReturn mockLogsFeatureScope

        whenever(
            mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)
        ) doReturn mockRumFeatureScope

        testedHandler = DatadogNdkCrashHandler(
            tempDir,
            mockExecutorService,
            mockNdkCrashLogDeserializer,
            mockInternalLogger,
            mockLastRumViewEventProvider
        )
    }

    // region prepareData

    @Test
    fun `M retain native crash across restart until RUM acknowledges delivery`() {
        val images = JsonParser.parseString(
            """[{"uuid":"00112233445566778899aabbccddeeff","name":"libapp.so","is_system":false}]"""
        ).asJsonArray
        fakeNdkCrashLog = fakeNdkCrashLog.copy(processId = 12345L, inForeground = false, binaryImages = images)
        whenever(mockExecutorService.execute(any())) doAnswer { it.getArgument<Runnable>(0).run() }
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumFeatureScope
        val view = JsonObject().apply { addProperty("previous-run", true) }
        whenever(mockLastRumViewEventProvider.invoke()) doReturn view
        whenever(mockNdkCrashLogDeserializer.deserialize(any())) doReturn fakeNdkCrashLog
        fakeNdkCacheDir.mkdirs()
        File(fakeNdkCacheDir, DatadogNdkCrashHandler.CRASH_DATA_FILE_NAME).writeText(fakeNdkCrashLog.toJson())
        testedHandler.prepareData()
        assertThat(fakeNdkCacheDir).isEmptyDirectory
        testedHandler.handleNdkCrash(mockSdkCore)
        val restarted = DatadogNdkCrashHandler(
            tempDir,
            mockExecutorService,
            mockNdkCrashLogDeserializer,
            mockInternalLogger,
            { null }
        )
        restarted.prepareData()
        restarted.handleNdkCrash(mockSdkCore)
        val events = argumentCaptor<Map<String, Any?>>()
        verify(mockRumFeatureScope, org.mockito.kotlin.times(2)).sendEvent(events.capture())
        assertThat(events.allValues.map { it["lastViewEvent"] }).containsExactly(view, view)
        assertThat(events.allValues.map { it["inForeground"] }).containsExactly(false, false)
        assertThat(events.allValues.map { it["processId"] }).containsExactly(12345L, 12345L)
        assertThat(events.allValues.map { it["binaryImages"] }).containsExactly(images, images)
        assertThat(
            events.allValues.map {
                it["timestamp"]
            }
        ).containsExactly(fakeNdkCrashLog.timestamp, fakeNdkCrashLog.timestamp)
        @Suppress("UNCHECKED_CAST")
        val acknowledge = events.lastValue["onConsumed"] as () -> Unit
        acknowledge()
        assertThat(File(tempDir, "ndk-crash-delivery")).isEmptyDirectory
    }

    @Test
    fun `M erase retained native crashes W consent withdrawn`() {
        whenever(mockExecutorService.execute(any())) doAnswer { it.getArgument<Runnable>(0).run() }
        whenever(mockNdkCrashLogDeserializer.deserialize(any())) doReturn fakeNdkCrashLog
        fakeNdkCacheDir.mkdirs()
        File(fakeNdkCacheDir, DatadogNdkCrashHandler.CRASH_DATA_FILE_NAME).writeText(fakeNdkCrashLog.toJson())
        testedHandler.prepareData()
        testedHandler.onConsentUpdated(TrackingConsent.GRANTED, TrackingConsent.NOT_GRANTED)
        testedHandler.handleNdkCrash(mockSdkCore)
        assertThat(File(tempDir, "ndk-crash-delivery")).doesNotExist()
        verifyNoInteractions(mockSdkCore)
    }

    @Test
    fun `M read crash data W prepareData()`(
        @StringForgery crashDataStr: String
    ) {
        // Given
        fakeNdkCacheDir.mkdirs()
        File(fakeNdkCacheDir, DatadogNdkCrashHandler.CRASH_DATA_FILE_NAME).writeText(crashDataStr)
        whenever(mockNdkCrashLogDeserializer.deserialize(crashDataStr)) doReturn fakeNdkCrashLog

        // When
        testedHandler.prepareData()

        // Then
        assertThat(testedHandler.lastNdkCrashLog).isNull()
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()
        assertThat(testedHandler.lastNdkCrashLog)
            .isEqualTo(fakeNdkCrashLog)
    }

    @Test
    fun `M read last RUM View event W prepareData()`(
        forge: Forge
    ) {
        // Given
        fakeNdkCacheDir.mkdirs()
        val fakeViewEvent = forge.aFakeViewEvent()
        whenever(mockLastRumViewEventProvider()) doReturn fakeViewEvent.toJson()

        // When
        testedHandler.prepareData()

        // Then
        assertThat(testedHandler.lastRumViewEvent).isNull()
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()
        assertThat(testedHandler.lastRumViewEvent)
            .isEqualTo(fakeViewEvent.toJson())
    }

    @Test
    fun `M do nothing W prepareData() {directory does not exist}`() {
        // When
        testedHandler.prepareData()
        whenever(mockNdkCrashLogDeserializer.deserialize(any())) doReturn mock()

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()
        assertThat(testedHandler.lastRumViewEvent).isNull()
        assertThat(testedHandler.lastNdkCrashLog).isNull()
    }

    @Test
    fun `M clear crash data W prepareData()`(
        @StringForgery crashData: String,
        @StringForgery networkInfo: String,
        @StringForgery userInfo: String
    ) {
        // Given
        fakeNdkCacheDir.mkdirs()

        File(fakeNdkCacheDir, DatadogNdkCrashHandler.CRASH_DATA_FILE_NAME).writeText(crashData)
        File(fakeNdkCacheDir, DatadogNdkCrashHandler.NETWORK_INFO_FILE_NAME)
            .writeText(networkInfo)
        File(fakeNdkCacheDir, DatadogNdkCrashHandler.USER_INFO_FILE_NAME).writeText(userInfo)

        // When
        testedHandler.prepareData()

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()
        assertThat(fakeNdkCacheDir).isEmptyDirectory
    }

    @Test
    fun `M read the crash beacon record W prepareData()`() {
        // Given
        fakeNdkCacheDir.mkdirs()
        File(fakeNdkCacheDir, DatadogNdkCrashHandler.CRASH_BEACON_FILE_NAME)
            .writeText("$FAKE_CRASH_ID sent 105 1700000000000 1700000000123")

        // When
        testedHandler.prepareData()
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()

        // Then
        assertThat(testedHandler.lastCrashBeacon)
            .isEqualTo(CrashBeaconRecord(FAKE_CRASH_ID, "sent", 105L, 1_700_000_000_000L, 1_700_000_000_123L))
        assertThat(fakeNdkCacheDir).isEmptyDirectory
    }

    @Test
    fun `M read no crash beacon record W CrashBeaconRecord parse() { not one }`() {
        listOf(
            "",
            "garbage",
            "$FAKE_CRASH_ID sent 1 2",
            "NOT-A-UUID sent 1 2 3",
            "$FAKE_CRASH_ID sent x 2 3",
            "$FAKE_CRASH_ID sent 1 2 x"
        ).forEach {
            assertThat(CrashBeaconRecord.parse(it)).describedAs(it).isNull()
        }
    }

    // endregion

    // region handleNdkCrash / Logs

    @Test
    fun `M do nothing W handleNdkCrash() {no crash data}`() {
        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()
        verifyNoInteractions(mockSdkCore)
    }

    @Test
    fun `M not send log W handleNdkCrash()`() {
        // Given
        testedHandler.lastNdkCrashLog = fakeNdkCrashLog

        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        verifyNoInteractions(mockSdkCore)
        captureRunnable.firstValue.run()
        verifyNoInteractions(mockLogsFeatureScope, mockInternalLogger)
    }

    // endregion

    // region handleNdkCrash / RUM

    @Test
    fun `M not send RUM event W handleNdkCrash() { RUM feature is not registered }`(
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = forge.aFakeViewEvent()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn null
        testedHandler.lastNdkCrashLog = fakeNdkCrashLog
        testedHandler.lastRumViewEvent = fakeViewEvent.toJson()

        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        verifyNoInteractions(mockSdkCore)
        captureRunnable.firstValue.run()
        mockInternalLogger.verifyLog(
            InternalLogger.Level.INFO,
            InternalLogger.Target.USER,
            DatadogNdkCrashHandler.INFO_RUM_FEATURE_NOT_REGISTERED
        )
    }

    @Test
    fun `M send RUM event without a view W handleNdkCrash() { missing last RUM view event }`() {
        // Given
        testedHandler.lastNdkCrashLog = fakeNdkCrashLog

        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then - RUM reports a crash that belongs to no view known here in a session of its own
        verify(mockExecutorService).execute(captureRunnable.capture())
        verifyNoInteractions(mockSdkCore)
        captureRunnable.firstValue.run()
        verifyRumEventWithAcknowledgement(
            mapOf(
                "type" to "ndk_crash",
                "sourceType" to "ndk",
                "timestamp" to fakeNdkCrashLog.timestamp,
                "timeSinceAppStartMs" to fakeNdkCrashLog.timeSinceAppStartMs,
                "signalName" to fakeNdkCrashLog.signalName,
                "stacktrace" to fakeNdkCrashLog.stacktrace,
                "message" to DatadogNdkCrashHandler.LOG_CRASH_MSG
                    .format(Locale.US, fakeNdkCrashLog.signalName),
                "lastViewEvent" to null
            )
        )
    }

    @Test
    fun `M send RUM event W handleNdkCrash()`(forge: Forge) {
        // Given
        val fakeViewEvent = forge.aFakeViewEvent()
        testedHandler.lastNdkCrashLog = fakeNdkCrashLog
        testedHandler.lastRumViewEvent = fakeViewEvent.toJson()

        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        verifyNoInteractions(mockSdkCore)
        captureRunnable.firstValue.run()
        verifyRumEventWithAcknowledgement(
            mapOf(
                "type" to "ndk_crash",
                "sourceType" to "ndk",
                "timestamp" to fakeNdkCrashLog.timestamp,
                "timeSinceAppStartMs" to fakeNdkCrashLog.timeSinceAppStartMs,
                "signalName" to fakeNdkCrashLog.signalName,
                "stacktrace" to fakeNdkCrashLog.stacktrace,
                "message" to DatadogNdkCrashHandler.LOG_CRASH_MSG
                    .format(Locale.US, fakeNdkCrashLog.signalName),
                "lastViewEvent" to fakeViewEvent.toJson()
            )
        )
    }

    @Test
    fun `M send RUM event under the beacon's id W handleNdkCrash() { crash beacon record }`(forge: Forge) {
        // Given
        val fakeViewEvent = forge.aFakeViewEvent()
        testedHandler.lastNdkCrashLog = fakeNdkCrashLog
        testedHandler.lastRumViewEvent = fakeViewEvent.toJson()
        testedHandler.lastCrashBeacon =
            CrashBeaconRecord(FAKE_CRASH_ID, "timeout", 915L, fakeNdkCrashLog.timestamp, 1_234L)

        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()
        verifyRumEventWithAcknowledgement(
            mapOf(
                "type" to "ndk_crash",
                "sourceType" to "ndk",
                "timestamp" to fakeNdkCrashLog.timestamp,
                "timeSinceAppStartMs" to fakeNdkCrashLog.timeSinceAppStartMs,
                "signalName" to fakeNdkCrashLog.signalName,
                "stacktrace" to fakeNdkCrashLog.stacktrace,
                "message" to DatadogNdkCrashHandler.LOG_CRASH_MSG
                    .format(Locale.US, fakeNdkCrashLog.signalName),
                "lastViewEvent" to fakeViewEvent.toJson(),
                "crashId" to FAKE_CRASH_ID,
                "beaconStatus" to "timeout",
                "beaconDuration" to 915L,
                "crashDate" to 1_234L
            )
        )
        assertThat(testedHandler.lastCrashBeacon).isNull()
    }

    @Test
    fun `M send RUM event under its own id W handleNdkCrash() { record of another crash }`(forge: Forge) {
        // Given
        // A process survived a crash and crashed again later, unarmed: the record is the first's.
        val fakeViewEvent = forge.aFakeViewEvent()
        testedHandler.lastNdkCrashLog = fakeNdkCrashLog
        testedHandler.lastRumViewEvent = fakeViewEvent.toJson()
        testedHandler.lastCrashBeacon =
            CrashBeaconRecord(FAKE_CRASH_ID, "sent", 90L, fakeNdkCrashLog.timestamp - 1L, 1_234L)

        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        captureRunnable.firstValue.run()
        argumentCaptor<Map<*, *>> {
            verify(mockRumFeatureScope).sendEvent(capture())
            assertThat(firstValue.keys.map { it.toString() })
                .doesNotContain("crashId", "beaconStatus", "beaconDuration", "crashDate")
        }
    }

    @Test
    fun `M send RUM event W handleNdkCrash() { override native source type } `(forge: Forge) {
        // Given
        val handler = DatadogNdkCrashHandler(
            tempDir,
            mockExecutorService,
            mockNdkCrashLogDeserializer,
            mockInternalLogger,
            lastRumViewEventProvider = { JsonObject() },
            nativeCrashSourceType = "ndk+il2cpp"
        )

        val fakeViewEvent = forge.aFakeViewEvent()
        handler.lastNdkCrashLog = fakeNdkCrashLog
        handler.lastRumViewEvent = fakeViewEvent.toJson()

        // When
        handler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        verifyNoInteractions(mockSdkCore)
        captureRunnable.firstValue.run()
        verifyRumEventWithAcknowledgement(
            mapOf(
                "type" to "ndk_crash",
                "sourceType" to "ndk+il2cpp",
                "timestamp" to fakeNdkCrashLog.timestamp,
                "timeSinceAppStartMs" to fakeNdkCrashLog.timeSinceAppStartMs,
                "signalName" to fakeNdkCrashLog.signalName,
                "stacktrace" to fakeNdkCrashLog.stacktrace,
                "message" to DatadogNdkCrashHandler.LOG_CRASH_MSG
                    .format(Locale.US, fakeNdkCrashLog.signalName),
                "lastViewEvent" to fakeViewEvent.toJson()
            )
        )
    }

    @Test
    fun `M clear the references W handleNdkCrash()`(
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = forge.aFakeViewEvent()
        testedHandler.lastNdkCrashLog = fakeNdkCrashLog
        testedHandler.lastRumViewEvent = fakeViewEvent.toJson()

        // When
        testedHandler.handleNdkCrash(mockSdkCore)

        // Then
        verify(mockExecutorService).execute(captureRunnable.capture())
        verifyNoInteractions(mockSdkCore)
        captureRunnable.lastValue.run()

        assertThat(testedHandler.lastNdkCrashLog).isNull()
        assertThat(testedHandler.lastRumViewEvent).isNull()
    }

    // endregion

    // region Internal

    // TODO RUMM-0000 We don't have an access to RUM models from core. So we fake the class.
    // Ideally it would be nice to have the real model (maybe generate the one for the test
    // runtime classpath only somehow)
    private class ViewEvent(val applicationId: String, val sessionId: String, val viewId: String) {
        fun toJson(): JsonObject {
            return JsonObject().apply {
                add(
                    "application",
                    JsonObject().apply { this.addProperty("id", applicationId) }
                )
                add(
                    "session",
                    JsonObject().apply { this.addProperty("id", sessionId) }
                )
                add(
                    "view",
                    JsonObject().apply { this.addProperty("id", viewId) }
                )
            }
        }
    }

    private fun Forge.aFakeViewEvent(): ViewEvent = ViewEvent(
        applicationId = getForgery<UUID>().toString(),
        sessionId = getForgery<UUID>().toString(),
        viewId = getForgery<UUID>().toString()
    )

    // endregion

    private companion object {
        const val FAKE_CRASH_ID = "6a1f0c2e-3b4d-4e5f-8a9b-0c1d2e3f4a5b"
    }

    @Test
    fun `M ninth crash survives draining the full delivery queue`() {
        whenever(mockExecutorService.execute(any())) doAnswer { it.getArgument<Runnable>(0).run() }
        val base = 1700000000000L
        val dir = File(tempDir, "ndk-crash-delivery").apply { mkdirs() }
        repeat(8) { i ->
            val crash = fakeNdkCrashLog.copy(timestamp = base + i, processId = i.toLong())
            File(dir, "$i.json").writeText("{\"crash\":" + crash.toJson() + "}")
        }
        fakeNdkCrashLog = fakeNdkCrashLog.copy(timestamp = base + 8, processId = 8L)
        whenever(mockNdkCrashLogDeserializer.deserialize(any())) doAnswer { NdkCrashLog.fromJson(it.getArgument(0)) }
        fakeNdkCacheDir.mkdirs()
        val source = File(fakeNdkCacheDir, DatadogNdkCrashHandler.CRASH_DATA_FILE_NAME)
        source.writeText(fakeNdkCrashLog.toJson())
        testedHandler.prepareData()
        testedHandler.handleNdkCrash(mockSdkCore)
        val pending = argumentCaptor<Map<String, Any?>>()
        verify(mockRumFeatureScope, org.mockito.kotlin.times(9)).sendEvent(pending.capture())
        assertThat(source.exists()).isTrue()
        pending.allValues.filter { it["timestamp"] != base + 8 }.forEach {
            @Suppress("UNCHECKED_CAST")
            val ack = it["onConsumed"] as () -> Unit
            ack()
        }
        assertThat(dir.listFiles()!!.any { it.readText().contains((base + 8).toString()) }).isTrue()
        testedHandler.handleNdkCrash(mockSdkCore)
        // Simulate the next native crash replacing the single raw crash_log, then another launch.
        source.writeText(fakeNdkCrashLog.copy(timestamp = base + 9, processId = 9L).toJson())
        val next =
            DatadogNdkCrashHandler(
                tempDir,
                mockExecutorService,
                mockNdkCrashLogDeserializer,
                mockInternalLogger,
                { null }
            )
        next.prepareData()
        next.handleNdkCrash(mockSdkCore)
        val all = argumentCaptor<Map<String, Any?>>()
        verify(mockRumFeatureScope, org.mockito.kotlin.atLeastOnce()).sendEvent(all.capture())
        assertThat(all.allValues.map { it["timestamp"] }).contains(base + 8)
    }

    @Test
    fun `M orphan temporary envelope older than retention is swept`() {
        whenever(mockExecutorService.execute(any())) doAnswer { it.getArgument<Runnable>(0).run() }
        val dir = File(tempDir, "ndk-crash-delivery").apply { mkdirs() }
        val orphan = File(dir, "orphan.tmp").apply {
            writeText("{}")
            setLastModified(System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(8))
        }
        testedHandler.prepareData()
        assertThat(orphan.exists()).isFalse()
    }

    private fun verifyRumEventWithAcknowledgement(expected: Map<String, Any?>) {
        val events = argumentCaptor<Map<String, Any?>>()
        verify(mockRumFeatureScope).sendEvent(events.capture())
        assertThat(events.firstValue["onConsumed"]).isInstanceOf(Function0::class.java)
        assertThat(events.firstValue - "onConsumed").isEqualTo(expected)
    }
}
