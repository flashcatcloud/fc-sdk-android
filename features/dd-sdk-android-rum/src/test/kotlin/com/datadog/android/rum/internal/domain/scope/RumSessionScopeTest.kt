/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.domain.scope

import android.app.Activity
import com.datadog.android.api.context.DatadogContext
import com.datadog.android.api.context.TimeInfo
import com.datadog.android.api.feature.EventWriteScope
import com.datadog.android.api.feature.Feature
import com.datadog.android.api.feature.FeatureScope
import com.datadog.android.api.storage.DataWriter
import com.datadog.android.api.storage.EventBatchWriter
import com.datadog.android.api.storage.EventType
import com.datadog.android.api.storage.NoOpDataWriter
import com.datadog.android.core.InternalSdkCore
import com.datadog.android.core.internal.net.FirstPartyHostHeaderTypeResolver
import com.datadog.android.internal.profiling.ProfilerStopEvent
import com.datadog.android.internal.tests.stub.StubTimeProvider
import com.datadog.android.privacy.TrackingConsent
import com.datadog.android.rum.BeforeSamplingCallback
import com.datadog.android.rum.BeforeSamplingContext
import com.datadog.android.rum.RumSessionListener
import com.datadog.android.rum.RumSessionType
import com.datadog.android.rum.internal.DatadogLateCrashReporter
import com.datadog.android.rum.internal.domain.InfoProvider
import com.datadog.android.rum.internal.domain.RumContext
import com.datadog.android.rum.internal.domain.Time
import com.datadog.android.rum.internal.domain.WithheldEventWriter
import com.datadog.android.rum.internal.domain.accessibility.AccessibilitySnapshotManager
import com.datadog.android.rum.internal.domain.battery.BatteryInfo
import com.datadog.android.rum.internal.domain.display.DisplayInfo
import com.datadog.android.rum.internal.instrumentation.insights.InsightsCollector
import com.datadog.android.rum.internal.metric.SessionMetricDispatcher
import com.datadog.android.rum.internal.metric.slowframes.SlowFramesListener
import com.datadog.android.rum.internal.remoteconfig.DrawnConfiguration
import com.datadog.android.rum.internal.remoteconfig.RemoteConfigStore
import com.datadog.android.rum.internal.remoteconfig.RemoteConfigValues
import com.datadog.android.rum.internal.startup.RumAppStartupTelemetryReporter
import com.datadog.android.rum.internal.startup.RumSessionScopeStartupManager
import com.datadog.android.rum.internal.startup.RumStartupScenario
import com.datadog.android.rum.internal.startup.RumTTIDInfo
import com.datadog.android.rum.internal.startup.testRumStartupScenarios
import com.datadog.android.rum.internal.vitals.VitalMonitor
import com.datadog.android.rum.metric.interactiontonextview.LastInteractionIdentifier
import com.datadog.android.rum.metric.networksettled.InitialResourceIdentifier
import com.datadog.android.rum.model.ViewEvent
import com.datadog.android.rum.model.VitalAppLaunchEvent
import com.datadog.android.rum.utils.forge.Configurator
import com.datadog.tools.unit.forge.exhaustiveAttributes
import com.google.gson.JsonParser
import fr.xgouchet.elmyr.Forge
import fr.xgouchet.elmyr.annotation.BoolForgery
import fr.xgouchet.elmyr.annotation.FloatForgery
import fr.xgouchet.elmyr.annotation.Forgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.offset
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.Extensions
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isA
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.same
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.mockito.quality.Strictness
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Extensions(
    ExtendWith(MockitoExtension::class),
    ExtendWith(ForgeExtension::class)
)
@MockitoSettings(strictness = Strictness.LENIENT)
@ForgeConfiguration(Configurator::class)
internal class RumSessionScopeTest {

    lateinit var testedScope: RumSessionScope

    @Mock
    lateinit var mockParentScope: RumScope

    @Mock
    lateinit var mockChildScope: RumViewManagerScope

    @Mock
    lateinit var mockWriter: DataWriter<Any>

    @Mock
    lateinit var mockResolver: FirstPartyHostHeaderTypeResolver

    @Mock
    lateinit var mockCpuVitalMonitor: VitalMonitor

    @Mock
    lateinit var mockMemoryVitalMonitor: VitalMonitor

    @Mock
    lateinit var mockFrameRateVitalMonitor: VitalMonitor

    @Mock
    lateinit var mockAccessibilitySnapshotManager: AccessibilitySnapshotManager

    @Mock
    lateinit var mockBatteryInfoProvider: InfoProvider<BatteryInfo>

    @Mock
    lateinit var mockDisplayInfoProvider: InfoProvider<DisplayInfo>

    @Mock
    lateinit var mockRumAppStartupTelemetryReporter: RumAppStartupTelemetryReporter

    @Mock
    private lateinit var mockInsightsCollector: InsightsCollector

    @Mock
    lateinit var mockSessionListener: RumSessionListener

    @Mock
    lateinit var mockSdkCore: InternalSdkCore

    @Mock
    lateinit var mockSessionEndedMetricDispatcher: SessionMetricDispatcher

    @Mock
    lateinit var mockViewChangedListener: RumViewChangedListener

    @Mock
    lateinit var mockSessionReplayFeatureScope: FeatureScope

    @Mock
    lateinit var mockNetworkSettledResourceIdentifier: InitialResourceIdentifier

    @Mock
    lateinit var mockLastInteractionIdentifier: LastInteractionIdentifier

    @Mock
    lateinit var mockSlowFramesListener: SlowFramesListener

    @Mock
    lateinit var mockEventWriteScope: EventWriteScope

    @Forgery
    lateinit var fakeParentContext: RumContext

    @FloatForgery(min = 0f, max = 100f)
    var fakeSampleRate: Float = 0f

    @BoolForgery
    var fakeBackgroundTrackingEnabled: Boolean = false

    @BoolForgery
    var fakeTrackFrustrations: Boolean = true

    @Forgery
    lateinit var fakeTimeInfo: TimeInfo

    @Forgery
    lateinit var fakeDatadogContext: DatadogContext

    private lateinit var fakeInitialViewEvent: RumRawEvent

    private var fakeRumSessionType: RumSessionType? = null

    @Mock
    lateinit var mockEventBatchWriter: EventBatchWriter

    lateinit var fakeParentAttributes: Map<String, Any?>

    @Forgery
    lateinit var fakeBatteryInfo: BatteryInfo

    @Forgery
    lateinit var fakeDisplayInfo: DisplayInfo

    private var fakeVitalSource: VitalAppLaunchEvent.VitalAppLaunchEventSource? = null

    @Mock
    private lateinit var mockRumSessionScopeStartupManager: RumSessionScopeStartupManager

    private lateinit var stubTimeProvider: StubTimeProvider

    private lateinit var forge: Forge

    @BeforeEach
    fun `set up`(forge: Forge) {
        this.forge = forge
        stubTimeProvider = StubTimeProvider(
            elapsedTimeNs = TEST_INACTIVITY_NS + 1,
            elapsedRealtimeMs = TEST_INACTIVITY_MS + 1
        )
        fakeInitialViewEvent = forge.startViewEvent()

        whenever(mockParentScope.getRumContext()).doAnswer { fakeParentContext }
        whenever(mockChildScope.handleEvent(any(), any(), any(), any())) doReturn mockChildScope
        whenever(mockSdkCore.getFeature(Feature.SESSION_REPLAY_FEATURE_NAME)) doReturn
            mockSessionReplayFeatureScope
        whenever(mockSdkCore.time) doReturn (fakeTimeInfo)
        whenever(mockSdkCore.internalLogger) doReturn mock()
        whenever(mockSdkCore.timeProvider) doReturn stubTimeProvider

        fakeRumSessionType = forge.aNullable { aValueFrom(RumSessionType::class.java) }

        whenever(mockEventWriteScope.invoke(any())) doAnswer {
            val callback = it.getArgument<(EventBatchWriter) -> Unit>(0)
            callback.invoke(mockEventBatchWriter)
        }
        whenever(mockWriter.write(eq(mockEventBatchWriter), any(), eq(EventType.DEFAULT))) doReturn true

        whenever(mockBatteryInfoProvider.getState()) doReturn fakeBatteryInfo
        whenever(mockDisplayInfoProvider.getState()) doReturn fakeDisplayInfo

        fakeParentAttributes = forge.exhaustiveAttributes()
        whenever(mockParentScope.getCustomAttributes()) doReturn fakeParentAttributes

        val isValidSource = forge.aBool()

        val fakeSource = if (isValidSource) {
            forge.anElementFrom(
                ViewEvent.ViewEventSource.values().map { it.toJson().asString }
            )
        } else {
            forge.anAlphabeticalString()
        }

        fakeDatadogContext = fakeDatadogContext.copy(
            source = fakeSource
        )

        fakeVitalSource = if (isValidSource) {
            VitalAppLaunchEvent.VitalAppLaunchEventSource.fromJson(fakeSource)
        } else {
            null
        }

        initializeTestedScope()
    }

    // region childScope

    @Test
    fun `M have a ViewManager child scope W init() { with same sample rate }`() {
        // Given
        initializeTestedScope(fakeSampleRate, false)

        // When
        val childScope = testedScope.childScope

        // Then
        assertThat(childScope).isInstanceOf(RumViewManagerScope::class.java)
        assertThat(childScope?.sampleRate).isCloseTo(fakeSampleRate, offset(0.001f))
    }

    @Test
    fun `M delegate events to child scope W handleViewEvent() {TRACKED}`(
        forge: Forge
    ) {
        // Given
        testedScope.sessionState = RumSessionScope.State.TRACKED
        val event = forge.interactiveRumRawEvent()

        // When
        val result = testedScope.handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(result).isSameAs(testedScope)
        verify(mockChildScope).handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)
    }

    @Test
    fun `M delegate events to child scope W handleViewEvent() {NOT TRACKED}`() {
        // Given
        testedScope.sessionState = RumSessionScope.State.NOT_TRACKED
        val mockEvent: RumRawEvent = mock()

        // When
        val result = testedScope.handleEvent(mockEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(result).isSameAs(testedScope)
        verify(mockChildScope).handleEvent(
            same(mockEvent),
            same(fakeDatadogContext),
            same(mockEventWriteScope),
            isA<NoOpDataWriter<Any>>()
        )
    }

    @Test
    fun `M delegate events to child scope W handleViewEvent() {EXPIRED}`() {
        // Given
        testedScope.sessionState = RumSessionScope.State.EXPIRED
        val mockEvent = mock<RumRawEvent>()

        // When
        val result = testedScope.handleEvent(mockEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(result).isSameAs(testedScope)
        verify(mockChildScope).handleEvent(
            same(mockEvent),
            same(fakeDatadogContext),
            same(mockEventWriteScope),
            isA<NoOpDataWriter<Any>>()
        )
    }

    @Test
    fun `M not send any event downstream W handleEvent(SdkInit)`(
        forge: Forge
    ) {
        // Given
        val fakeEvent = forge.sdkInitEvent()

        // When
        testedScope.handleEvent(fakeEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        verify(mockChildScope, never()).handleEvent(any(), any(), any(), any())
    }

    // endregion

    // region Stopping Sessions

    @Test
    fun `M set session active to false W handleEvent { StopSession }`() {
        // Given
        whenever(mockChildScope.handleEvent(any(), any(), any(), any())) doReturn null

        // When
        val result =
            testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(result).isNull()
        assertThat(testedScope.isActive()).isFalse
    }

    @Test
    fun `M update context W handleEvent { StopSession }`() {
        // When
        val initialContext = testedScope.getRumContext()
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        val context = testedScope.getRumContext()
        assertThat(context.applicationId).isEqualTo(initialContext.applicationId)
        assertThat(context.isSessionActive).isFalse
    }

    fun `M return scope from handleEvent W stopped { with active child scopes }`() {
        // Given
        whenever(
            mockChildScope.handleEvent(
                any(),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        ) doReturn mockChildScope

        // When
        val result =
            testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(testedScope.isActive()).isFalse
    }

    @Test
    fun `M return null from handleEvent W stopped { completed child scopes }`() {
        // Given
        val stopEvent = RumRawEvent.StopSession()
        val fakeEvent: RumRawEvent = mock()
        whenever(
            mockChildScope.handleEvent(
                eq(stopEvent),
                eq(fakeDatadogContext),
                eq(mockEventWriteScope),
                any()
            )
        ) doReturn mockChildScope
        whenever(
            mockChildScope.handleEvent(
                eq(fakeEvent),
                eq(fakeDatadogContext),
                eq(mockEventWriteScope),
                any()
            )
        ) doReturn null

        // When
        val firstResult = testedScope.handleEvent(stopEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val secondResult = testedScope.handleEvent(fakeEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(firstResult).isSameAs(testedScope)
        assertThat(secondResult).isNull()
    }

    // endregion

    // region getRumContext()

    @Test
    fun `M have empty session context W init()+getRumContext()`() {
        // Given

        // When
        val context = testedScope.getRumContext()

        // Then
        assertThat(context.sessionId).isEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
        assertThat(context.applicationId).isEqualTo(fakeParentContext.applicationId)
        assertThat(context.viewId).isEqualTo(fakeParentContext.viewId)
    }

    @Test
    fun `M create new session context W handleEvent(view)+getRumContext() {sampling = 100}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(100f)

        // When
        val result =
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
        assertThat(context.applicationId).isEqualTo(fakeParentContext.applicationId)
        assertThat(context.viewId).isEqualTo(fakeParentContext.viewId)
    }

    @Test
    fun `M mark the last view slot W handleEvent(view) {session drawn as not tracked}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        val event = forge.startViewEvent()

        // When
        testedScope.handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then - the slot is read first, so what an earlier run left there still reaches its crash
        val sessionId = testedScope.getRumContext().sessionId
        inOrder(mockSdkCore) {
            verify(mockSdkCore).lastViewEvent
            verify(mockSdkCore).writeLastViewEvent(
                DatadogLateCrashReporter.untrackedSessionMarker(sessionId, event.eventTime.timestamp)
            )
        }
    }

    @Test
    fun `M mark the last view slot with the session W handleEvent(view) {session tracked}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(100f)
        val event = forge.startViewEvent()

        // When
        testedScope.handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then - read first, so what an earlier run left there still reaches its crash
        val sessionId = testedScope.getRumContext().sessionId
        inOrder(mockSdkCore) {
            verify(mockSdkCore).lastViewEvent
            verify(mockSdkCore).writeLastViewEvent(
                DatadogLateCrashReporter.trackedSessionMarker(
                    DatadogLateCrashReporter.CrashSession(
                        sessionId,
                        fakeParentContext.applicationId,
                        100f,
                        sampledForError = false,
                        version = fakeDatadogContext.version,
                        buildVersion = fakeDatadogContext.versionCode.toString()
                    ),
                    event.eventTime.timestamp
                )
            )
        }
        verify(mockSdkCore, never()).deleteLastViewEvent()
    }

    @Test
    fun `M mark the session kept on error W handleEvent(view) {rate misses, on error}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f, withheldEvents = mock(), sessionOnError = true)
        val event = forge.startViewEvent()

        // When
        testedScope.handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        val sessionId = testedScope.getRumContext().sessionId
        verify(mockSdkCore).writeLastViewEvent(
            DatadogLateCrashReporter.trackedSessionMarker(
                DatadogLateCrashReporter.CrashSession(
                    sessionId,
                    fakeParentContext.applicationId,
                    0f,
                    sampledForError = true,
                    version = fakeDatadogContext.version,
                    buildVersion = fakeDatadogContext.versionCode.toString()
                ),
                event.eventTime.timestamp
            )
        )
    }

    @Test
    fun `M mark the slot after the ended session clears it W handleEvent(view) {kept on error, renewed}`(
        forge: Forge
    ) {
        // Given - a session kept on error that ends without an error has its slot cleared
        val mockWithheldEvents = mock<WithheldEventWriter>()
        initializeTestedScope(0f, withheldEvents = mockWithheldEvents, sessionOnError = true)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val endedSessionId = testedScope.getRumContext().sessionId
        assertThat(testedScope.getRumContext().sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
        advanceTimeByMs(TEST_INACTIVITY_MS)

        // When
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then - the next session's marker is written after that clear, so it survives it
        assertThat(testedScope.getRumContext().sessionId).isNotEqualTo(endedSessionId)
        inOrder(mockWithheldEvents, mockSdkCore) {
            verify(mockWithheldEvents).endSession(eq(endedSessionId), any())
            verify(mockSdkCore).writeLastViewEvent(any())
        }
    }

    @Test
    fun `M replace the untracked marker W handleEvent(ResetSession) {session drawn as tracked after one not tracked}`(
        forge: Forge
    ) {
        // Given - the console's rate goes from 0 to 100 between two sessions of one run
        val published = AtomicReference(RemoteConfigValues(0f, 1))
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()).thenAnswer { published.get() }
        initializeTestedScope(remoteConfig = remoteConfig)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        assertThat(testedScope.getRumContext().sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
        published.set(RemoteConfigValues(100f, 2))

        // When
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then - a crash of the new session before its first view is not taken for the old one's
        assertThat(testedScope.getRumContext().sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(lastMarkerKey()).isEqualTo(TRACKED_MARKER_KEY)
    }

    @Test
    fun `M keep marking W handleEvent(ResetSession) {two sessions drawn as not tracked}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // When
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then - the new session's marker replaces the old one
        verify(mockSdkCore, times(2)).writeLastViewEvent(any())
        verify(mockSdkCore, never()).deleteLastViewEvent()
        assertThat(lastMarkerKey()).isEqualTo(UNTRACKED_MARKER_KEY)
    }

    @Test
    fun `M replace the untracked marker W handleEvent(view) {new scope after a stopped untracked one}`(
        forge: Forge
    ) {
        // Given - a session drawn as not tracked is stopped; the rate then goes to 100, and the
        // next interaction starts a session in a scope of its own, as the application scope does
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        assertThat(lastMarkerKey()).isEqualTo(UNTRACKED_MARKER_KEY)
        initializeTestedScope(100f)

        // When
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.getRumContext().sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(lastMarkerKey()).isEqualTo(TRACKED_MARKER_KEY)
    }

    @Test
    fun `M not mark the slot W handleEvent(view) {stopped session renewed while draining}`(
        forge: Forge
    ) {
        // Given - no on-error capture: a stopped session still renews on an interaction once expired
        initializeTestedScope(100f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val stoppedSessionId = testedScope.getRumContext().sessionId
        advanceTimeByMs(TEST_INACTIVITY_MS)

        // When
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then - it was drawn again, but the slot speaks for the session that replaced it
        assertThat(testedScope.getRumContext().sessionId).isNotEqualTo(stoppedSessionId)
        verify(mockSdkCore, times(1)).writeLastViewEvent(any())
    }

    @Test
    fun `M create new untracked context W handleEvent(view)+getRumContext() {sampling = 0}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)

        // When
        val result =
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
        assertThat(context.applicationId).isEqualTo(fakeParentContext.applicationId)
        assertThat(context.viewId).isEqualTo(fakeParentContext.viewId)
    }

    @Test
    fun `M create new context W handleEvent(view)+getRumContext() {sampling = x}`(
        forge: Forge
    ) {
        var tracked = 0
        var untracked = 0
        var other = 0
        val knownSessionId = mutableSetOf<String>()

        repeat(1000) {
            // Given
            initializeTestedScope(fakeSampleRate)

            // When
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
            val context = testedScope.getRumContext()

            // Then
            assertThat(context.sessionId).isNotEqualTo(RumContext.NULL_UUID)
            assertThat(knownSessionId).doesNotContain(context.sessionId)
            knownSessionId.add(context.sessionId)
            when (context.sessionState) {
                RumSessionScope.State.NOT_TRACKED -> untracked++
                RumSessionScope.State.TRACKED -> tracked++
                RumSessionScope.State.EXPIRED,
                RumSessionScope.State.WITHHELD -> other++
            }
        }

        assertThat(other).isZero()
        val sampledRate = tracked.toFloat() * 100f / (tracked + untracked).toFloat()
        // because sampling is random based we can't guarantee exactly 75%
        assertThat(sampledRate).isCloseTo(fakeSampleRate, offset(5f))
    }

    @Test
    fun `M create new session context W handleEvent(SdkInit)+getRumContext() {sampling = 100, foreground}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(100f)

        // When
        val result = testedScope
            .handleEvent(
                forge.sdkInitEvent().copy(isAppInForeground = true),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
        assertThat(context.applicationId).isEqualTo(fakeParentContext.applicationId)
        assertThat(context.viewId).isEqualTo(fakeParentContext.viewId)
    }

    @Test
    fun `M create new session context W handleEvent(SdkInit)+getRumContext(){sampling=100,background+enabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(100f, backgroundTrackingEnabled = true)

        // When
        val result = testedScope
            .handleEvent(
                forge.sdkInitEvent().copy(isAppInForeground = false),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.BACKGROUND_LAUNCH)
        assertThat(context.applicationId).isEqualTo(fakeParentContext.applicationId)
        assertThat(context.viewId).isEqualTo(fakeParentContext.viewId)
    }

    @Test
    fun `M not create new session context W handleEvent(SdkInit)+getRumContext(){sampling=100,background+disabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(100f, backgroundTrackingEnabled = false)

        // When
        val result = testedScope
            .handleEvent(
                forge.sdkInitEvent().copy(isAppInForeground = false),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
        assertThat(context.applicationId).isEqualTo(fakeParentContext.applicationId)
        assertThat(context.viewId).isEqualTo(fakeParentContext.viewId)
    }

    @Test
    fun `M keep session context W handleEvent(non interactive) {before expiration}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        val result = testedScope.handleEvent(mock(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
    }

    @Test
    fun `M keep session context W handleEvent(action) {before expiration}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        val result =
            testedScope.handleEvent(forge.startActionEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
    }

    @Test
    fun `M keep session context W handleEvent(view) {before expiration}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        val result =
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
    }

    @Test
    fun `M update context W handleEvent(non interactive) {after expiration, background enabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(backgroundTrackingEnabled = true)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result = testedScope.handleEvent(mock(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
    }

    @Test
    fun `M update context W handleEvent(non interactive) {after expiration, background disabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(backgroundTrackingEnabled = false)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result = testedScope.handleEvent(mock(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
    }

    @Test
    fun `M update context W handleEvent(action) {after expiration}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result =
            testedScope.handleEvent(forge.startActionEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.INACTIVITY_TIMEOUT)
    }

    @Test
    fun `M update context W handleEvent(view) {after expiration}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result =
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.INACTIVITY_TIMEOUT)
    }

    @Test
    fun `M update context W handleEvent(resource) {after expiration, background enabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(backgroundTrackingEnabled = true)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result =
            testedScope.handleEvent(forge.startResourceEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.BACKGROUND_LAUNCH)
    }

    @Test
    fun `M update context W handleEvent(error) {after expiration, background enabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(backgroundTrackingEnabled = true)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result = testedScope.handleEvent(forge.addErrorEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.BACKGROUND_LAUNCH)
    }

    @Test
    fun `M update context W handleEvent(resource) {after expiration, background disabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(backgroundTrackingEnabled = false)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result =
            testedScope.handleEvent(forge.startResourceEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
    }

    @Test
    fun `M keep a fatal error untracked after expiration when sample rate is zero`(forge: Forge) {
        initializeTestedScope(sampleRate = 0f, backgroundTrackingEnabled = false)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        advanceTimeByMs(TEST_INACTIVITY_MS)

        testedScope.handleEvent(
            forge.addErrorEvent().copy(isFatal = true),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        assertThat(testedScope.getRumContext().sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
    }

    @Test
    fun `M renew session for a fatal error after expiration with background disabled`(forge: Forge) {
        initializeTestedScope(backgroundTrackingEnabled = false)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()
        advanceTimeByMs(TEST_INACTIVITY_MS)

        testedScope.handleEvent(
            forge.addErrorEvent().copy(isFatal = true),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        val context = testedScope.getRumContext()
        assertThat(context.sessionId).isNotEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.BACKGROUND_LAUNCH)
    }

    @Test
    fun `M update context W handleEvent(error) {after expiration, background disabled}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(backgroundTrackingEnabled = false)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val result = testedScope.handleEvent(
            forge.addErrorEvent().copy(isFatal = false),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId).isEqualTo(initialContext.sessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.USER_APP_LAUNCH)
    }

    @Test
    fun `M renew once W the inactivity limit is reached during deep sleep`() {
        // Prior sleep puts the two clocks far enough apart to catch a renewal based on event time.
        stubTimeProvider.elapsedRealtimeMs += TEST_MAX_DURATION_MS
        startView()
        val initialSessionId = testedScope.sessionId

        // Only elapsed realtime advances during sleep. The event clock stays on uptime.
        stubTimeProvider.elapsedRealtimeMs += TEST_INACTIVITY_MS
        startView()
        val renewed = testedScope.getRumContext()
        assertThat(renewed.sessionId).isNotEqualTo(initialSessionId)
        assertThat(renewed.sessionStartReason).isEqualTo(RumSessionScope.StartReason.INACTIVITY_TIMEOUT)

        startView()
        assertThat(testedScope.sessionId).isEqualTo(renewed.sessionId)
    }

    @Test
    fun `M renew once for a background resource W inactivity expires during deep sleep`() {
        initializeTestedScope(100f, backgroundTrackingEnabled = true)
        stubTimeProvider.elapsedRealtimeMs += TEST_MAX_DURATION_MS
        startView()
        val initial = testedScope.sessionId

        stubTimeProvider.elapsedRealtimeMs += TEST_INACTIVITY_MS
        testedScope.handleEvent(forge.startResourceEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val background = testedScope.getRumContext()
        assertThat(background.sessionId).isNotEqualTo(initial).isNotEqualTo(RumContext.NULL_UUID)
        assertThat(background.sessionStartReason).isEqualTo(RumSessionScope.StartReason.BACKGROUND_LAUNCH)

        startView()
        assertThat(testedScope.sessionId).isEqualTo(background.sessionId)
    }

    @Test
    fun `M count deep sleep towards maximum duration W interactions prevent inactivity`() {
        startView()
        val initialSessionId = testedScope.sessionId
        repeat((TEST_MAX_DURATION_MS / TEST_SLEEP_MS).toInt()) {
            assertThat(testedScope.sessionId).isEqualTo(initialSessionId)
            stubTimeProvider.elapsedRealtimeMs += TEST_SLEEP_MS
            startView()
        }
        assertThat(testedScope.sessionId).isNotEqualTo(initialSessionId)
        assertThat(testedScope.getRumContext().sessionStartReason).isEqualTo(RumSessionScope.StartReason.MAX_DURATION)
    }

    @Test
    fun `M update context W handleEvent(non interactive) {after timeout threshold}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(
            forge.startViewEvent(eventTime = currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val initialContext = testedScope.getRumContext()
        val repeatCount = (TEST_MAX_DURATION_MS / TEST_SLEEP_MS) + 1
        repeat(repeatCount.toInt()) {
            advanceTimeByMs(TEST_SLEEP_MS)
            testedScope.handleEvent(
                forge.startActionEvent(continuous = false, eventTime = currentFakeTime()),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        }

        // When
        advanceTimeByMs(TEST_SLEEP_MS)
        val result = testedScope.handleEvent(mock(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.MAX_DURATION)
    }

    @Test
    fun `M update context W handleEvent(action) {after timeout threshold}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(
            forge.startViewEvent(eventTime = currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val initialContext = testedScope.getRumContext()
        val repeatCount = (TEST_MAX_DURATION_MS / TEST_SLEEP_MS) + 1
        repeat(repeatCount.toInt()) {
            advanceTimeByMs(TEST_SLEEP_MS)
            testedScope.handleEvent(
                forge.startActionEvent(eventTime = currentFakeTime()),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        }

        // When
        advanceTimeByMs(TEST_SLEEP_MS)
        val result = testedScope.handleEvent(
            forge.startActionEvent(eventTime = currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.MAX_DURATION)
    }

    @Test
    fun `M update context W handleEvent(view) {after timeout threshold}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(
            forge.startViewEvent(eventTime = currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val initialContext = testedScope.getRumContext()
        val repeatCount = (TEST_MAX_DURATION_MS / TEST_SLEEP_MS) + 1
        repeat(repeatCount.toInt()) {
            advanceTimeByMs(TEST_SLEEP_MS)
            testedScope.handleEvent(
                forge.startActionEvent(eventTime = currentFakeTime()),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        }

        // When
        advanceTimeByMs(TEST_SLEEP_MS)
        val result = testedScope.handleEvent(
            forge.startViewEvent(eventTime = currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.MAX_DURATION)
    }

    @Test
    fun `M create new context W handleEvent(ResetSession)+getRumContext()`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        val result =
            testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(initialContext.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.EXPLICIT_STOP)
        assertThat(context.applicationId).isEqualTo(fakeParentContext.applicationId)
        assertThat(context.viewId).isEqualTo(fakeParentContext.viewId)
    }

    // endregion

    // region Forced Session

    @Test
    fun `M start a tracked session W handleEvent(SetForcedSession) { zero sample rate }`() {
        // Given
        initializeTestedScope(0f)

        // When
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(context.sessionId).isNotEqualTo(RumContext.NULL_UUID)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(context.sessionStartReason).isEqualTo(RumSessionScope.StartReason.EXPLICIT_STOP)
    }

    @Test
    fun `M keep the running session W handleEvent(SetForcedSession) { already collected }`(
        @Forgery key: RumScopeKey
    ) {
        // Given a live session the draw already kept. It has to be started by an interaction:
        // a session renewed with no interaction behind it expires on the very next event.
        initializeTestedScope(100f, withMockChildScope = false)
        testedScope.handleEvent(
            RumRawEvent.StartView(key, emptyMap()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val collectedSessionId = testedScope.getRumContext().sessionId
        assertThat(testedScope.getRumContext().sessionState).isEqualTo(RumSessionScope.State.TRACKED)

        // When
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        // RUM cannot retro-collect what a running session already dropped, so cutting a session
        // that is already collected in two would gain nothing. Same behaviour as iOS and HarmonyOS.
        assertThat(testedScope.getRumContext().sessionId).isEqualTo(collectedSessionId)
        assertThat(testedScope.forcedSession).isTrue()
    }

    @Test
    fun `M keep the running forced session W handleEvent(SetForcedSession) { called again }`() {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val forcedSessionId = testedScope.getRumContext().sessionId

        // When
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.getRumContext().sessionId).isEqualTo(forcedSessionId)
    }

    @Test
    fun `M leave the forced session alone W handleEvent(ResetSession)`() {
        // A reset would only replace a forced session with an identical forced session, so the
        // renewal buys nothing and costs the view the user is on. This is the path a console
        // publishing "apply immediately" takes, and it must not cut a session the host application
        // deliberately asked to keep.
        initializeTestedScope(0f)
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val forcedSessionId = testedScope.getRumContext().sessionId

        // When
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(context.sessionId).isEqualTo(forcedSessionId)
        assertThat(context.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
    }

    @Test
    fun `M renew on a reset W handleEvent(ResetSession) { session is not forced }`() {
        // The negative control for the test above: an ordinary session is still renewed, so the
        // guard is about forcing and not about resets in general.
        initializeTestedScope(100f)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val firstSessionId = testedScope.getRumContext().sessionId

        // When
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.getRumContext().sessionId).isNotEqualTo(firstSessionId)
    }

    @Test
    fun `M report a full rate and no configuration version W a forced session is drawn`() {
        // A forced session was not drawn, so it does not report a rate it was drawn at: it reports
        // the rate that describes it, which is that every session like it is kept. Reporting the
        // rate it would have been drawn at would have the intake weight one deliberately kept
        // session as the whole population that rate implies, and leave nothing to tell it from a
        // lucky draw. This is the reporting the other SDKs use.
        val mockRemoteConfig: RemoteConfigStore = mock()
        whenever(mockRemoteConfig.snapshot()).thenReturn(RemoteConfigValues(1f, 7))
        initializeTestedScope(1f, remoteConfig = mockRemoteConfig)

        // When
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.effectiveSampleRate).isEqualTo(100f)
        assertThat(testedScope.drawnConfiguration).isNull()
    }

    @Test
    fun `M report the drawn rate and its version W a session is drawn without forcing`() {
        // The negative control: the same store, the same rates, no forcing.
        val mockRemoteConfig: RemoteConfigStore = mock()
        whenever(mockRemoteConfig.snapshot()).thenReturn(RemoteConfigValues(1f, 7))
        initializeTestedScope(1f, remoteConfig = mockRemoteConfig)

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        assertThat(testedScope.effectiveSampleRate).isEqualTo(1f)
        assertThat(testedScope.drawnConfiguration).isEqualTo(DrawnConfiguration(version = 7))
    }

    @Test
    fun `M tell Session Replay the session is forced W handleEvent(SetForcedSession)`() {
        // Given
        initializeTestedScope(0f, withMockChildScope = false)

        // When
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, atLeastOnce()).sendEvent(argumentCaptor.capture())
        assertThat(argumentCaptor.lastValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to true,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    testedScope.getRumContext().sessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    // endregion

    // region Remote Configuration

    @Test
    fun `M keep one snapshot per draw W a response arrives during beforeSampling`() {
        val first = RemoteConfigValues(100f, 1, custom = """{"cohort":"first"}""")
        val second = RemoteConfigValues(0f, 2, custom = """{"cohort":"second"}""")
        val published = AtomicReference(first)
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()).thenAnswer { published.get() }
        val seen = mutableListOf<BeforeSamplingContext>()
        initializeTestedScope(remoteConfig = remoteConfig, beforeSampling = {
            seen.add(it)
            val responseThread = Thread { published.set(second) }
            responseThread.start()
            responseThread.join(5_000)
            check(!responseThread.isAlive)
            null
        })

        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        assertThat(published.get()).isEqualTo(second)
        assertThat(seen.single().sessionSampleRate).isEqualTo(100f)
        assertThat(seen.single().custom).isEqualTo(mapOf("cohort" to "first"))
        assertThat(testedScope.effectiveSampleRate).isEqualTo(100f)
        assertThat(testedScope.drawnConfiguration?.version).isEqualTo(1)

        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        assertThat(seen.last().sessionSampleRate).isEqualTo(0f)
        assertThat(seen.last().custom).isEqualTo(mapOf("cohort" to "second"))
        assertThat(testedScope.effectiveSampleRate).isEqualTo(0f)
        assertThat(testedScope.drawnConfiguration?.version).isEqualTo(2)
    }

    @Test
    fun `M draw the session with the console's rates W handleEvent { remote configuration stored }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(42f, 7)
        initializeTestedScope(sampleRate = 100f, remoteConfig = remoteConfig)

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        assertThat(testedScope.effectiveSampleRate).isEqualTo(42f)
        assertThat(testedScope.drawnConfiguration).isEqualTo(
            DrawnConfiguration(version = 7)
        )
    }

    @Test
    fun `M fall back to the init values W handleEvent { console set nothing }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(null)
        initializeTestedScope(sampleRate = 80f, remoteConfig = remoteConfig)

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then - the draw used the init values, and version 0 says no configuration was ever fetched
        assertThat(testedScope.effectiveSampleRate).isEqualTo(80f)
        assertThat(testedScope.drawnConfiguration?.version).isZero()
    }

    @Test
    fun `M remember the draw for the session's events W handleEvent { remote configuration on }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(42f, 9)
        initializeTestedScope(remoteConfig = remoteConfig)

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then - the version in force at the draw travels to the view scopes, which report it
        val record = testedScope.drawnConfiguration
        assertThat(record?.version).isEqualTo(9)
        verify(mockChildScope).drawnConfiguration = record
    }

    @Test
    fun `M ask the console again W handleEvent { a session was just drawn }`() {
        // Given
        var fetches = 0
        initializeTestedScope(onSessionDrawn = { fetches++ })

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        assertThat(fetches).isOne()
    }

    @Test
    fun `M record no draw W handleEvent { the app did not opt in }`() {
        // Given
        initializeTestedScope()

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then - events keep reporting the init values, which are the values the draw used anyway
        assertThat(testedScope.drawnConfiguration).isNull()
    }

    @Test
    fun `M tell Session Replay the console's replay rate W handleEvent { remote rate stored }`(
        @Forgery key: RumScopeKey
    ) {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(100f)
        initializeTestedScope(withMockChildScope = false, remoteConfig = remoteConfig)

        // When
        testedScope.handleEvent(
            RumRawEvent.StartView(key, emptyMap()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, atLeastOnce()).sendEvent(argumentCaptor.capture())
        assertThat(argumentCaptor.lastValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    testedScope.getRumContext().sessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    // endregion

    // region Active View

    @Test
    fun `M return active view W activeView`() {
        // Given
        val mockViewScope = mock<RumViewScope>()
        whenever(mockChildScope.activeView) doReturn mockViewScope

        // When
        val result = testedScope.activeView

        // Then
        assertThat(result).isSameAs(mockViewScope)
    }

    @Test
    fun `M return null W activeView { no active view }`() {
        // Given
        whenever(mockChildScope.activeView) doReturn null

        // When
        val result = testedScope.activeView

        // Then
        assertThat(result).isNull()
    }

    @Test
    fun `M return null W activeView { child scope is null}`() {
        // Given
        testedScope.childScope = null

        // When
        val result = testedScope.activeView

        // Then
        assertThat(result).isNull()
    }

    @Test
    fun `M return null W activeView { session scope is not active }`() {
        // Given
        val mockViewScope = mock<RumViewScope>()
        whenever(mockChildScope.activeView) doReturn mockViewScope
        testedScope.isActive = false

        // When
        val result = testedScope.activeView

        // Then
        assertThat(result).isNull()
    }

    // endregion

    // region Session Listener

    @Test
    fun `M notify listener W session is updated {tracked, timed out}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()
        val repeatCount = (TEST_MAX_DURATION_MS / TEST_SLEEP_MS) + 1
        repeat(repeatCount.toInt()) {
            advanceTimeByMs(TEST_SLEEP_MS)
            testedScope.handleEvent(forge.startActionEvent(false), fakeDatadogContext, mockEventWriteScope, mockWriter)
        }

        // When
        advanceTimeByMs(TEST_MAX_DURATION_MS)
        val newEvent = forge.startViewEvent()
        val result = testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
            .isNotEqualTo(initialContext.sessionId)
        verify(mockChildScope).renewViewScopes(eventTime = newEvent.eventTime)
        verify(mockSessionListener).onSessionStarted(initialContext.sessionId, false)
        verify(mockSessionListener).onSessionStarted(context.sessionId, false)
    }

    @Test
    fun `M notify listener W session is updated {tracked, expired}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val newEvent = forge.startViewEvent()
        val result = testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
            .isNotEqualTo(initialContext.sessionId)
        verify(mockChildScope).renewViewScopes(eventTime = newEvent.eventTime)
        verify(mockSessionListener).onSessionStarted(initialContext.sessionId, false)
        verify(mockSessionListener).onSessionStarted(context.sessionId, false)
    }

    @Test
    fun `M notify listener W session is updated {tracked, manual reset}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        val resetEvent = RumRawEvent.ResetSession()
        val result = testedScope.handleEvent(resetEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
            .isNotEqualTo(initialContext.sessionId)
        verify(mockChildScope).renewViewScopes(eventTime = resetEvent.eventTime)
        verify(mockSessionListener).onSessionStarted(initialContext.sessionId, false)
        verify(mockSessionListener).onSessionStarted(context.sessionId, false)
    }

    @Test
    fun `M notify listener W session is updated {not tracked, timed out}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()
        val repeatCount = (TEST_MAX_DURATION_MS / TEST_SLEEP_MS) + 1
        repeat(repeatCount.toInt()) {
            advanceTimeByMs(TEST_SLEEP_MS)
            testedScope.handleEvent(forge.startActionEvent(false), fakeDatadogContext, mockEventWriteScope, mockWriter)
        }

        // When
        advanceTimeByMs(TEST_MAX_DURATION_MS)
        val newEvent = forge.startViewEvent()
        val result = testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
            .isNotEqualTo(initialContext.sessionId)
        verify(mockChildScope).renewViewScopes(eventTime = newEvent.eventTime)
        verify(mockSessionListener).onSessionStarted(initialContext.sessionId, true)
        verify(mockSessionListener).onSessionStarted(context.sessionId, true)
    }

    @Test
    fun `M notify listener W session is updated {not tracked, expired}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val newEvent = forge.startViewEvent()
        val result = testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
            .isNotEqualTo(initialContext.sessionId)
        verify(mockChildScope).renewViewScopes(eventTime = newEvent.eventTime)
        verify(mockSessionListener).onSessionStarted(initialContext.sessionId, true)
        verify(mockSessionListener).onSessionStarted(context.sessionId, true)
    }

    @Test
    fun `M notify listener W session is updated {not tracked, manual reset}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val initialContext = testedScope.getRumContext()

        // When
        val result =
            testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val context = testedScope.getRumContext()

        // Then
        assertThat(result).isSameAs(testedScope)
        assertThat(context.sessionId)
            .isNotEqualTo(RumContext.NULL_UUID)
            .isNotEqualTo(initialContext.sessionId)
        verify(mockSessionListener).onSessionStarted(initialContext.sessionId, true)
        verify(mockSessionListener).onSessionStarted(context.sessionId, true)
    }

    // endregion

    // region Session Replay Event Bus

    @Test
    fun `M notify Session Replay feature W new interaction event received`(
        forge: Forge
    ) {
        // Given
        val fakeInteractionEvent1 = forge.interactiveRumRawEvent()
        val fakeInteractionEvent2 = forge.interactiveRumRawEvent()
        testedScope.handleEvent(fakeInteractionEvent1, fakeDatadogContext, mockEventWriteScope, mockWriter)
        testedScope.handleEvent(fakeInteractionEvent2, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, times(2))
            .sendEvent(argumentCaptor.capture())
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    testedScope.getRumContext().sessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    testedScope.getRumContext().sessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    @Test
    fun `M notify Session Replay feature W new non-interaction event received`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(backgroundTrackingEnabled = false)
        val fakeNonInteractionEvent1 = forge.anyRumEvent(
            excluding = listOf(
                RumRawEvent.StartView::class,
                RumRawEvent.StartAction::class
            )
        ).let { if (it is RumRawEvent.AddError) it.copy(isFatal = false) else it }
        val fakeNonInteractionEvent2 = forge.anyRumEvent(
            excluding = listOf(
                RumRawEvent.StartView::class,
                RumRawEvent.StartAction::class
            )
        ).let { if (it is RumRawEvent.AddError) it.copy(isFatal = false) else it }
        // Fatal errors can renew a session even when background tracking is disabled.
        testedScope.handleEvent(fakeNonInteractionEvent1, fakeDatadogContext, mockEventWriteScope, mockWriter)
        testedScope.handleEvent(fakeNonInteractionEvent2, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, times(2))
            .sendEvent(argumentCaptor.capture())
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    testedScope.getRumContext().sessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    testedScope.getRumContext().sessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    @Test
    fun `M notify Session Replay feature W session is updated {tracked, timed out}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val firstSessionId = testedScope.getRumContext().sessionId

        // When
        advanceTimeByMs(TEST_MAX_DURATION_MS)
        val newEvent = forge.startViewEvent()
        testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val secondSessionId = testedScope.getRumContext().sessionId

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, times(2))
            .sendEvent(argumentCaptor.capture())
        verify(mockChildScope).renewViewScopes(eventTime = newEvent.eventTime)
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to firstSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to secondSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    @Test
    fun `M notify Session Replay feature W session is updated {tracked, expired}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val firstSessionId = testedScope.getRumContext().sessionId

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val newEvent = forge.startViewEvent()
        testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val secondSessionId = testedScope.getRumContext().sessionId

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, times(2))
            .sendEvent(argumentCaptor.capture())
        verify(mockChildScope).renewViewScopes(newEvent.eventTime)
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    firstSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    secondSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    @Test
    fun `M notify Session Replay feature W session is updated {tracked, manual reset}`(
        forge: Forge
    ) {
        // Given
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val firstSessionId = testedScope.getRumContext().sessionId

        // When
        val resetEvent = RumRawEvent.ResetSession()
        testedScope.handleEvent(resetEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)

        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val secondSessionId = testedScope.getRumContext().sessionId

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, times(3))
            .sendEvent(argumentCaptor.capture())
        verify(mockChildScope).renewViewScopes(resetEvent.eventTime)
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    firstSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    secondSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.thirdValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to true,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to
                    secondSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    @Test
    fun `M notify Session Replay feature W session is updated {not tracked, timed out}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val firstSessionId = testedScope.getRumContext().sessionId

        // When
        advanceTimeByMs(TEST_MAX_DURATION_MS)
        val newEvent = forge.startViewEvent()
        testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val secondSessionId = testedScope.getRumContext().sessionId

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockChildScope).renewViewScopes(newEvent.eventTime)
        verify(mockSessionReplayFeatureScope, times(2))
            .sendEvent(argumentCaptor.capture())
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to firstSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to secondSessionId,

                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,

                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,

                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false

            )
        )
    }

    @Test
    fun `M notify Session Replay feature W session is updated {not tracked, expired}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val firstSessionId = testedScope.getRumContext().sessionId

        // When
        advanceTimeByMs(TEST_INACTIVITY_MS)
        val newEvent = forge.startViewEvent()
        testedScope.handleEvent(newEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        val secondSessionId = testedScope.getRumContext().sessionId

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, times(2))
            .sendEvent(argumentCaptor.capture())
        verify(mockChildScope).renewViewScopes(eventTime = newEvent.eventTime)
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to firstSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to secondSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    @Test
    fun `M notify Session Replay feature W session is updated {not tracked, manual reset}`(
        forge: Forge
    ) {
        // Given
        initializeTestedScope(0f)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val firstSessionId = testedScope.getRumContext().sessionId

        // When
        val resetEvent = RumRawEvent.ResetSession()
        testedScope.handleEvent(resetEvent, fakeDatadogContext, mockEventWriteScope, mockWriter)
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        val secondSessionId = testedScope.getRumContext().sessionId

        // Then
        val argumentCaptor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, times(3))
            .sendEvent(argumentCaptor.capture())

        verify(mockChildScope).renewViewScopes(eventTime = resetEvent.eventTime)
        assertThat(argumentCaptor.firstValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to firstSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.secondValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to secondSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
        assertThat(argumentCaptor.thirdValue).isEqualTo(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to
                    RumSessionScope.RUM_SESSION_RENEWED_BUS_MESSAGE,
                RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY to false,
                // No remote sampling configured here, so Session Replay is told to keep using the
                // rate the app was built with.
                RumSessionScope.RUM_SESSION_FORCED_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to secondSessionId,
                RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to false,
                RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to false
            )
        )
    }

    @Test
    fun `M do nothing W session is updated {no SessionReplay feature registered}`(
        forge: Forge
    ) {
        // Given
        whenever(mockSdkCore.getFeature(Feature.SESSION_REPLAY_FEATURE_NAME))
            .thenReturn(null)

        // When
        initializeTestedScope(forge.aFloat())

        // Then
        verifyNoInteractions(mockSessionReplayFeatureScope)
    }

    @ParameterizedTest
    @MethodSource("testScenarios")
    fun `M call onAppStartEvent W handleEvent { AppStartEvent }`(
        scenario: RumStartupScenario
    ) {
        // Given
        val event = RumRawEvent.AppStartEvent(
            scenario = scenario
        )

        testedScope.handleEvent(
            event = fakeInitialViewEvent,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )

        // When
        testedScope.handleEvent(
            event = event,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )

        // Then
        verify(mockRumSessionScopeStartupManager).onAppStartEvent(event = eq(event))

        verifyNoMoreInteractions(mockRumSessionScopeStartupManager)
    }

    @ParameterizedTest
    @MethodSource("testScenarios")
    fun `M call onTTIDEvent W handleEvent { AppStartTTIDEvent }`(
        scenario: RumStartupScenario,
        forge: Forge
    ) {
        // Given
        val info = RumTTIDInfo(
            scenario = scenario,
            durationNs = forge.aLong(min = 0, max = 10000)
        )

        val event = RumRawEvent.AppStartTTIDEvent(info = info)

        testedScope.handleEvent(
            event = fakeInitialViewEvent,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )

        // When
        val result = testedScope.handleEvent(
            event = event,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )

        val rumContext = checkNotNull(result).getRumContext()

        // Then
        verify(mockRumSessionScopeStartupManager).onTTIDEvent(
            event = event,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter,
            rumContext = rumContext,
            customAttributes = fakeParentAttributes
        )

        verifyNoMoreInteractions(mockRumSessionScopeStartupManager)
    }

    @Test
    fun `M stop profiler W handleEvent { AppStartTTIDEvent, session not tracked }`(
        forge: Forge
    ) {
        // Given
        val mockProfilingFeatureScope = mock<FeatureScope>()
        whenever(mockSdkCore.getFeature(Feature.PROFILING_FEATURE_NAME)) doReturn mockProfilingFeatureScope
        val event = mock<RumRawEvent.AppStartTTIDEvent>()

        testedScope.handleEvent(
            event = fakeInitialViewEvent,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )
        testedScope.sessionState =
            forge.aValueFrom(RumSessionScope.State::class.java, exclude = listOf(RumSessionScope.State.TRACKED))

        // When
        testedScope.handleEvent(
            event = event,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )

        // Then
        verify(mockProfilingFeatureScope).sendEvent(ProfilerStopEvent.TTID())
    }

    @Test
    fun `M call onTTFDEvent W handleEvent { AppStartTTFDEvent }`() {
        // Given
        val event = RumRawEvent.AppStartTTFDEvent()

        testedScope.handleEvent(
            event = fakeInitialViewEvent,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )

        // When
        val result = testedScope.handleEvent(
            event = event,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter
        )

        val rumContext = checkNotNull(result).getRumContext()

        // Then
        verify(mockRumSessionScopeStartupManager).onTTFDEvent(
            event = event,
            datadogContext = fakeDatadogContext,
            writeScope = mockEventWriteScope,
            writer = mockWriter,
            rumContext = rumContext,
            customAttributes = fakeParentAttributes
        )

        verifyNoMoreInteractions(mockRumSessionScopeStartupManager)
    }

    // endregion

    // region Internal

    private fun startView() {
        testedScope.handleEvent(
            forge.startViewEvent(eventTime = currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
    }

    private fun advanceTimeByMs(ms: Long) {
        stubTimeProvider.elapsedTimeNs += TimeUnit.MILLISECONDS.toNanos(ms)
        stubTimeProvider.elapsedRealtimeMs += ms
    }

    private fun currentFakeTime(): Time {
        return Time(
            timestamp = stubTimeProvider.deviceTimestampMs,
            nanoTime = stubTimeProvider.elapsedTimeNs
        )
    }

    // region Session on error

    private fun startWithheldSession(
        sampleRate: Float = 0f,
        sessionOnError: Boolean = true,
        remoteConfig: RemoteConfigStore? = null,
        beforeSampling: BeforeSamplingCallback? = null
    ): WithheldEventWriter {
        // engaged, as the real writer is once a session is drawn on error
        val withheldEvents = mock<WithheldEventWriter> { on { mayHaveSessionToSettle() } doReturn true }
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.GRANTED)
        initializeTestedScope(
            sampleRate = sampleRate,
            remoteConfig = remoteConfig,
            beforeSampling = beforeSampling,
            withheldEvents = withheldEvents,
            sessionOnError = sessionOnError
        )
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        return withheldEvents
    }

    @Test
    fun `M withhold the session W draw { rate missed, sessionOnError on }`() {
        // When
        val withheldEvents = startWithheldSession()

        // Then
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
        assertThat(testedScope.sampledForError).isTrue
        assertThat(testedScope.getRumContext().sampledForError).isTrue
        assertThat(testedScope.effectiveSampleRate).isEqualTo(0f)
        verify(mockChildScope).sampleRate = 0f
        verify(withheldEvents).startWithholding(testedScope.sessionId, mockEventBatchWriter)
        verify(mockSessionListener).onSessionStarted(testedScope.sessionId, true)
        verify(mockSessionEndedMetricDispatcher, never()).startMetric(any(), any(), any(), any())
    }

    @Test
    fun `M not withhold W draw { rate kept the session, sessionOnError on }`() {
        // When
        val withheldEvents = startWithheldSession(sampleRate = 100f)

        // Then
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(testedScope.sampledForError).isFalse
        assertThat(testedScope.getRumContext().sampledForError).isFalse
        assertThat(testedScope.effectiveSampleRate).isEqualTo(100f)
        verify(withheldEvents, never()).startWithholding(any(), any())
    }

    @Test
    fun `M not track W draw { rate missed, sessionOnError off }`() {
        // When
        startWithheldSession(sessionOnError = false)

        // Then
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
        assertThat(testedScope.sampledForError).isFalse
    }

    @Test
    fun `M not withhold W draw { nothing to buffer with }`() {
        // Given
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.GRANTED)
        initializeTestedScope(sampleRate = 0f, sessionOnError = true)

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
    }

    @Test
    fun `M take the console's switch over init W draw { remote sessionOnError }`() {
        // Given
        val remoteOn = mock<RemoteConfigStore>()
        whenever(remoteOn.snapshot()) doReturn RemoteConfigValues(0f, 1, sessionOnError = true)
        val remoteOff = mock<RemoteConfigStore>()
        whenever(remoteOff.snapshot()) doReturn RemoteConfigValues(0f, 1, sessionOnError = false)

        // When
        startWithheldSession(sessionOnError = false, remoteConfig = remoteOn)
        val switchedOn = testedScope.sessionState
        startWithheldSession(sessionOnError = true, remoteConfig = remoteOff)
        val switchedOff = testedScope.sessionState

        // Then
        assertThat(switchedOn).isEqualTo(RumSessionScope.State.WITHHELD)
        assertThat(switchedOff).isEqualTo(RumSessionScope.State.NOT_TRACKED)
    }

    @Test
    fun `M turn the switch off W draw { beforeSampling sets the rate to 0 }`() {
        // When
        startWithheldSession(sampleRate = 50f, beforeSampling = { 0f })

        // Then
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
    }

    @Test
    fun `M keep the switch W draw { beforeSampling leaves the rate alone }`() {
        // When
        startWithheldSession(beforeSampling = { null })

        // Then
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
    }

    @Test
    fun `M hand the buffer to the views W handleEvent { withheld session }`() {
        // Given
        val withheldEvents = startWithheldSession()
        val event = forge.startViewEvent()

        // When
        testedScope.handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        verify(mockChildScope).handleEvent(event, fakeDatadogContext, mockEventWriteScope, withheldEvents)
    }

    @Test
    fun `M hand the views nothing to write with W handleEvent { stopped withheld session }`() {
        // Given - the session was thrown away at the stop; what its views still drain has nowhere to go
        startWithheldSession()
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // When
        val event = forge.stopViewEvent()
        testedScope.handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        verify(
            mockChildScope
        ).handleEvent(eq(event), eq(fakeDatadogContext), eq(mockEventWriteScope), isA<NoOpDataWriter<Any>>())
    }

    @Test
    fun `M hold nothing and drop what was held W handleEvent { consent withdrawn }`() {
        // Given
        val withheldEvents = startWithheldSession()
        val event = forge.startViewEvent()
        val notGranted = fakeDatadogContext.copy(trackingConsent = TrackingConsent.NOT_GRANTED)

        // When
        testedScope.handleEvent(event, notGranted, mockEventWriteScope, mockWriter)

        // Then
        verify(withheldEvents).dropHeld(testedScope.sessionId)
        verify(
            mockChildScope
        ).handleEvent(eq(event), eq(notGranted), eq(mockEventWriteScope), isA<NoOpDataWriter<Any>>())
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
    }

    @Test
    fun `M become a collected session W handleEvent { the session reported its error }`() {
        // Given
        val withheldEvents = startWithheldSession()
        val sessionId = testedScope.sessionId
        whenever(withheldEvents.isReleased(sessionId)) doReturn true
        val event = forge.startViewEvent()

        // When
        testedScope.handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(testedScope.sampledForError).isTrue
        assertThat(testedScope.effectiveSampleRate).isEqualTo(0f)
        verify(mockChildScope).handleEvent(event, fakeDatadogContext, mockEventWriteScope, mockWriter)
    }

    @Test
    fun `M release at once and keep the session W handleEvent(SetForcedSession) { withheld session }`() {
        // Given
        val withheldEvents = startWithheldSession()
        val sessionId = testedScope.sessionId

        // When
        testedScope.handleEvent(RumRawEvent.SetForcedSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        verify(withheldEvents).forceRelease(sessionId, mockEventBatchWriter)
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(testedScope.effectiveSampleRate).isEqualTo(0f)
    }

    @Test
    fun `M end the withheld session W handleEvent { session expires }`() {
        // Given
        val withheldEvents = startWithheldSession()
        val sessionId = testedScope.sessionId
        advanceTimeByMs(TEST_INACTIVITY_MS + 1)

        // When
        testedScope.handleEvent(
            RumRawEvent.KeepAlive(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        verify(withheldEvents).endSession(sessionId, mockEventBatchWriter)
    }

    @Test
    fun `M end the withheld session W handleEvent { session renewed }`() {
        // Given
        val withheldEvents = startWithheldSession()
        val sessionId = testedScope.sessionId
        advanceTimeByMs(TEST_MAX_DURATION_MS + 1)

        // When
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isNotEqualTo(sessionId)
        verify(withheldEvents).endSession(sessionId, mockEventBatchWriter)
        verify(withheldEvents).startWithholding(testedScope.sessionId, mockEventBatchWriter)
    }

    @Test
    fun `M end the withheld session W handleEvent(StopSession)`() {
        // Given
        val withheldEvents = startWithheldSession()
        val sessionId = testedScope.sessionId

        // When
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        verify(withheldEvents).endSession(sessionId, mockEventBatchWriter)
    }

    @Test
    fun `M keep the session W handleEvent(ResetSession) { zero rate with the switch on }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(20f, 1, sessionOnError = true)
        val withheldEvents = mock<WithheldEventWriter>()
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.GRANTED)
        initializeTestedScope(
            sampleRate = 100f,
            remoteConfig = remoteConfig,
            withheldEvents = withheldEvents,
            sessionOnError = false
        )
        // a session that lost a draw at 20 with the switch on
        do {
            testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        } while (testedScope.sessionState != RumSessionScope.State.WITHHELD)
        val sessionId = testedScope.sessionId

        // When
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(0f, 2, sessionOnError = true)
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
    }

    @Test
    fun `M keep the session W handleEvent(ResetSession) { withheld session, the console rate leaves zero }`() {
        // Given - a collected session is never redrawn under a new rate, and a withheld one is collected
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(0f, 1, sessionOnError = true)
        val withheldEvents = startWithheldSession(remoteConfig = remoteConfig)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
        val sessionId = testedScope.sessionId

        // When
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(100f, 2, sessionOnError = true)
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
        verify(withheldEvents, never()).endSession(any(), any())
    }

    @Test
    fun `M expire a stopped session W handleEvent { inactivity after StopSession, no on-error switch }`() {
        // Given
        initializeTestedScope(100f)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val sessionId = testedScope.sessionId
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        advanceTimeByMs(TEST_INACTIVITY_MS)

        // When
        testedScope.handleEvent(
            RumRawEvent.KeepAlive(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then - like upstream: what the stopped session still drains is not written
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
    }

    @Test
    fun `M announce a stopped session to Session Replay W handleEvent { after StopSession, on-error unused }`() {
        // Given - like upstream for an application that never used on-error capture
        val withheldEvents = mock<WithheldEventWriter>()
        initializeTestedScope(100f, withheldEvents = withheldEvents)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        Mockito.clearInvocations(mockSessionReplayFeatureScope)

        // When
        testedScope.handleEvent(
            RumRawEvent.KeepAlive(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then - and the writer's lock is never taken for it
        verify(mockSessionReplayFeatureScope).sendEvent(any())
        verify(withheldEvents, never()).isReplayReleased(any())
    }

    @Test
    fun `M renew a stopped session W handleEvent { max duration after StopSession, on-error unused }`() {
        // Given - like upstream for an application that never used on-error capture
        initializeTestedScope(100f, withheldEvents = mock())
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val sessionId = testedScope.sessionId
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // When - interactions keep it from expiring until it reaches its maximum duration
        repeat((TEST_MAX_DURATION_MS / (TEST_INACTIVITY_MS / 2)).toInt() + 1) {
            advanceTimeByMs(TEST_INACTIVITY_MS / 2)
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        }

        // Then
        assertThat(testedScope.sessionId).isNotEqualTo(sessionId)
    }

    @Test
    fun `M expire a stopped session W handleEvent { max duration after StopSession, on-error switch }`() {
        // Given - the switch is on, but this session was sampled normally and has nothing to settle
        val withheldEvents = mock<WithheldEventWriter>()
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.GRANTED)
        initializeTestedScope(sampleRate = 100f, withheldEvents = withheldEvents, sessionOnError = true)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val sessionId = testedScope.sessionId
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // When - interactions prevent inactivity while the stopped session reaches its maximum duration
        repeat((TEST_MAX_DURATION_MS / (TEST_INACTIVITY_MS / 2)).toInt() + 1) {
            advanceTimeByMs(TEST_INACTIVITY_MS / 2)
            testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        }

        // Then - it must not steal the running session's buffer or keep writing past its own lifetime
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        verify(withheldEvents, never()).startWithholding(any(), any())
    }

    @Test
    fun `M not announce a stopped session to Session Replay W handleEvent { after StopSession }`() {
        // Given - the stopped session keeps draining its views while the next session runs
        initializeTestedScope(100f, withheldEvents = mock { on { mayHaveSessionToSettle() } doReturn true })
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        Mockito.clearInvocations(mockSessionReplayFeatureScope)

        // When
        testedScope.handleEvent(
            RumRawEvent.KeepAlive(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        verify(mockSessionReplayFeatureScope, never()).sendEvent(any())
    }

    @Test
    fun `M end the watched session W handleEvent { session renewed }`() {
        // Given
        val withheldEvents = mock<WithheldEventWriter>()
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.GRANTED)
        initializeTestedScope(sampleRate = 100f, withheldEvents = withheldEvents, sessionReplayOnError = true)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val sessionId = testedScope.sessionId
        advanceTimeByMs(TEST_MAX_DURATION_MS + 1)

        // When
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isNotEqualTo(sessionId)
        verify(withheldEvents).endSession(sessionId, mockEventBatchWriter)
    }

    @Test
    fun `M not draw a new session W handleEvent { stopped session, switch on but no session withheld yet }`() {
        // Given - every session is sampled in, so none has engaged the writer
        val withheldEvents = mock<WithheldEventWriter>()
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.GRANTED)
        initializeTestedScope(sampleRate = 100f, withheldEvents = withheldEvents, sessionOnError = true)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val sessionId = testedScope.sessionId
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        Mockito.clearInvocations(mockSessionListener)
        advanceTimeByMs(TEST_INACTIVITY_MS + 1)

        // When - the interaction that builds the next session reaches the stopped one too
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        verify(mockSessionListener, never()).onSessionStarted(any(), any())
    }

    @Test
    fun `M not draw a new session W handleEvent { stopped session, interaction after inactivity }`() {
        // Given - the stopped session still sees the interactions of the one that replaced it
        val withheldEvents = startWithheldSession()
        val sessionId = testedScope.sessionId
        testedScope.handleEvent(RumRawEvent.StopSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)
        Mockito.clearInvocations(withheldEvents, mockSessionListener)
        advanceTimeByMs(TEST_INACTIVITY_MS + 1)

        // When
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then - and keeps its own state for what it still drains
        assertThat(testedScope.sessionId).isEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
        verify(withheldEvents, never()).startWithholding(any(), any())
        verify(mockSessionListener, never()).onSessionStarted(any(), any())
    }

    @Test
    fun `M end the session W handleEvent(ResetSession) { zero rate with the switch off }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(0f, 1, sessionOnError = true)
        val withheldEvents = startWithheldSession(remoteConfig = remoteConfig)
        val sessionId = testedScope.sessionId

        // When
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(0f, 2, sessionOnError = false)
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isNotEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
        verify(withheldEvents).endSession(sessionId, mockEventBatchWriter)
    }

    @Test
    fun `M end a fully collected session W handleEvent(ResetSession) { zero rate with the switch on }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(100f, 1, sessionOnError = true)
        startWithheldSession(remoteConfig = remoteConfig)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        val sessionId = testedScope.sessionId

        // When
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(0f, 2, sessionOnError = true)
        testedScope.handleEvent(RumRawEvent.ResetSession(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        assertThat(testedScope.sessionId).isNotEqualTo(sessionId)
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.WITHHELD)
    }

    @Test
    fun `M watch a collected session and tell Session Replay W draw { replay switch on }`() {
        // Given
        val withheldEvents = mock<WithheldEventWriter> { on { mayHaveSessionToSettle() } doReturn true }
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.GRANTED)
        initializeTestedScope(sampleRate = 100f, withheldEvents = withheldEvents, sessionReplayOnError = true)

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        whenever(withheldEvents.isReplayReleased(testedScope.sessionId)) doReturn true
        testedScope.handleEvent(forge.startViewEvent(), fakeDatadogContext, mockEventWriteScope, mockWriter)

        // Then
        verify(withheldEvents).watchForError(testedScope.sessionId, mockEventBatchWriter)
        val captor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, atLeastOnce()).sendEvent(captor.capture())
        val first = captor.firstValue as Map<*, *>
        val last = captor.lastValue as Map<*, *>
        assertThat(first[RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY]).isEqualTo(true)
        assertThat(first[RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY]).isEqualTo(false)
        assertThat(first[RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY]).isEqualTo(false)
        assertThat(last[RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE_KEY]).isEqualTo(true)
    }

    @Test
    fun `M tell Session Replay the events are withheld W draw { rate missed, sessionOnError on }`() {
        // When
        startWithheldSession()

        // Then
        val captor = argumentCaptor<Any>()
        verify(mockSessionReplayFeatureScope, atLeastOnce()).sendEvent(captor.capture())
        val last = captor.lastValue as Map<*, *>
        assertThat(last[RumSessionScope.RUM_KEEP_SESSION_BUS_MESSAGE_KEY]).isEqualTo(false)
        assertThat(last[RumSessionScope.RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY]).isEqualTo(true)
        assertThat(last[RumSessionScope.RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY]).isEqualTo(false)
    }

    // endregion

    // region beforeSampling

    @Test
    fun `M draw with the hook's rate W handleEvent { beforeSampling overrides }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(1f)
        initializeTestedScope(sampleRate = 100f, remoteConfig = remoteConfig, beforeSampling = { 100f })

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        assertThat(testedScope.effectiveSampleRate).isEqualTo(100f)
    }

    @Test
    fun `M see the console's rate W handleEvent { beforeSampling reads its context }`() {
        // Given
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(42f, custom = """{"vip":["a"]}""")
        var seen: BeforeSamplingContext? = null
        initializeTestedScope(
            sampleRate = 100f,
            remoteConfig = remoteConfig,
            beforeSampling = {
                seen = it
                null
            }
        )

        // When
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        // Then
        // The hook is consulted AFTER the console, so what it sees is the rate that would apply.
        assertThat(seen?.sessionSampleRate).isEqualTo(42f)
        assertThat(seen?.custom).isEqualTo(mapOf("vip" to listOf("a")))
    }

    @Test
    fun `M keep the incoming rate W handleEvent { beforeSampling returns nothing }`() {
        initializeTestedScope(sampleRate = 30f, beforeSampling = { null })

        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        assertThat(testedScope.effectiveSampleRate).isEqualTo(30f)
    }

    @Test
    fun `M keep the incoming rate W handleEvent { beforeSampling returns an impossible rate }`() {
        initializeTestedScope(sampleRate = 30f, beforeSampling = { 150f })

        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        assertThat(testedScope.effectiveSampleRate).isEqualTo(30f)
    }

    @Test
    fun `M keep collecting W handleEvent { beforeSampling throws }`() {
        // A mistake in the host application must never take a customer's collection down with it.
        initializeTestedScope(sampleRate = 30f, beforeSampling = { throw IllegalStateException("boom") })

        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        assertThat(testedScope.effectiveSampleRate).isEqualTo(30f)
    }

    // endregion

    /** The marker key of the last marker this scope wrote to the slot of the last view. */
    private fun lastMarkerKey(): String {
        val captor = argumentCaptor<ByteArray>()
        verify(mockSdkCore, atLeastOnce()).writeLastViewEvent(captor.capture())
        return JsonParser.parseString(String(captor.lastValue, Charsets.UTF_8)).asJsonObject.keySet().single()
    }

    private fun initializeTestedScope(
        sampleRate: Float = 100f,
        withMockChildScope: Boolean = true,
        backgroundTrackingEnabled: Boolean? = null,
        remoteConfig: RemoteConfigStore? = null,
        onSessionDrawn: () -> Unit = {},
        beforeSampling: BeforeSamplingCallback? = null,
        withheldEvents: WithheldEventWriter? = null,
        sessionOnError: Boolean = false,
        sessionReplayOnError: Boolean = false
    ) {
        testedScope = RumSessionScope(
            parentScope = mockParentScope,
            sdkCore = mockSdkCore,
            sessionEndedMetricDispatcher = mockSessionEndedMetricDispatcher,
            sampleRate = sampleRate,
            backgroundTrackingEnabled = backgroundTrackingEnabled ?: fakeBackgroundTrackingEnabled,
            trackFrustrations = fakeTrackFrustrations,
            viewChangedListener = mockViewChangedListener,
            firstPartyHostHeaderTypeResolver = mockResolver,
            cpuVitalMonitor = mockCpuVitalMonitor,
            memoryVitalMonitor = mockMemoryVitalMonitor,
            frameRateVitalMonitor = mockFrameRateVitalMonitor,
            sessionListener = mockSessionListener,
            applicationDisplayed = false,
            networkSettledResourceIdentifier = mockNetworkSettledResourceIdentifier,
            lastInteractionIdentifier = mockLastInteractionIdentifier,
            slowFramesListener = mockSlowFramesListener,
            sessionInactivityNanos = TEST_INACTIVITY_NS,
            sessionMaxDurationNanos = TEST_MAX_DURATION_NS,
            rumSessionTypeOverride = fakeRumSessionType,
            accessibilitySnapshotManager = mockAccessibilitySnapshotManager,
            batteryInfoProvider = mockBatteryInfoProvider,
            displayInfoProvider = mockDisplayInfoProvider,
            rumSessionScopeStartupManagerFactory = { mockRumSessionScopeStartupManager },
            insightsCollector = mockInsightsCollector,
            remoteConfig = remoteConfig,
            onSessionDrawn = onSessionDrawn,
            beforeSampling = beforeSampling,
            withheldEvents = withheldEvents,
            sessionOnError = sessionOnError,
            sessionReplayOnError = sessionReplayOnError
        )

        if (withMockChildScope) {
            testedScope.childScope = mockChildScope
        }
    }

    // endregion

    companion object {

        private const val TEST_SLEEP_MS = 50L
        private const val TEST_INACTIVITY_MS = TEST_SLEEP_MS * 3
        private const val TRACKED_MARKER_KEY = "fc_tracked_session"
        private const val UNTRACKED_MARKER_KEY = "fc_untracked_session"
        private const val TEST_MAX_DURATION_MS = TEST_SLEEP_MS * 10

        private val TEST_INACTIVITY_NS = TimeUnit.MILLISECONDS.toNanos(TEST_INACTIVITY_MS)
        private val TEST_MAX_DURATION_NS = TimeUnit.MILLISECONDS.toNanos(TEST_MAX_DURATION_MS)

        @JvmStatic
        fun testScenarios(): List<RumStartupScenario> {
            val forge = Forge().apply {
                Configurator().configure(this)
            }

            val weakActivity = WeakReference(Mockito.mock<Activity>())

            return forge.testRumStartupScenarios(weakActivity)
        }
    }

    @Test
    fun `M revive an expired session as tracked W handleEvent(SetForcedSession) { idle past the limit }`() {
        // Forcing is the host's deliberate act, so it counts as activity: the session it starts
        // must survive the next event instead of expiring on the spot for want of an interaction.
        initializeTestedScope(0f)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val initial = testedScope.sessionId
        advanceTimeByMs(TEST_INACTIVITY_MS + 1)

        testedScope.handleEvent(
            RumRawEvent.SetForcedSession(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(testedScope.sessionId).isNotEqualTo(initial)
        val forced = testedScope.sessionId

        advanceTimeByMs(1)
        testedScope.handleEvent(
            RumRawEvent.KeepAlive(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(testedScope.sessionId).isEqualTo(forced)
    }

    @Test
    fun `M draw the session again W handleEvent(ResetSession) { the console rate leaves zero }`() {
        // The zero-crossing path end to end at the session: a session drawn under a console rate
        // of zero is not collected; when the console switches collection on, the reset the
        // controller asks for draws a new session under the new rate and reports that version.
        val remoteConfig = mock<RemoteConfigStore>()
        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(0f, 1)
        initializeTestedScope(100f, remoteConfig = remoteConfig)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.NOT_TRACKED)
        val initial = testedScope.sessionId

        whenever(remoteConfig.snapshot()) doReturn RemoteConfigValues(100f, 2)
        advanceTimeByMs(1)
        testedScope.handleEvent(
            RumRawEvent.ResetSession(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )

        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(testedScope.sessionId).isNotEqualTo(initial)
        assertThat(testedScope.effectiveSampleRate).isEqualTo(100f)
        assertThat(testedScope.drawnConfiguration).isEqualTo(DrawnConfiguration(version = 2))
    }

    @Test
    fun `M idle reset must not announce an immediately expired session W configuration changes`() {
        initializeTestedScope(100f)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val initial = testedScope.sessionId
        org.mockito.kotlin.clearInvocations(mockSessionListener)
        advanceTimeByMs(TEST_INACTIVITY_MS + 1)
        testedScope.handleEvent(
            RumRawEvent.ResetSession(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.EXPIRED)
        verifyNoInteractions(mockSessionListener)
        assertThat(testedScope.sessionId).isEqualTo(initial)
    }

    @Test
    fun `M active reset still renews as negative control W configuration changes`() {
        initializeTestedScope(100f)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        val initial = testedScope.sessionId
        advanceTimeByMs(1)
        testedScope.handleEvent(
            RumRawEvent.ResetSession(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
        assertThat(testedScope.sessionId).isNotEqualTo(initial)
    }

    @Test
    fun `M not create a session W remote reset before any activity`() {
        var draws = 0
        initializeTestedScope(onSessionDrawn = { draws++ })
        testedScope.handleEvent(
            RumRawEvent.ResetSession(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.sessionId).isEqualTo(RumContext.NULL_UUID)
        assertThat(draws).isZero()
        verifyNoInteractions(mockSessionListener)
    }

    @Test
    fun `M preserve maximum duration renewal W remote reset at the duration limit`() {
        initializeTestedScope(100f)
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        repeat(4) {
            advanceTimeByMs(100)
            testedScope.handleEvent(
                RumRawEvent.SdkInit(true, currentFakeTime()),
                fakeDatadogContext,
                mockEventWriteScope,
                mockWriter
            )
        }
        org.mockito.kotlin.clearInvocations(mockSessionListener)
        advanceTimeByMs(100)
        testedScope.handleEvent(
            RumRawEvent.ResetSession(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.getRumContext().sessionStartReason).isEqualTo(RumSessionScope.StartReason.MAX_DURATION)
        verify(mockSessionListener).onSessionStarted(testedScope.sessionId, false)
    }

    @Test
    fun `M use one expiry decision W the sampling callback crosses the inactivity limit`() {
        var advanceDuringDraw = false
        initializeTestedScope(100f, beforeSampling = {
            if (advanceDuringDraw) advanceTimeByMs(2)
            null
        })
        testedScope.handleEvent(
            RumRawEvent.SdkInit(true, currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        advanceTimeByMs(TEST_INACTIVITY_MS - 1)
        advanceDuringDraw = true
        testedScope.handleEvent(
            RumRawEvent.ResetSession(currentFakeTime()),
            fakeDatadogContext,
            mockEventWriteScope,
            mockWriter
        )
        assertThat(testedScope.sessionState).isEqualTo(RumSessionScope.State.TRACKED)
    }
}
