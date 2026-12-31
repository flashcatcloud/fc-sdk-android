/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import com.datadog.android.api.InternalLogger
import com.datadog.android.api.context.DatadogContext
import com.datadog.android.api.context.UserInfo
import com.datadog.android.api.feature.EventWriteScope
import com.datadog.android.api.feature.Feature
import com.datadog.android.api.feature.FeatureScope
import com.datadog.android.api.storage.DataWriter
import com.datadog.android.api.storage.EventBatchWriter
import com.datadog.android.api.storage.EventType
import com.datadog.android.api.storage.RawBatchEvent
import com.datadog.android.core.InternalSdkCore
import com.datadog.android.core.feature.event.ThreadDump
import com.datadog.android.core.internal.persistence.Deserializer
import com.datadog.android.core.persistence.Serializer
import com.datadog.android.internal.time.TimeProvider
import com.datadog.android.rum.RumErrorSource
import com.datadog.android.rum.assertj.ErrorEventAssert
import com.datadog.android.rum.assertj.ViewEventAssert
import com.datadog.android.rum.internal.anr.ANRDetectorRunnable
import com.datadog.android.rum.internal.anr.AndroidTraceParser
import com.datadog.android.rum.internal.domain.RumContext
import com.datadog.android.rum.internal.domain.RumDataWriter
import com.datadog.android.rum.internal.domain.event.RumEventMeta
import com.datadog.android.rum.internal.domain.scope.toErrorSchemaType
import com.datadog.android.rum.model.ErrorEvent
import com.datadog.android.rum.model.ViewEvent
import com.datadog.android.rum.utils.forge.Configurator
import com.datadog.android.rum.utils.verifyLog
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import fr.xgouchet.elmyr.Forge
import fr.xgouchet.elmyr.annotation.FloatForgery
import fr.xgouchet.elmyr.annotation.Forgery
import fr.xgouchet.elmyr.annotation.IntForgery
import fr.xgouchet.elmyr.annotation.LongForgery
import fr.xgouchet.elmyr.annotation.StringForgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.Extensions
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mock
import org.mockito.Mockito.mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.mockito.quality.Strictness
import java.io.IOException
import java.util.concurrent.TimeUnit

@Extensions(
    ExtendWith(MockitoExtension::class),
    ExtendWith(ForgeExtension::class)
)
@MockitoSettings(strictness = Strictness.LENIENT)
@ForgeConfiguration(Configurator::class)
internal class DatadogLateCrashReporterTest {

    private lateinit var testedHandler: LateCrashReporter

    @Mock
    lateinit var mockSdkCore: InternalSdkCore

    @Mock
    lateinit var mockRumFeatureScope: FeatureScope

    @Mock
    lateinit var mockRumWriter: DataWriter<Any>

    @Mock
    lateinit var mockRumEventDeserializer: Deserializer<JsonObject, Any>

    @Mock
    lateinit var mockEventBatchWriter: EventBatchWriter

    @Mock
    lateinit var mockEventWriteScope: EventWriteScope

    @Mock
    lateinit var mockAndroidTraceParser: AndroidTraceParser

    @Mock
    lateinit var mockInternalLogger: InternalLogger

    @Mock
    lateinit var mockTimeProvider: TimeProvider

    @LongForgery(min = 0L)
    var fakeCurrentTimeMs: Long = 0L

    @Forgery
    lateinit var fakeDatadogContext: DatadogContext

    private var fakeNewSession: DatadogLateCrashReporter.CrashSession? = null
    private var drawCount = 0

    @BeforeEach
    fun `set up`(forge: Forge) {
        // Views are dated on the server clock, crashes on the device clock: a sane device clock.
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = forge.aLong(min = -60_000L, max = 60_000L))
        )
        whenever(mockRumWriter.write(any(), any(), any())) doReturn true
        whenever(mockSdkCore.internalLogger) doReturn mockInternalLogger
        whenever(mockTimeProvider.getDeviceTimestampMillis()) doReturn fakeCurrentTimeMs
        whenever(mockSdkCore.timeProvider) doReturn mockTimeProvider
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumFeatureScope

        whenever(mockEventWriteScope.invoke(any())) doAnswer {
            val callback = it.getArgument<(EventBatchWriter) -> Unit>(0)
            callback.invoke(mockEventBatchWriter)
        }
        whenever(mockRumFeatureScope.withWriteContext(any(), any())) doAnswer {
            val callback = it.getArgument<(DatadogContext, EventWriteScope) -> Unit>(it.arguments.lastIndex)
            callback.invoke(fakeDatadogContext, mockEventWriteScope)
        }

        testedHandler = DatadogLateCrashReporter(
            sdkCore = mockSdkCore,
            rumEventDeserializer = mockRumEventDeserializer,
            androidTraceParser = mockAndroidTraceParser,
            drawNewSession = {
                drawCount++
                fakeNewSession
            }
        )
    }

    // region handleNdkCrashEvent

    @Test
    fun `M report full ELF IDs W native crash with mixed valid and malformed images`(@Forgery view: ViewEvent) {
        val previous = view.copy(date = fakeCurrentTimeMs)
        val snapshot = previous.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(snapshot)).doReturn(previous)
        val id = "00112233445566778899aabbccddeeff01234567"
        val stack = "0  pc 00000012  /data/base.apk!/lib/arm64-v8a/libapp.so\n"
        val images = JsonParser.parseString(
            """[null,{},{"name":"libbad.so","uuid":"abc","is_system":false},
                {"name":"libapp.so","uuid":"$id","arch":"arm64","load_address":"0x7f123000","is_system":false}]"""
        ).asJsonArray
        val event = mapOf(
            "timestamp" to previous.deviceDate(),
            "signalName" to "SIGSEGV",
            "stacktrace" to stack,
            "message" to "native crash",
            "binaryImages" to images,
            "lastViewEvent" to snapshot
        )
        testedHandler.handleNdkCrashEvent(event, mockRumWriter)
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = (firstValue as ErrorEvent).toJson().asJsonObject.getAsJsonObject("error")
            assertThat(error.get("stack").asString).isEqualTo(stack)
            val sent = error.getAsJsonArray("binary_images")
            assertThat(sent.size()).isEqualTo(1)
            assertThat(sent[0]).isEqualTo(images[3])
        }
    }

    @Test
    fun `M send RUM view+error W handleNdkCrashEvent()`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @LongForgery(min = 1) fakeTimeSinceAppStartMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent,
        @Forgery fakeUserInfo: UserInfo,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            ),
            usr = ViewEvent.Usr(
                id = fakeUserInfo.id,
                name = fakeUserInfo.name,
                email = fakeUserInfo.email,
                anonymousId = fakeUserInfo.anonymousId,
                additionalProperties = fakeUserInfo.additionalProperties.toMutableMap()
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson))
            .doReturn(fakeViewEvent)

        val fakeEvent = mapOf(
            "timestamp" to fakeTimestamp,
            "timeSinceAppStartMs" to fakeTimeSinceAppStartMs,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))

            assertThat((firstValue as ErrorEvent).error.binaryImages).isNull()
            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasApplicationId(fakeViewEvent.application.id)
                .hasSessionId(fakeViewEvent.session.id)
                .hasView(
                    fakeViewEvent.view.id,
                    fakeViewEvent.view.name,
                    fakeViewEvent.view.url
                )
                .hasBuildId(fakeDatadogContext.appBuildId)
                .hasMessage(crashMessage)
                .hasStackTrace(fakeStacktrace)
                .isCrash(true)
                .hasErrorSource(RumErrorSource.SOURCE)
                .hasErrorSourceType(ErrorEvent.SourceType.NDK)
                .hasTimestamp(fakeTimestamp + fakeServerOffset)
                .hasUserInfo(
                    UserInfo(
                        fakeViewEvent.usr?.anonymousId,
                        fakeViewEvent.usr?.id,
                        fakeViewEvent.usr?.name,
                        fakeViewEvent.usr?.email,
                        fakeViewEvent.usr?.additionalProperties.orEmpty()
                    )
                )
                .hasErrorType(fakeSignalName)
                .hasErrorCategory(ErrorEvent.Category.EXCEPTION)
                .hasTimeSinceAppStart(fakeTimeSinceAppStartMs)
                .hasDeviceInfo(
                    fakeDatadogContext.deviceInfo.deviceName,
                    fakeDatadogContext.deviceInfo.deviceModel,
                    fakeDatadogContext.deviceInfo.deviceBrand,
                    fakeDatadogContext.deviceInfo.deviceType.toErrorSchemaType(),
                    fakeDatadogContext.deviceInfo.architecture
                )
                .hasOsInfo(
                    fakeDatadogContext.deviceInfo.osName,
                    fakeDatadogContext.deviceInfo.osVersion,
                    fakeDatadogContext.deviceInfo.osMajorVersion
                )

            ViewEventAssert.assertThat(secondValue as ViewEvent)
                .hasVersion(fakeViewEvent.dd.documentVersion + 1)
                .hasCrashCount((fakeViewEvent.view.crash?.count ?: 0) + 1)
                .isActive(false)
        }
    }

    @Test
    fun `M report the crashed build W handleNdkCrashEvent() { app updated since the crash }`(
        @Forgery viewEvent: ViewEvent,
        @IntForgery(min = 1, max = 1_000_000) fakeCrashedVersionCode: Int
    ) {
        // Given
        val lastView = viewEvent.copy(
            date = fakeCurrentTimeMs - 1_000L,
            buildVersion = fakeCrashedVersionCode.toString()
        )
        fakeDatadogContext = fakeDatadogContext.copy(versionCode = fakeCrashedVersionCode + 1)
        val lastViewJson = lastView.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(lastViewJson)) doReturn lastView

        // When
        testedHandler.handleNdkCrashEvent(ndkCrash(lastView.deviceDate(), lastViewJson), mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            ErrorEventAssert.assertThat(firstValue as ErrorEvent).hasBuildVersion(fakeCrashedVersionCode)
        }
    }

    @Test
    fun `M write the crash under the beacon's id W handleNdkCrashEvent() { crash beacon record }`(
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @Forgery viewEvent: ViewEvent
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(date = fakeCurrentTimeMs)
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)).doReturn(fakeViewEvent)
        val fakeCrashId = "6a1f0c2e-3b4d-4e5f-8a9b-0c1d2e3f4a5b"

        // When
        testedHandler.handleNdkCrashEvent(
            mapOf(
                "timestamp" to fakeTimestamp,
                "timeSinceAppStartMs" to 4_000L,
                "signalName" to "SIGSEGV",
                "stacktrace" to "stack",
                "message" to "NDK crash detected with signal: SIGSEGV",
                "lastViewEvent" to fakeViewEventJson,
                "crashId" to fakeCrashId,
                "beaconStatus" to "sent",
                "beaconDuration" to 105L,
                "inForeground" to true,
                "crashDate" to 1_700_000_000_123L
            ),
            mockRumWriter
        )

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, atLeastOnce()).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = allValues.filterIsInstance<ErrorEvent>().single()
            assertThat(error.view.inForeground).isTrue()
            assertThat(error.error.id).isEqualTo(fakeCrashId)
            assertThat(error.error.beacon).isEqualTo(ErrorEvent.Beacon(status = "sent", duration = 105L))
            assertThat(error.error.timeSinceAppStart).isEqualTo(4_000L)
            assertThat(error.date).isEqualTo(1_700_000_000_123L)
        }
    }

    @Test
    fun `M report the view of a session kept on error however old W handleNdkCrashEvent()`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given - a withheld session uploaded nothing: this view is the only one the intake will get
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD + 1,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD * 4
            ),
            session = viewEvent.session.copy(sampledForError = true)
        )
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        val fakeEvent = mapOf(
            "timestamp" to fakeTimestamp,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then - the crash and the view, unlike a collected session's view this old
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = firstValue as ErrorEvent
            assertThat(error.session.sampled).isFalse()
            assertThat(error.view.inForeground).isNull()
            assertThat((secondValue as ViewEvent).session.sampledForError).isTrue
        }
    }

    @Test
    fun `M report the crash of a session kept on error W handleNdkCrashEvent()`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent
    ) {
        // Given - the last view a withheld session wrote locally: rate 0 and the marker
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - 1000,
            session = viewEvent.session.copy(sampledForError = true),
            dd = viewEvent.dd.copy(configuration = ViewEvent.Configuration(sessionSampleRate = 0f))
        )
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        val fakeEvent = mapOf(
            "timestamp" to fakeTimestamp,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then - the crash is reported, standing for itself, and the view keeps the marker
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = firstValue as ErrorEvent
            assertThat(error.session.id).isEqualTo(fakeViewEvent.session.id)
            assertThat(error.dd.configuration?.sessionSampleRate).isEqualTo(0f)
            val view = secondValue as ViewEvent
            assertThat(view.session.sampledForError).isTrue
            assertThat(view.dd.configuration?.sessionSampleRate).isEqualTo(0f)
            assertThat(view.view.crash?.count).isEqualTo((fakeViewEvent.view.crash?.count ?: 0) + 1)
        }
    }

    @Test
    fun `M write the view ahead of the crash W handleNdkCrashEvent() {session kept on error}`(
        @StringForgery crashMessage: String,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent
    ) {
        // Given - the intake builds the session out of the first view it sees
        val mockRumDataWriter = mock<RumDataWriter>()
        val serializedError = RawBatchEvent(data = "crash".toByteArray())
        whenever(mockRumDataWriter.serializeLateCrash(any<ErrorEvent>(), any())) doReturn serializedError
        val serializedView = RawBatchEvent(data = "view".toByteArray())
        whenever(mockRumDataWriter.serializeLateCrash(any<ViewEvent>(), any())) doReturn serializedView
        whenever(mockRumDataWriter.writeSerialized(any(), any(), any())) doReturn true
        whenever(mockRumDataWriter.write(any(), any(), any())) doReturn true
        val fakeEvent =
            sessionKeptOnErrorNdkCrash(viewEvent, crashMessage, fakeSignalName, fakeStacktrace)

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumDataWriter)

        // Then
        inOrder(mockRumDataWriter) {
            verify(mockRumDataWriter).serializeLateCrash(any<ErrorEvent>(), eq(false))
            verify(mockRumDataWriter).serializeLateCrash(any<ViewEvent>(), eq(false))
            verify(mockRumDataWriter).writeSerialized(mockEventBatchWriter, serializedView, EventType.CRASH)
            verify(mockRumDataWriter).writeSerialized(mockEventBatchWriter, serializedError, EventType.CRASH)
        }
    }

    @Test
    fun `M write nothing W handleNdkCrashEvent() {session kept on error, crash not serializable}`(
        @StringForgery crashMessage: String,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent
    ) {
        // Given - the view alone would be a kept session without the error it was kept for
        val mockRumDataWriter = mock<RumDataWriter>()
        whenever(mockRumDataWriter.serialize(any())) doReturn null
        val fakeEvent =
            sessionKeptOnErrorNdkCrash(viewEvent, crashMessage, fakeSignalName, fakeStacktrace)

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumDataWriter)

        // Then
        verify(mockRumDataWriter, never()).write(any(), any(), any())
        verify(mockRumDataWriter, never()).writeSerialized(any(), any(), any())
    }

    private fun sessionKeptOnErrorNdkCrash(
        viewEvent: ViewEvent,
        crashMessage: String,
        fakeSignalName: String,
        fakeStacktrace: String
    ): Map<String, Any> {
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - 1000,
            session = viewEvent.session.copy(sampledForError = true)
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        return mapOf(
            "timestamp" to fakeViewEvent.deviceDate() + 1,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )
    }

    @Test
    fun `M send RUM view+error W handleNdkCrashEvent() {source_type set}`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @LongForgery(min = 1) fakeTimeSinceAppStartMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent,
        @Forgery fakeUserInfo: UserInfo,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            ),
            usr = ViewEvent.Usr(
                id = fakeUserInfo.id,
                name = fakeUserInfo.name,
                email = fakeUserInfo.email,
                anonymousId = fakeUserInfo.anonymousId,
                additionalProperties = fakeUserInfo.additionalProperties.toMutableMap()
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson))
            .doReturn(fakeViewEvent)

        val fakeEvent = mapOf(
            "sourceType" to "ndk+il2cpp",
            "timestamp" to fakeTimestamp,
            "timeSinceAppStartMs" to fakeTimeSinceAppStartMs,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))

            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasApplicationId(fakeViewEvent.application.id)
                .hasSessionId(fakeViewEvent.session.id)
                .hasView(
                    fakeViewEvent.view.id,
                    fakeViewEvent.view.name,
                    fakeViewEvent.view.url
                )
                .hasBuildId(fakeDatadogContext.appBuildId)
                .hasMessage(crashMessage)
                .hasStackTrace(fakeStacktrace)
                .isCrash(true)
                .hasErrorSource(RumErrorSource.SOURCE)
                .hasErrorSourceType(ErrorEvent.SourceType.NDK_IL2CPP)
                .hasTimestamp(fakeTimestamp + fakeServerOffset)
                .hasUserInfo(
                    UserInfo(
                        fakeViewEvent.usr?.anonymousId,
                        fakeViewEvent.usr?.id,
                        fakeViewEvent.usr?.name,
                        fakeViewEvent.usr?.email,
                        fakeViewEvent.usr?.additionalProperties.orEmpty()
                    )
                )
                .hasErrorType(fakeSignalName)
                .hasErrorCategory(ErrorEvent.Category.EXCEPTION)
                .hasTimeSinceAppStart(fakeTimeSinceAppStartMs)
                .hasDeviceInfo(
                    fakeDatadogContext.deviceInfo.deviceName,
                    fakeDatadogContext.deviceInfo.deviceModel,
                    fakeDatadogContext.deviceInfo.deviceBrand,
                    fakeDatadogContext.deviceInfo.deviceType.toErrorSchemaType(),
                    fakeDatadogContext.deviceInfo.architecture
                )
                .hasOsInfo(
                    fakeDatadogContext.deviceInfo.osName,
                    fakeDatadogContext.deviceInfo.osVersion,
                    fakeDatadogContext.deviceInfo.osMajorVersion
                )

            ViewEventAssert.assertThat(secondValue as ViewEvent)
                .hasVersion(fakeViewEvent.dd.documentVersion + 1)
                .hasCrashCount((fakeViewEvent.view.crash?.count ?: 0) + 1)
                .isActive(false)
        }
    }

    @Test
    fun `M send RUM view+error W handleNdkCrashEvent() {invalid source_type set}`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @LongForgery(min = 1) fakeTimeSinceAppStartMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent,
        @Forgery fakeUserInfo: UserInfo,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            ),
            usr = ViewEvent.Usr(
                id = fakeUserInfo.id,
                name = fakeUserInfo.name,
                email = fakeUserInfo.email,
                anonymousId = fakeUserInfo.anonymousId,
                additionalProperties = fakeUserInfo.additionalProperties.toMutableMap()
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson))
            .doReturn(fakeViewEvent)

        val fakeEvent = mapOf(
            "sourceType" to "invalid",
            "timestamp" to fakeTimestamp,
            "fakeTimeSinceAppStartMs" to fakeTimeSinceAppStartMs,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))

            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasErrorSourceType(ErrorEvent.SourceType.NDK)
        }
    }

    @Test
    fun `M send RUM view+error W handleNdkCrashEvent() {view without usr}`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @LongForgery(min = 1) fakeTimeSinceAppStartMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            ),
            usr = null
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        val fakeEvent = mapOf(
            "timestamp" to fakeTimestamp,
            "timeSinceAppStartMs" to fakeTimeSinceAppStartMs,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson))
            .doReturn(fakeViewEvent)

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))

            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasApplicationId(fakeViewEvent.application.id)
                .hasSessionId(fakeViewEvent.session.id)
                .hasView(
                    fakeViewEvent.view.id,
                    fakeViewEvent.view.name,
                    fakeViewEvent.view.url
                )
                .hasBuildId(fakeDatadogContext.appBuildId)
                .hasMessage(crashMessage)
                .hasStackTrace(fakeStacktrace)
                .isCrash(true)
                .hasErrorSource(RumErrorSource.SOURCE)
                .hasErrorSourceType(ErrorEvent.SourceType.NDK)
                .hasTimestamp(fakeTimestamp + fakeServerOffset)
                .hasNoUserInfo()
                .hasErrorType(fakeSignalName)
                .hasErrorCategory(ErrorEvent.Category.EXCEPTION)
                .hasTimeSinceAppStart(fakeTimeSinceAppStartMs)
                .hasDeviceInfo(
                    fakeDatadogContext.deviceInfo.deviceName,
                    fakeDatadogContext.deviceInfo.deviceModel,
                    fakeDatadogContext.deviceInfo.deviceBrand,
                    fakeDatadogContext.deviceInfo.deviceType.toErrorSchemaType(),
                    fakeDatadogContext.deviceInfo.architecture
                )
                .hasOsInfo(
                    fakeDatadogContext.deviceInfo.osName,
                    fakeDatadogContext.deviceInfo.osVersion,
                    fakeDatadogContext.deviceInfo.osMajorVersion
                )

            ViewEventAssert.assertThat(secondValue as ViewEvent)
                .hasVersion(fakeViewEvent.dd.documentVersion + 1)
                .hasCrashCount((fakeViewEvent.view.crash?.count ?: 0) + 1)
                .isActive(false)
        }
    }

    @Test
    fun `M send only RUM error W handleNdkCrashEvent() {view is too old}`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 0, max = 1_000) fakeCrashDelayMs: Long,
        @LongForgery(min = 1) fakeTimeSinceAppStartMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent,
        @Forgery fakeUserInfo: UserInfo,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD + 1,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD * 4
            ),
            usr = ViewEvent.Usr(
                id = fakeUserInfo.id,
                name = fakeUserInfo.name,
                email = fakeUserInfo.email,
                anonymousId = fakeUserInfo.anonymousId,
                additionalProperties = fakeUserInfo.additionalProperties.toMutableMap()
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        // The crash follows the last view the crashed run wrote.
        val fakeTimestamp = fakeViewEvent.deviceDate() + fakeCrashDelayMs
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson))
            .doReturn(fakeViewEvent)
        val expectedErrorEventSource = with(fakeViewEvent.source) {
            if (this != null) {
                ErrorEvent.ErrorEventSource.fromJson(this.toJson().asString)
            } else {
                null
            }
        }
        val fakeEvent = mapOf(
            "timestamp" to fakeTimestamp,
            "timeSinceAppStartMs" to fakeTimeSinceAppStartMs,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(1)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))

            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasApplicationId(fakeViewEvent.application.id)
                .hasSessionId(fakeViewEvent.session.id)
                .hasBuildId(fakeDatadogContext.appBuildId)
                .hasView(
                    fakeViewEvent.view.id,
                    fakeViewEvent.view.name,
                    fakeViewEvent.view.url
                )
                .hasMessage(crashMessage)
                .hasStackTrace(fakeStacktrace)
                .isCrash(true)
                .hasErrorSource(RumErrorSource.SOURCE)
                .hasErrorSourceType(ErrorEvent.SourceType.NDK)
                .hasTimestamp(fakeTimestamp + fakeServerOffset)
                .hasUserInfo(
                    UserInfo(
                        fakeViewEvent.usr?.anonymousId,
                        fakeViewEvent.usr?.id,
                        fakeViewEvent.usr?.name,
                        fakeViewEvent.usr?.email,
                        fakeViewEvent.usr?.additionalProperties.orEmpty()
                    )
                )
                .hasErrorType(fakeSignalName)
                .hasErrorCategory(ErrorEvent.Category.EXCEPTION)
                .hasTimeSinceAppStart(fakeTimeSinceAppStartMs)
                .hasSource(expectedErrorEventSource)
                .hasDeviceInfo(
                    fakeDatadogContext.deviceInfo.deviceName,
                    fakeDatadogContext.deviceInfo.deviceModel,
                    fakeDatadogContext.deviceInfo.deviceBrand,
                    fakeDatadogContext.deviceInfo.deviceType.toErrorSchemaType(),
                    fakeDatadogContext.deviceInfo.architecture
                )
                .hasOsInfo(
                    fakeDatadogContext.deviceInfo.osName,
                    fakeDatadogContext.deviceInfo.osVersion,
                    fakeDatadogContext.deviceInfo.osMajorVersion
                )
        }
    }

    @Test
    fun `M not send RUM event W handleNdkCrashEvent() { RUM feature is not registered }`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 1) fakeTimestamp: Long,
        @LongForgery(min = 1) fakeTimeSinceAppStartMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent
    ) {
        // Given
        val fakeViewEventJson = viewEvent.toJson().asJsonObject
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn null
        val fakeEvent = mapOf(
            "timestamp" to fakeTimestamp,
            "timeSinceAppStartMs" to fakeTimeSinceAppStartMs,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter, mockEventBatchWriter)
        mockInternalLogger.verifyLog(
            InternalLogger.Level.INFO,
            InternalLogger.Target.USER,
            DatadogLateCrashReporter.INFO_RUM_FEATURE_NOT_REGISTERED
        )
    }

    @Test
    fun `M draw a session of its own W handleNdkCrashEvent() { view json deserialization fails }`(
        @StringForgery crashMessage: String,
        @LongForgery(min = 1) fakeTimestamp: Long,
        @LongForgery(min = 1) fakeTimeSinceAppStartMs: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery fakeViewEventJson: JsonObject
    ) {
        // Given
        val fakeEvent = mutableMapOf(
            "timestamp" to fakeTimestamp,
            "timeSinceAppStartMs" to fakeTimeSinceAppStartMs,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn null

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then - an unreadable view is no view: the session is drawn, and here not kept
        assertThat(drawCount).isEqualTo(1)
        verifyNoInteractions(mockRumWriter, mockEventBatchWriter)
    }

    @ParameterizedTest
    @EnumSource(ValueMissingType::class)
    fun `M not send RUM event W handleNdkCrashEvent() { corrupted event }`(
        missingType: ValueMissingType,
        @StringForgery crashMessage: String,
        @LongForgery(min = 1) fakeTimestamp: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeStacktrace: String,
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEventJson = viewEvent.toJson().asJsonObject
        val fakeEvent = mutableMapOf(
            "timestamp" to fakeTimestamp,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to crashMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // The last view is not mandatory, see the tests of a crash with no last view.
        val mandatoryKeys = fakeEvent.keys - "lastViewEvent"
        when (missingType) {
            ValueMissingType.MISSING -> fakeEvent.remove(forge.anElementFrom(mandatoryKeys))
            ValueMissingType.NULL -> fakeEvent[forge.anElementFrom(mandatoryKeys)] = null
            ValueMissingType.WRONG_TYPE -> fakeEvent[forge.anElementFrom(mandatoryKeys)] = Any()
        }

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter, mockEventBatchWriter)
        mockInternalLogger.verifyLog(
            InternalLogger.Level.WARN,
            InternalLogger.Target.USER,
            DatadogLateCrashReporter.NDK_CRASH_EVENT_MISSING_MANDATORY_FIELDS
        )
    }

    //endregion

    // region handleAnrCrash

    @Test
    fun `M send RUM view+error W handleAnrCrash()`(
        @Forgery viewEvent: ViewEvent,
        @Forgery fakeUserInfo: UserInfo,
        forge: Forge
    ) {
        // Given
        val fakeCrashedVersionCode = fakeDatadogContext.versionCode + 1
        val fakeViewEvent = viewEvent.copy(
            buildVersion = fakeCrashedVersionCode.toString(),
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            ),
            usr = ViewEvent.Usr(
                id = fakeUserInfo.id,
                name = fakeUserInfo.name,
                email = fakeUserInfo.email,
                anonymousId = fakeUserInfo.anonymousId,
                additionalProperties = fakeUserInfo.additionalProperties.toMutableMap()
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)

        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val fakeThreadsDump = forge.anrCrashThreadDump()
        whenever(mockAndroidTraceParser.parse(any())) doReturn fakeThreadsDump
        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verify(mockRumFeatureScope).withWriteContext(eq(setOf(Feature.RUM_FEATURE_NAME)), any())
        argumentCaptor<Any> {
            inOrder(mockSdkCore, mockRumWriter) {
                verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
                verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
            }

            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasApplicationId(fakeViewEvent.application.id)
                .hasSessionId(fakeViewEvent.session.id)
                .hasView(
                    fakeViewEvent.view.id,
                    fakeViewEvent.view.name,
                    fakeViewEvent.view.url
                )
                .hasBuildId(fakeDatadogContext.appBuildId)
                .hasBuildVersion(fakeCrashedVersionCode)
                .hasMessage(ANRDetectorRunnable.ANR_MESSAGE)
                .hasStackTrace(fakeThreadsDump.first { it.name == "main" }.stack)
                .isCrash(true)
                .hasErrorSource(RumErrorSource.SOURCE)
                .hasErrorSourceType(ErrorEvent.SourceType.ANDROID)
                .hasTimestamp(fakeTimestamp + fakeServerOffset)
                .hasUserInfo(
                    UserInfo(
                        fakeViewEvent.usr?.anonymousId,
                        fakeViewEvent.usr?.id,
                        fakeViewEvent.usr?.name,
                        fakeViewEvent.usr?.email,
                        fakeViewEvent.usr?.additionalProperties.orEmpty()
                    )
                )
                .hasErrorType("ANR")
                .hasErrorCategory(ErrorEvent.Category.ANR)
                .hasTimeSinceAppStart(null)
                .hasDeviceInfo(
                    fakeDatadogContext.deviceInfo.deviceName,
                    fakeDatadogContext.deviceInfo.deviceModel,
                    fakeDatadogContext.deviceInfo.deviceBrand,
                    fakeDatadogContext.deviceInfo.deviceType.toErrorSchemaType(),
                    fakeDatadogContext.deviceInfo.architecture
                )
                .hasOsInfo(
                    fakeDatadogContext.deviceInfo.osName,
                    fakeDatadogContext.deviceInfo.osVersion,
                    fakeDatadogContext.deviceInfo.osMajorVersion
                )
                .hasThreads(fakeThreadsDump)

            ViewEventAssert.assertThat(secondValue as ViewEvent)
                .hasVersion(fakeViewEvent.dd.documentVersion + 1)
                .hasCrashCount((fakeViewEvent.view.crash?.count ?: 0) + 1)
                .isActive(false)
        }
    }

    @Test
    fun `M send RUM view+error W handleAnrCrash() { view without user }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            ),
            usr = null
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)

        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val fakeThreadsDump = forge.anrCrashThreadDump()
        whenever(mockAndroidTraceParser.parse(any())) doReturn fakeThreadsDump
        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verify(mockRumFeatureScope).withWriteContext(eq(setOf(Feature.RUM_FEATURE_NAME)), any())
        argumentCaptor<Any> {
            inOrder(mockSdkCore, mockRumWriter) {
                verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
                verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
            }

            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasApplicationId(fakeViewEvent.application.id)
                .hasSessionId(fakeViewEvent.session.id)
                .hasView(
                    fakeViewEvent.view.id,
                    fakeViewEvent.view.name,
                    fakeViewEvent.view.url
                )
                .hasBuildId(fakeDatadogContext.appBuildId)
                .hasMessage(ANRDetectorRunnable.ANR_MESSAGE)
                .hasStackTrace(fakeThreadsDump.first { it.name == "main" }.stack)
                .isCrash(true)
                .hasErrorSource(RumErrorSource.SOURCE)
                .hasErrorSourceType(ErrorEvent.SourceType.ANDROID)
                .hasTimestamp(fakeTimestamp + fakeServerOffset)
                .hasNoUserInfo()
                .hasErrorType("ANR")
                .hasErrorCategory(ErrorEvent.Category.ANR)
                .hasTimeSinceAppStart(null)
                .hasDeviceInfo(
                    fakeDatadogContext.deviceInfo.deviceName,
                    fakeDatadogContext.deviceInfo.deviceModel,
                    fakeDatadogContext.deviceInfo.deviceBrand,
                    fakeDatadogContext.deviceInfo.deviceType.toErrorSchemaType(),
                    fakeDatadogContext.deviceInfo.architecture
                )
                .hasOsInfo(
                    fakeDatadogContext.deviceInfo.osName,
                    fakeDatadogContext.deviceInfo.osVersion,
                    fakeDatadogContext.deviceInfo.osMajorVersion
                )
                .hasThreads(fakeThreadsDump)

            ViewEventAssert.assertThat(secondValue as ViewEvent)
                .hasVersion(fakeViewEvent.dd.documentVersion + 1)
                .hasCrashCount((fakeViewEvent.view.crash?.count ?: 0) + 1)
                .isActive(false)
        }
    }

    @Test
    fun `M send RUM view+error W handleAnrCrash() { view of a session kept on error is old }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given - a withheld session uploaded nothing: this view is the only one the intake will get
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD + 1,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD * 2
            ),
            session = viewEvent.session.copy(sampledForError = true)
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then - the ANR and the view, unlike a collected session's view this old
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat((firstValue as ErrorEvent).session.id).isEqualTo(fakeViewEvent.session.id)
            assertThat((secondValue as ViewEvent).session.sampledForError).isTrue
        }
    }

    @Test
    fun `M send only RUM error W handleAnrCrash() { view is too old }`(
        @Forgery viewEvent: ViewEvent,
        @Forgery fakeUserInfo: UserInfo,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD + 1,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD * 2
            ),
            usr = ViewEvent.Usr(
                id = fakeUserInfo.id,
                name = fakeUserInfo.name,
                email = fakeUserInfo.email,
                anonymousId = fakeUserInfo.anonymousId,
                additionalProperties = fakeUserInfo.additionalProperties.toMutableMap()
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)

        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val fakeThreadsDump = forge.anrCrashThreadDump()
        whenever(mockAndroidTraceParser.parse(any())) doReturn fakeThreadsDump
        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verify(mockRumFeatureScope).withWriteContext(eq(setOf(Feature.RUM_FEATURE_NAME)), any())
        argumentCaptor<Any> {
            inOrder(mockSdkCore, mockRumWriter) {
                verify(mockRumWriter).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
                verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
            }

            ErrorEventAssert.assertThat(firstValue as ErrorEvent)
                .hasErrorId()
                .hasApplicationId(fakeViewEvent.application.id)
                .hasSessionId(fakeViewEvent.session.id)
                .hasView(
                    fakeViewEvent.view.id,
                    fakeViewEvent.view.name,
                    fakeViewEvent.view.url
                )
                .hasBuildId(fakeDatadogContext.appBuildId)
                .hasMessage(ANRDetectorRunnable.ANR_MESSAGE)
                .hasStackTrace(fakeThreadsDump.first { it.name == "main" }.stack)
                .isCrash(true)
                .hasErrorSource(RumErrorSource.SOURCE)
                .hasErrorSourceType(ErrorEvent.SourceType.ANDROID)
                .hasTimestamp(fakeTimestamp + fakeServerOffset)
                .hasUserInfo(
                    UserInfo(
                        fakeViewEvent.usr?.anonymousId,
                        fakeViewEvent.usr?.id,
                        fakeViewEvent.usr?.name,
                        fakeViewEvent.usr?.email,
                        fakeViewEvent.usr?.additionalProperties.orEmpty()
                    )
                )
                .hasErrorType("ANR")
                .hasErrorCategory(ErrorEvent.Category.ANR)
                .hasTimeSinceAppStart(null)
                .hasDeviceInfo(
                    fakeDatadogContext.deviceInfo.deviceName,
                    fakeDatadogContext.deviceInfo.deviceModel,
                    fakeDatadogContext.deviceInfo.deviceBrand,
                    fakeDatadogContext.deviceInfo.deviceType.toErrorSchemaType(),
                    fakeDatadogContext.deviceInfo.architecture
                )
                .hasOsInfo(
                    fakeDatadogContext.deviceInfo.osName,
                    fakeDatadogContext.deviceInfo.osVersion,
                    fakeDatadogContext.deviceInfo.osMajorVersion
                )
                .hasThreads(fakeThreadsDump)
        }
    }

    @Test
    fun `M log warning and not send anything W handleAnrCrash() { RUM feature not registered }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)

        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }

        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn null

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter)
        mockInternalLogger.verifyLog(
            InternalLogger.Level.WARN,
            InternalLogger.Target.USER,
            DatadogLateCrashReporter.INFO_RUM_FEATURE_NOT_REGISTERED
        )
    }

    @Test
    fun `M not send anything W handleAnrCrash() { view deserialization fails, new session not kept }`(
        @LongForgery(min = 1) fakeTimestamp: Long,
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEventJson = viewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn null
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()

        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then - the draw is the decision: not drawn again at a later launch
        assertThat(drawCount).isEqualTo(1)
        verifyNoInteractions(mockRumWriter)
        verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
    }

    @Test
    fun `M neither draw nor mark W handleAnrCrash() { no last view, empty threads dump }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        whenever(mockAndroidTraceParser.parse(any())) doReturn emptyList()

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, null, null, true, mockRumWriter)

        // Then - left to the next launch, which finds no draw made for it
        assertThat(drawCount).isZero()
        verifyNoInteractions(mockRumWriter)
        verify(mockSdkCore, never()).writeLastFatalAnrSent(any())
    }

    @Test
    fun `M not mark again W handleAnrCrash() { ANR already decided, session drawn as not tracked }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long
    ) {
        // Given
        whenever(mockSdkCore.lastFatalAnrSent) doReturn fakeTimestamp
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        // When
        testedHandler.handleAnrCrash(
            mockAnrExitInfo,
            untrackedMarker(date = fakeTimestamp - 1_000),
            fakeTimestamp - 5_000,
            true,
            mockRumWriter
        )

        // Then
        verify(mockSdkCore, never()).writeLastFatalAnrSent(any())
        verifyNoInteractions(mockRumWriter, mockAndroidTraceParser)
    }

    @Test
    fun `M not send anything W handleAnrCrash() { Crash timestamp is before last RUM view }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            )
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeViewEvent.deviceDate() - 1
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter, mockInternalLogger)
    }

    @Test
    fun `M not send anything W handleAnrCrash() { last view event belongs to the current session }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            ),
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to mapOf(RumContext.SESSION_ID to viewEvent.session.id)
            )
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)

        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter)
    }

    @Test
    fun `M not send anything W handleAnrCrash() { ANR was already sent }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)

        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }
        whenever(mockSdkCore.lastFatalAnrSent) doReturn fakeTimestamp

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter)
    }

    @Test
    fun `M not send anything W handleAnrCrash() { empty threads dump }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = fakeCurrentTimeMs - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            )
        )
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )
        val fakeTimestamp = fakeViewEvent.deviceDate() + forge.aLong(min = 1L, max = 1000000L)

        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn mock()
            whenever(timestamp) doReturn fakeTimestamp
        }
        whenever(mockAndroidTraceParser.parse(any())) doReturn emptyList()

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then - an unreadable dump is left for the next launch to read
        verifyNoInteractions(mockRumWriter)
        verify(mockSdkCore, never()).writeLastFatalAnrSent(any())
    }

    @Test
    fun `M not send anything W handleAnrCrash() { cannot open trace information, IOException }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )

        val fakeViewEvent = viewEvent.copy(
            date = System.currentTimeMillis() - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            )
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val fakeException = IOException()
        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doThrow fakeException
            // Right after the last view: the ANR belongs to it.
            whenever(timestamp) doReturn fakeViewEvent.deviceDate() + 1
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter)

        argumentCaptor<() -> String> {
            verify(mockInternalLogger).log(
                level = eq(InternalLogger.Level.ERROR),
                target = eq(InternalLogger.Target.USER),
                messageBuilder = capture(),
                throwable = eq(fakeException),
                onlyOnce = eq(false),
                additionalProperties = isNull()
            )
            assertThat(firstValue()).isEqualTo(DatadogLateCrashReporter.OPEN_ANR_TRACE_ERROR)
        }
    }

    @Test
    fun `M not send anything W handleAnrCrash() { cannot open trace information, null }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given
        val fakeServerOffset =
            forge.aLong(min = -60_000L, max = 60_000L)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(
                serverTimeOffsetMs = fakeServerOffset
            )
        )

        val fakeViewEvent = viewEvent.copy(
            date = System.currentTimeMillis() - forge.aLong(
                min = 0L,
                max = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD - 1000
            )
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject

        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent

        val mockAnrExitInfo = mock<ApplicationExitInfo>().apply {
            whenever(traceInputStream) doReturn null
            // Right after the last view: the ANR belongs to it.
            whenever(timestamp) doReturn fakeViewEvent.deviceDate() + 1
        }

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, fakeViewEventJson, null, true, mockRumWriter)

        // Then
        verifyNoInteractions(mockRumWriter)

        argumentCaptor<() -> String> {
            verify(mockInternalLogger).log(
                level = eq(InternalLogger.Level.WARN),
                target = eq(InternalLogger.Target.USER),
                messageBuilder = capture(),
                throwable = eq(null),
                onlyOnce = eq(false),
                additionalProperties = isNull()
            )
            assertThat(firstValue()).isEqualTo(DatadogLateCrashReporter.MISSING_ANR_TRACE)
        }
    }

    // endregion

    // region crash with no usable last view

    @Test
    fun `M keep a background view W native crash starts a session kept on error`() {
        fakeNewSession = DatadogLateCrashReporter.CrashSession(DRAWN_SESSION_ID, "app", 0f, sampledForError = true)
        val event = ndkCrash(fakeCurrentTimeMs, null) + ("inForeground" to false)

        testedHandler.handleNdkCrashEvent(event, mockRumWriter)

        assertSupplementalBackgroundView()
    }

    @Test
    fun `M keep a background view W fatal ANR starts a session kept on error`(forge: Forge) {
        fakeNewSession = DatadogLateCrashReporter.CrashSession(DRAWN_SESSION_ID, "app", 0f, sampledForError = true)
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val exit = anrExitInfo(fakeCurrentTimeMs, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED)

        testedHandler.handleAnrCrash(exit, null, null, true, mockRumWriter)

        assertSupplementalBackgroundView()
    }

    private fun assertSupplementalBackgroundView() {
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = allValues.filterIsInstance<ErrorEvent>().single()
            val view = allValues.filterIsInstance<ViewEvent>().single()
            assertThat(error.view.inForeground).isFalse()
            assertThat(error.session.sampled).isFalse()
            assertThat(view.session.sampledForError).isTrue()
            assertThat(view.view.name).isEqualTo("Background")
            assertThat(view.view.url).isEqualTo("Background")
            assertThat(error.view.name).isEqualTo(view.view.name)
            assertThat(error.view.url).isEqualTo(view.view.url)
        }
    }

    @Test
    fun `M report persisted background flag and sampling W native crash without a view`() {
        fakeNewSession = DatadogLateCrashReporter.CrashSession(DRAWN_SESSION_ID, "app", 100f, sampledForError = false)
        val event = ndkCrash(fakeCurrentTimeMs, lastViewEvent = null) + ("inForeground" to false)

        testedHandler.handleNdkCrashEvent(event, mockRumWriter)

        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = firstValue as ErrorEvent
            val json = error.toJson().asJsonObject
            assertThat(json.getAsJsonObject("view").get("in_foreground").asBoolean).isFalse()
            assertThat(json.getAsJsonObject("session").get("sampled").asBoolean).isTrue()
            assertThat((secondValue as ViewEvent).view.name).isEqualTo("Background")
        }
    }

    @Test
    fun `M report in a sampled session of its own W handleNdkCrashEvent() { no last view }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String,
        @FloatForgery(min = 0f, max = 100f) fakeSampleRate: Float
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            fakeSampleRate,
            sampledForError = false
        )
        val offset = fakeDatadogContext.time.serverTimeOffsetMs

        // When
        testedHandler.handleNdkCrashEvent(ndkCrash(fakeTimestamp, lastViewEvent = null), mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = firstValue as ErrorEvent
            val view = secondValue as ViewEvent
            assertThat(error.session.sampled).isTrue()
            assertThat(error.view.inForeground).isNull()
            assertThat(view.view.name).isEqualTo("ApplicationLaunch")
            assertThat(view.view.url).isEqualTo("com/datadog/application-launch/view")
            assertThat(view.view.crash?.count).isEqualTo(1)
            assertThat(view.view.isActive).isFalse
            assertThat(view.date).isEqualTo(fakeTimestamp + offset)
            assertThat(view.application.id).isEqualTo(fakeApplicationId)
            assertThat(view.session.sampledForError).isNull()
            assertThat(view.dd.configuration?.sessionSampleRate).isEqualTo(fakeSampleRate)
            assertThat(error.toJson().asJsonObject.has("build_version")).isFalse()
            assertThat(view.buildVersion).isNull()
            assertThat(error.session.id).isEqualTo(view.session.id)
            assertThat(error.view.id).isEqualTo(view.view.id)
            assertThat(error.date).isEqualTo(fakeTimestamp + offset)
            assertThat(error.error.isCrash).isTrue
            assertThat(error.dd.configuration?.sessionSampleRate).isEqualTo(fakeSampleRate)
        }
    }

    @Test
    fun `M date the view of its own session like the error W handleNdkCrashEvent() { no last view, crash beacon }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given - the crashed process's clock offset, kept with the beacon, is not this launch's
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val fakeCrashDate = fakeTimestamp + fakeDatadogContext.time.serverTimeOffsetMs + 90_000L
        val fakeEvent = ndkCrash(fakeTimestamp, lastViewEvent = null) + mapOf(
            "crashId" to "6a1f0c2e-3b4d-4e5f-8a9b-0c1d2e3f4a5b",
            "beaconStatus" to "sent",
            "crashDate" to fakeCrashDate
        )

        // When
        testedHandler.handleNdkCrashEvent(fakeEvent, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = allValues.filterIsInstance<ErrorEvent>().single()
            val view = allValues.filterIsInstance<ViewEvent>().single()
            assertThat(error.date).isEqualTo(fakeCrashDate)
            assertThat(view.date).isEqualTo(fakeCrashDate)
        }
    }

    @Test
    fun `M report in a session kept on error W handleNdkCrashEvent() { no last view, missed by the rate }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            0f,
            sampledForError = true
        )

        // When
        testedHandler.handleNdkCrashEvent(ndkCrash(fakeTimestamp, lastViewEvent = null), mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val view = allValues.filterIsInstance<ViewEvent>().single()
            val error = allValues.filterIsInstance<ErrorEvent>().single()
            assertThat(view.session.sampledForError).isTrue
            assertThat(view.dd.configuration?.sessionSampleRate).isEqualTo(0f)
            assertThat(error.session.id).isEqualTo(view.session.id)
            assertThat(error.dd.configuration?.sessionSampleRate).isEqualTo(0f)
        }
    }

    @Test
    fun `M not report W handleNdkCrashEvent() { no last view, the draw keeps no session }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long
    ) {
        // When
        testedHandler.handleNdkCrashEvent(ndkCrash(fakeTimestamp, lastViewEvent = null), mockRumWriter)

        // Then
        assertThat(drawCount).isEqualTo(1)
        verifyNoInteractions(mockRumWriter)
    }

    @Test
    fun `M not report W handleNdkCrashEvent() { crashed run's session drawn as not tracked }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val marker = untrackedMarker(date = fakeTimestamp - 1_000)

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, lastViewEvent = marker, timeSinceAppStartMs = 5_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isZero()
        verifyNoInteractions(mockRumWriter)
    }

    @Test
    fun `M report in a session of its own W handleNdkCrashEvent() { untracked marker of an earlier run }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given - marked before the crashed run started
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val marker = untrackedMarker(date = fakeTimestamp - 6_000)

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, lastViewEvent = marker, timeSinceAppStartMs = 5_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isEqualTo(1)
        verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), any(), eq(EventType.CRASH))
    }

    @Test
    fun `M report in the crashed run's session W handleNdkCrashEvent() { tracked marker, no view yet }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String,
        @FloatForgery(min = 1f, max = 100f) fakeSampleRate: Float
    ) {
        // Given - the session was drawn as kept, and crashed before its first view
        fakeDatadogContext = fakeDatadogContext.copy(version = "2.0", versionCode = 101)
        val drawn = DatadogLateCrashReporter.CrashSession(
            "tracked-session",
            fakeApplicationId,
            fakeSampleRate,
            sampledForError = false,
            version = "1.0",
            buildVersion = "100"
        )
        val marker = trackedMarker(drawn, date = fakeTimestamp - 1_000)

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, lastViewEvent = marker, timeSinceAppStartMs = 5_000L),
            mockRumWriter
        )

        // Then - reported as it was drawn, not drawn a second time
        assertThat(drawCount).isZero()
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = allValues.filterIsInstance<ErrorEvent>().single()
            val view = allValues.filterIsInstance<ViewEvent>().single()
            assertThat(view.session.id).isEqualTo("tracked-session")
            assertThat(view.version).isEqualTo("1.0")
            assertThat(view.buildVersion).isEqualTo("100")
            assertThat(view.ddtags).contains(",version:1.0,")
            assertThat(error.ddtags).contains(",version:1.0,")
            ErrorEventAssert.assertThat(error).hasVersion("1.0").hasBuildVersion(100)
            assertThat(view.application.id).isEqualTo(fakeApplicationId)
            assertThat(view.session.sampledForError).isNull()
            assertThat(view.dd.configuration?.sessionSampleRate).isEqualTo(fakeSampleRate)
            assertThat(view.view.name).isEqualTo("ApplicationLaunch")
            assertThat(error.session.id).isEqualTo("tracked-session")
            assertThat(error.view.id).isEqualTo(view.view.id)
            assertThat(error.dd.configuration?.sessionSampleRate).isEqualTo(fakeSampleRate)
        }
    }

    @Test
    fun `M report in the crashed run's session W handleNdkCrashEvent() { marker of a session kept on error }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given - the writer RUM hands the reporter: the view of a session kept on error goes
        // first, as the intake builds the session out of it
        val mockRumDataWriter = mock<RumDataWriter>()
        val serializedError = RawBatchEvent(data = "crash".toByteArray())
        whenever(mockRumDataWriter.serializeLateCrash(any<ErrorEvent>(), any())) doReturn serializedError
        val serializedView = RawBatchEvent(data = "view".toByteArray())
        whenever(mockRumDataWriter.serializeLateCrash(any<ViewEvent>(), any())) doReturn serializedView
        whenever(mockRumDataWriter.writeSerialized(any(), any(), any())) doReturn true
        whenever(mockRumDataWriter.write(any(), any(), any())) doReturn true
        val drawn = DatadogLateCrashReporter.CrashSession("withheld-session", fakeApplicationId, 0f, true)
        val marker = trackedMarker(drawn, date = fakeTimestamp - 1_000)

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, lastViewEvent = marker, timeSinceAppStartMs = 5_000L),
            mockRumDataWriter
        )

        // Then
        assertThat(drawCount).isZero()
        val errorCaptor = argumentCaptor<ErrorEvent>()
        val viewCaptor = argumentCaptor<ViewEvent>()
        inOrder(mockRumDataWriter) {
            verify(mockRumDataWriter).serializeLateCrash(errorCaptor.capture(), eq(true))
            verify(mockRumDataWriter).serializeLateCrash(viewCaptor.capture(), eq(false))
            verify(mockRumDataWriter).writeSerialized(mockEventBatchWriter, serializedView, EventType.CRASH)
            verify(mockRumDataWriter).writeSerialized(mockEventBatchWriter, serializedError, EventType.CRASH)
        }
        val view = viewCaptor.firstValue
        // A legacy marker identifies the session, but has no record of the crashed build.
        assertThat(errorCaptor.firstValue.buildVersion).isNull()
        assertThat(view.buildVersion).isNull()
        assertThat(view.session.id).isEqualTo("withheld-session")
        assertThat(view.session.sampledForError).isTrue
        assertThat(view.dd.configuration?.sessionSampleRate).isEqualTo(0f)
        assertThat(view.view.crash?.count).isEqualTo(1)
        assertThat(errorCaptor.firstValue.session.id).isEqualTo("withheld-session")
        assertThat(errorCaptor.firstValue.dd.configuration?.sessionSampleRate).isEqualTo(0f)
    }

    @Test
    fun `M report in a session of its own W handleNdkCrashEvent() { tracked marker dated after the crash }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given - drawn after the crash: a session of a later run
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            false
        )
        val drawn = DatadogLateCrashReporter.CrashSession("later-session", fakeApplicationId, 100f, false)
        val marker = trackedMarker(drawn, date = fakeTimestamp + 1_000)

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, lastViewEvent = marker, timeSinceAppStartMs = 5_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isEqualTo(1)
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat(allValues.filterIsInstance<ViewEvent>().single().session.id).isNotEqualTo(DRAWN_SESSION_ID)
        }
    }

    @Test
    fun `M report in a session of its own W handleNdkCrashEvent() { malformed tracked marker }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given - no sample rate: nothing to report the session as it was drawn with
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            false
        )
        val drawn = DatadogLateCrashReporter.CrashSession("broken-session", fakeApplicationId, 100f, false)
        val marker = trackedMarker(drawn, date = fakeTimestamp - 1_000).apply {
            getAsJsonObject("fc_tracked_session").remove("sample_rate")
        }

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, lastViewEvent = marker, timeSinceAppStartMs = 5_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isEqualTo(1)
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat(allValues.filterIsInstance<ViewEvent>().single().session.id).isNotEqualTo(DRAWN_SESSION_ID)
        }
    }

    @Test
    fun `M report in a session of its own W handleNdkCrashEvent() { tracked marker of an earlier run }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given - marked before the crashed run started
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            false
        )
        val drawn = DatadogLateCrashReporter.CrashSession("earlier-session", fakeApplicationId, 100f, false)
        val marker = trackedMarker(drawn, date = fakeTimestamp - 6_000)

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, lastViewEvent = marker, timeSinceAppStartMs = 5_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isEqualTo(1)
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat(allValues.filterIsInstance<ViewEvent>().single().session.id).isNotEqualTo(DRAWN_SESSION_ID)
        }
    }

    @Test
    fun `M report in a session of its own W handleNdkCrashEvent() { tracked marker older than 4h before the crash }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given - drawn within the crashed run, but long enough ago for its session to have ended
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            false
        )
        val drawn = DatadogLateCrashReporter.CrashSession("ended-session", fakeApplicationId, 100f, false)
        val age = DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD + 60_000L
        val crashTimestamp = fakeTimestamp + age
        val marker = trackedMarker(drawn, date = fakeTimestamp)

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(crashTimestamp, lastViewEvent = marker, timeSinceAppStartMs = age + 1_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isEqualTo(1)
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat(allValues.filterIsInstance<ViewEvent>().single().session.id).isNotEqualTo(DRAWN_SESSION_ID)
        }
    }

    @Test
    fun `M report in a session of its own W handleNdkCrashEvent() { last view older than 4h before the crash }`(
        @Forgery viewEvent: ViewEvent,
        @StringForgery fakeApplicationId: String
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val fakeViewEvent = viewEvent.copy(
            date = 1_000_000_000L,
            view = viewEvent.view.copy(timeSpent = 0L)
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        val fakeTimestamp =
            fakeViewEvent.deviceDate() + DatadogLateCrashReporter.VIEW_EVENT_AVAILABILITY_TIME_THRESHOLD + 120_000L

        // When
        testedHandler.handleNdkCrashEvent(ndkCrash(fakeTimestamp, fakeViewEventJson), mockRumWriter)

        // Then
        assertNewSessionNotOf(fakeViewEvent)
    }

    @Test
    fun `M report in a session of its own W handleNdkCrashEvent() { last view written before the run started }`(
        @Forgery viewEvent: ViewEvent,
        @StringForgery fakeApplicationId: String
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val fakeViewEvent = viewEvent.copy(
            date = 1_000_000_000L,
            view = viewEvent.view.copy(timeSpent = TimeUnit.SECONDS.toNanos(1))
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        // The run started 2s after the view's last update and crashed a minute later.
        val fakeTimestamp = fakeViewEvent.deviceDate() + 3_000L + 60_000L

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, fakeViewEventJson, timeSinceAppStartMs = 60_000L),
            mockRumWriter
        )

        // Then
        assertNewSessionNotOf(fakeViewEvent)
    }

    @Test
    fun `M keep the last view W handleNdkCrashEvent() { last view of the crashed run }`(
        @Forgery viewEvent: ViewEvent
    ) {
        // Given
        val fakeViewEvent = viewEvent.copy(
            date = 1_000_000_000L,
            view = viewEvent.view.copy(timeSpent = TimeUnit.SECONDS.toNanos(1))
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        val fakeTimestamp = fakeViewEvent.deviceDate() + 3_000L

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, fakeViewEventJson, timeSinceAppStartMs = 60_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isZero()
        argumentCaptor<Any> {
            verify(mockRumWriter, atLeastOnce()).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat((firstValue as ErrorEvent).session.id).isEqualTo(fakeViewEvent.session.id)
        }
    }

    @Test
    fun `M report in a session of its own W handleAnrCrash() { no last view, foreground }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String,
        forge: Forge
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, null, null, true, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            inOrder(mockSdkCore, mockRumWriter) {
                verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
                verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
            }
            val error = firstValue as ErrorEvent
            val view = secondValue as ViewEvent
            assertThat(error.buildVersion).isNull()
            assertThat(view.buildVersion).isNull()
            assertThat(error.view.inForeground).isTrue()
            assertThat(error.session.sampled).isTrue()
            assertThat(error.error.category).isEqualTo(ErrorEvent.Category.ANR)
            assertThat(error.session.id).isEqualTo(view.session.id)
            assertThat(view.view.name).isEqualTo("ApplicationLaunch")
            assertThat(view.date).isEqualTo(fakeTimestamp + fakeDatadogContext.time.serverTimeOffsetMs)
        }
    }

    @Test
    fun `M report in a Background view W handleAnrCrash() { no last view, background }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String,
        forge: Forge
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED)

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, null, null, true, mockRumWriter)

        // Then
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val view = secondValue as ViewEvent
            assertThat((firstValue as ErrorEvent).view.inForeground).isFalse()
            assertThat(view.view.name).isEqualTo("Background")
            assertThat(view.view.url).isEqualTo("com/datadog/background/view")
        }
    }

    @Test
    fun `M not report W handleAnrCrash() { no last view, ANR did not end the last run }`(
        @LongForgery(min = 1, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        // When
        testedHandler.handleAnrCrash(mockAnrExitInfo, null, null, false, mockRumWriter)

        // Then
        assertThat(drawCount).isZero()
        verifyNoInteractions(mockRumWriter, mockAndroidTraceParser)
        verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
    }

    @Test
    fun `M not report W handleAnrCrash() { crashed run's session drawn as not tracked }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String
    ) {
        // Given
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        // When
        testedHandler.handleAnrCrash(
            mockAnrExitInfo,
            untrackedMarker(date = fakeTimestamp - 1_000),
            fakeTimestamp - 5_000,
            true,
            mockRumWriter
        )

        // Then - marked like a report: a later launch, whose slot this one may have replaced,
        // does not decide again
        assertThat(drawCount).isZero()
        verifyNoInteractions(mockRumWriter, mockAndroidTraceParser)
        verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
    }

    @Test
    fun `M report in the crashed run's session W handleAnrCrash() { tracked marker, no view yet }`(
        @LongForgery(min = 10_000, max = 1_000_000_000_000L) fakeTimestamp: Long,
        @StringForgery fakeApplicationId: String,
        forge: Forge
    ) {
        // Given - not the last exit: dated within the crashed run, the marker says which session it was
        fakeDatadogContext = fakeDatadogContext.copy(version = "2.0", versionCode = 101)
        val drawn = DatadogLateCrashReporter.CrashSession(
            "tracked-session",
            fakeApplicationId,
            50f,
            sampledForError = false,
            version = "1.0",
            buildVersion = "100"
        )
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        // When
        testedHandler.handleAnrCrash(
            mockAnrExitInfo,
            trackedMarker(drawn, date = fakeTimestamp - 1_000),
            fakeTimestamp - 5_000,
            false,
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isZero()
        verify(mockSdkCore).writeLastFatalAnrSent(fakeTimestamp)
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = allValues.filterIsInstance<ErrorEvent>().single()
            val view = allValues.filterIsInstance<ViewEvent>().single()
            assertThat(view.session.id).isEqualTo("tracked-session")
            assertThat(view.version).isEqualTo("1.0")
            assertThat(view.buildVersion).isEqualTo("100")
            assertThat(view.ddtags).contains(",version:1.0,")
            assertThat(error.ddtags).contains(",version:1.0,")
            ErrorEventAssert.assertThat(error).hasVersion("1.0").hasBuildVersion(100)
            assertThat(view.dd.configuration?.sessionSampleRate).isEqualTo(50f)
            assertThat(error.session.id).isEqualTo("tracked-session")
        }
    }

    @Test
    fun `M report in a session of its own W handleAnrCrash() { last view of a run before the previous exit }`(
        @Forgery viewEvent: ViewEvent,
        @StringForgery fakeApplicationId: String,
        forge: Forge
    ) {
        // Given - the last view was never consumed: a run in between ended without writing one
        fakeNewSession = DatadogLateCrashReporter.CrashSession(
            DRAWN_SESSION_ID,
            fakeApplicationId,
            100f,
            sampledForError = false
        )
        val fakeViewEvent = viewEvent.copy(
            date = 1_000_000_000L,
            view = viewEvent.view.copy(timeSpent = TimeUnit.SECONDS.toNanos(1))
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val fakeTimestamp = fakeViewEvent.deviceDate() + 60_000L
        val mockAnrExitInfo = anrExitInfo(fakeTimestamp, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        // When
        testedHandler.handleAnrCrash(
            mockAnrExitInfo,
            fakeViewEventJson,
            fakeViewEvent.deviceDate() + 10_000L,
            true,
            mockRumWriter
        )

        // Then
        assertNewSessionNotOf(fakeViewEvent)
    }

    @Test
    fun `M keep the view W the next launch synchronizes its clock`(@Forgery viewEvent: ViewEvent) {
        val start = 1_000_000_000L
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = 30_000L)
        )
        val view = viewEvent.copy(date = start + 500L, view = viewEvent.view.copy(timeSpent = 0L))
        val snapshot = view.toJson().asJsonObject.apply { addProperty(RumDataWriter.VIEW_OFFSET_KEY, 0L) }
        whenever(mockRumEventDeserializer.deserialize(snapshot)) doReturn view

        testedHandler.handleNdkCrashEvent(
            ndkCrash(start + 2_000L, snapshot, timeSinceAppStartMs = 2_000L),
            mockRumWriter
        )

        assertThat(drawCount).isZero()
        argumentCaptor<Any> {
            verify(mockRumWriter, atLeastOnce()).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = firstValue as ErrorEvent
            assertThat(error.session.id).isEqualTo(view.session.id)
            assertThat(error.view.id).isEqualTo(view.view.id)
        }
    }

    @Test
    fun `M reject a stale view W its original offset puts it before the crashed run`(@Forgery viewEvent: ViewEvent) {
        val start = 1_000_000_000L
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = 0L)
        )
        fakeNewSession = DatadogLateCrashReporter.CrashSession(DRAWN_SESSION_ID, "app", 100f, sampledForError = false)
        val view = viewEvent.copy(date = start + 500L, view = viewEvent.view.copy(timeSpent = 0L))
        val snapshot = view.toJson().asJsonObject.apply { addProperty(RumDataWriter.VIEW_OFFSET_KEY, 30_000L) }
        whenever(mockRumEventDeserializer.deserialize(snapshot)) doReturn view

        testedHandler.handleNdkCrashEvent(
            ndkCrash(start + 2_000L, snapshot, timeSinceAppStartMs = 2_000L),
            mockRumWriter
        )

        assertNewSessionNotOf(view)
    }

    @Test
    fun `M keep the last view W handleNdkCrashEvent() { device clock far from the server's }`(
        @Forgery viewEvent: ViewEvent
    ) {
        // Given - the device clock is two hours ahead: the view's server date is two hours behind
        // it, before the run started on the device clock
        val offset = -TimeUnit.HOURS.toMillis(2)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = offset)
        )
        val runStartedAt = 1_000_000_000L
        val fakeViewEvent = viewEvent.copy(
            date = runStartedAt + 500L + offset,
            view = viewEvent.view.copy(timeSpent = 0L)
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        val fakeTimestamp = runStartedAt + 1_000L

        // When
        testedHandler.handleNdkCrashEvent(
            ndkCrash(fakeTimestamp, fakeViewEventJson, timeSinceAppStartMs = 1_000L),
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isZero()
        argumentCaptor<Any> {
            verify(mockRumWriter, atLeastOnce()).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat((firstValue as ErrorEvent).session.id).isEqualTo(fakeViewEvent.session.id)
        }
    }

    @Test
    fun `M keep the view W ANR is read after the clock correction changes`(@Forgery original: ViewEvent, forge: Forge) {
        val start = 1_000_000_000L
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = 0L)
        )
        val view = original.copy(date = start + 30_000L, view = original.view.copy(timeSpent = 0L))
        val snapshot = view.toJson().asJsonObject.apply { addProperty(RumDataWriter.VIEW_OFFSET_KEY, 30_000L) }
        whenever(mockRumEventDeserializer.deserialize(snapshot)) doReturn view
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val exit = anrExitInfo(start + 2_000L, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)

        testedHandler.handleAnrCrash(exit, snapshot, start - 500L, true, mockRumWriter)

        assertThat(drawCount).isZero()
        argumentCaptor<Any> {
            verify(mockRumWriter, atLeastOnce()).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat((firstValue as ErrorEvent).view.id).isEqualTo(view.view.id)
        }
    }

    @Test
    fun `M keep the last view W handleAnrCrash() { server clock ahead of the device }`(
        @Forgery viewEvent: ViewEvent,
        forge: Forge
    ) {
        // Given - the view's server date is two hours ahead of the device clock the ANR is dated on
        val offset = TimeUnit.HOURS.toMillis(2)
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = offset)
        )
        val viewStartedAt = 1_000_000_000L
        val fakeViewEvent = viewEvent.copy(
            date = viewStartedAt + offset,
            view = viewEvent.view.copy(timeSpent = 0L)
        )
        val fakeViewEventJson = fakeViewEvent.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(fakeViewEventJson)) doReturn fakeViewEvent
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        val mockAnrExitInfo = anrExitInfo(
            viewStartedAt + 60_000L,
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        )

        // When
        testedHandler.handleAnrCrash(
            mockAnrExitInfo,
            fakeViewEventJson,
            viewStartedAt - 1_000L,
            true,
            mockRumWriter
        )

        // Then
        assertThat(drawCount).isZero()
        argumentCaptor<Any> {
            verify(mockRumWriter, atLeastOnce()).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            assertThat((firstValue as ErrorEvent).session.id).isEqualTo(fakeViewEvent.session.id)
        }
    }

    @Test
    fun `M give a standalone crash stable identities and complete launch counts`() {
        fakeNewSession = DatadogLateCrashReporter.CrashSession("random-draw", "app", 0f, true)
        val event = ndkCrash(1_700_000_000_000L, null)
        testedHandler.handleNdkCrashEvent(event, mockRumWriter)
        fakeNewSession = fakeNewSession!!.copy(id = "another-draw")
        testedHandler.handleNdkCrashEvent(event, mockRumWriter)
        val capture = argumentCaptor<Any>()
        verify(mockRumWriter, times(4)).write(any(), capture.capture(), eq(EventType.CRASH))
        val errors = capture.allValues.filterIsInstance<ErrorEvent>()
        val views = capture.allValues.filterIsInstance<ViewEvent>()
        assertThat(errors.map { it.error.id }.distinct()).hasSize(1)
        assertThat(views.map { it.session.id }.distinct()).hasSize(1)
        assertThat(views.map { it.view.id }.distinct()).hasSize(1)
        assertThat(views.first().view.url).isEqualTo("ApplicationLaunch")
        assertThat(views.first().view.timeSpent).isZero()
        assertThat(views.first().view.error.count).isEqualTo(1)
        assertThat(views.first().view.crash?.count).isEqualTo(1)
        assertThat(views.first().session.sampledForError).isTrue()
        assertThat(views.first().session.isActive).isFalse()
    }

    @Test
    fun `M redate old crash and preserve original timestamp without changing live view`() {
        fakeNewSession = DatadogLateCrashReporter.CrashSession("draw", "app", 0f, true)
        val timestamp = 1_700_000_000_000L
        val event = ndkCrash(timestamp, null)
        val now = timestamp + TimeUnit.HOURS.toMillis(24)
        whenever(mockTimeProvider.getDeviceTimestampMillis()) doReturn now
        whenever(mockEventBatchWriter.write(any(), anyOrNull(), any())) doReturn true
        val serializer = object : Serializer<Any> {
            override fun serialize(model: Any): String = when (model) {
                is ViewEvent -> model.toJson().toString()
                is ErrorEvent -> model.toJson().toString()
                else -> error("unexpected event")
            }
        }
        val writer = RumDataWriter(
            serializer,
            object : Serializer<RumEventMeta> {
                override fun serialize(model: RumEventMeta): String = "{}"
            },
            mockSdkCore
        )
        testedHandler.handleNdkCrashEvent(event, writer)
        val captured = argumentCaptor<RawBatchEvent>()
        verify(mockEventBatchWriter, times(2)).write(captured.capture(), anyOrNull(), eq(EventType.CRASH))
        val view = JsonParser.parseString(String(captured.firstValue.data)).asJsonObject
        val error = JsonParser.parseString(String(captured.secondValue.data)).asJsonObject
        assertThat(view.get("type").asString).isEqualTo("view")
        assertThat(error.getAsJsonObject("crash").get("crashed_at_ms").asLong).isEqualTo(timestamp)
        assertThat(error.get("date").asLong).isEqualTo(now + fakeDatadogContext.time.serverTimeOffsetMs)
        verify(mockSdkCore, never()).writeLastViewEvent(any())
    }

    @Test
    fun `M not acknowledge failed ANR writes`(forge: Forge) {
        fakeNewSession = DatadogLateCrashReporter.CrashSession("draw", "app", 0f, true)
        whenever(mockAndroidTraceParser.parse(any())) doReturn forge.anrCrashThreadDump()
        whenever(mockRumWriter.write(any(), any(), any())) doReturn false
        val exit = anrExitInfo(1_700_000_000_000L, ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND)
        testedHandler.handleAnrCrash(exit, null, null, true, mockRumWriter)
        verify(mockSdkCore, never()).writeLastFatalAnrSent(any())
    }

    private fun ndkCrash(
        timestamp: Long,
        lastViewEvent: JsonObject?,
        timeSinceAppStartMs: Long? = null
    ): Map<String, Any?> {
        // These fixtures test ownership, with a freshly recovered crash. Age has dedicated tests.
        whenever(mockTimeProvider.getDeviceTimestampMillis()) doReturn timestamp
        return mapOf(
            "timestamp" to timestamp,
            "timeSinceAppStartMs" to timeSinceAppStartMs,
            "signalName" to "SIGSEGV",
            "stacktrace" to "stack",
            "message" to "NDK crash detected with signal: SIGSEGV",
            "lastViewEvent" to lastViewEvent
        )
    }

    /** The date of a view, on the device clock crashes are dated by: a view's date is server time. */
    private fun ViewEvent.deviceDate(): Long = date - fakeDatadogContext.time.serverTimeOffsetMs

    private fun untrackedMarker(date: Long): JsonObject = JsonParser.parseString(
        String(DatadogLateCrashReporter.untrackedSessionMarker("untracked-session", date), Charsets.UTF_8)
    ).asJsonObject

    private fun trackedMarker(session: DatadogLateCrashReporter.CrashSession, date: Long): JsonObject =
        JsonParser.parseString(
            String(DatadogLateCrashReporter.trackedSessionMarker(session, date), Charsets.UTF_8)
        ).asJsonObject

    private fun anrExitInfo(timestamp: Long, importance: Int): ApplicationExitInfo =
        mock<ApplicationExitInfo>().apply {
            whenever(mockTimeProvider.getDeviceTimestampMillis()) doReturn timestamp
            whenever(traceInputStream) doReturn mock()
            whenever(this.timestamp) doReturn timestamp
            whenever(this.importance) doReturn importance
        }

    private fun assertNewSessionNotOf(lastViewEvent: ViewEvent) {
        assertThat(drawCount).isEqualTo(1)
        argumentCaptor<Any> {
            verify(mockRumWriter, times(2)).write(eq(mockEventBatchWriter), capture(), eq(EventType.CRASH))
            val error = allValues.filterIsInstance<ErrorEvent>().single()
            val view = allValues.filterIsInstance<ViewEvent>().single()
            assertThat(error.buildVersion).isNull()
            assertThat(view.buildVersion).isNull()
            assertThat(error.session.id).isEqualTo(view.session.id).isNotEqualTo(lastViewEvent.session.id)
            assertThat(view.view.name).isEqualTo("ApplicationLaunch")
        }
    }

    // endregion

    private fun Forge.anrCrashThreadDump(): List<ThreadDump> {
        val otherThreads = aList { getForgery<ThreadDump>() }.map { it.copy(crashed = false) }
        val mainThread = getForgery<ThreadDump>().copy(name = "main", crashed = true)
        return shuffle(otherThreads + mainThread)
    }

    companion object {
        private const val DRAWN_SESSION_ID = "drawn-session"
    }

    enum class ValueMissingType {
        MISSING,
        NULL,
        WRONG_TYPE
    }

    @Test
    fun `M old fully sampled crash preserves sample provenance`(@Forgery original: ViewEvent) {
        val timestamp = 1_700_000_000_000L
        val view = original.copy(
            date = timestamp - 1000 + fakeDatadogContext.time.serverTimeOffsetMs,
            session = original.session.copy(sampledForError = false),
            view = original.view.copy(name = "Checkout", url = "/checkout", timeSpent = 0, crash = ViewEvent.Crash(0)),
            dd = original.dd.copy(configuration = ViewEvent.Configuration(sessionSampleRate = 100f))
        )
        val json = view.toJson().asJsonObject
        whenever(mockRumEventDeserializer.deserialize(json)) doReturn view
        val event = ndkCrash(timestamp, json, timeSinceAppStartMs = 5000L)
        whenever(mockTimeProvider.getDeviceTimestampMillis()) doReturn timestamp + TimeUnit.HOURS.toMillis(24)
        testedHandler.handleNdkCrashEvent(event, mockRumWriter)
        val captured = argumentCaptor<Any>()
        verify(mockRumWriter, times(2)).write(any(), captured.capture(), eq(EventType.CRASH))
        val sent = captured.allValues.filterIsInstance<ViewEvent>().single()
        val error = captured.allValues.filterIsInstance<ErrorEvent>().single()
        org.assertj.core.api.SoftAssertions.assertSoftly { softly ->
            softly.assertThat(sent.session.sampledForError).isFalse()
            softly.assertThat(sent.view.name).isEqualTo("Checkout")
            softly.assertThat(sent.dd.configuration?.sessionSampleRate).isEqualTo(100f)
            softly.assertThat(error.dd.configuration?.sessionSampleRate).isEqualTo(100f)
            softly.assertThat(error.view.name).isEqualTo("Checkout")
            softly.assertThat(error.session.id).isEqualTo(sent.session.id)
            softly.assertThat(sent.date).isEqualTo(
                timestamp + TimeUnit.HOURS.toMillis(24) + fakeDatadogContext.time.serverTimeOffsetMs
            )
        }
    }

    @Test
    fun `M malformed NDK delivery should acknowledge terminal rejection`() {
        var ack = 0
        testedHandler.handleNdkCrashEvent(mapOf("timestamp" to 1L, "onConsumed" to { ack++ }), mockRumWriter)
        assertThat(ack).isEqualTo(1)
    }

    @Test
    fun `M preserve NDK delivery W RUM is temporarily unavailable`() {
        var consumed = 0
        val event = ndkCrash(1_700_000_000_000L, null) + mapOf("onConsumed" to { consumed++ })
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn null
        testedHandler.handleNdkCrashEvent(event, mockRumWriter)
        assertThat(consumed).isZero()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumFeatureScope
        fakeNewSession = DatadogLateCrashReporter.CrashSession("draw", "app", 100f, false)
        testedHandler.handleNdkCrashEvent(event, mockRumWriter)
        assertThat(consumed).isEqualTo(1)
    }

    @Test
    fun `M distinguish native crashes by the crashed process ID`() {
        fakeNewSession = DatadogLateCrashReporter.CrashSession("draw", "app", 0f, true)
        val event = ndkCrash(1_700_000_000_000L, null)
        listOf(1001L, 1002L, 1001L).forEach { pid ->
            testedHandler.handleNdkCrashEvent(event + mapOf("processId" to pid), mockRumWriter)
        }
        val captured = argumentCaptor<Any>()
        verify(mockRumWriter, times(6)).write(any(), captured.capture(), eq(EventType.CRASH))
        val ids = captured.allValues.filterIsInstance<ErrorEvent>().map { it.error.id }
        assertThat(ids[0]).isNotEqualTo(ids[1]).isEqualTo(ids[2])
    }
}
