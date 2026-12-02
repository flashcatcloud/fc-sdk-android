/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import com.datadog.android.api.InternalLogger
import com.datadog.android.api.context.DatadogContext
import com.datadog.android.api.context.UserInfo
import com.datadog.android.api.feature.EventWriteScope
import com.datadog.android.api.feature.Feature
import com.datadog.android.api.feature.FeatureContextUpdateReceiver
import com.datadog.android.api.feature.FeatureScope
import com.datadog.android.api.storage.EventBatchWriter
import com.datadog.android.api.storage.NoOpDataWriter
import com.datadog.android.core.InternalSdkCore
import com.datadog.android.core.feature.event.JvmCrash
import com.datadog.android.core.feature.event.ThreadDump
import com.datadog.android.event.EventMapper
import com.datadog.android.event.MapperSerializer
import com.datadog.android.event.NoOpEventMapper
import com.datadog.android.internal.flags.RumFlagEvaluationMessage
import com.datadog.android.internal.system.BuildSdkVersionProvider
import com.datadog.android.internal.telemetry.InternalTelemetryEvent
import com.datadog.android.privacy.TrackingConsent
import com.datadog.android.rum.GlobalRumMonitor
import com.datadog.android.rum.RumErrorSource
import com.datadog.android.rum.assertj.RumFeatureAssert
import com.datadog.android.rum.configuration.VitalsUpdateFrequency
import com.datadog.android.rum.internal.RumFeature.Companion.SLOW_FRAMES_MONITORING_DISABLED_MESSAGE
import com.datadog.android.rum.internal.RumFeature.Companion.SLOW_FRAMES_MONITORING_ENABLED_MESSAGE
import com.datadog.android.rum.internal.crash.CrashBeacon
import com.datadog.android.rum.internal.domain.InfoProvider
import com.datadog.android.rum.internal.domain.RumContext
import com.datadog.android.rum.internal.domain.RumDataWriter
import com.datadog.android.rum.internal.domain.WithheldEventWriter
import com.datadog.android.rum.internal.domain.accessibility.DefaultAccessibilityReader
import com.datadog.android.rum.internal.domain.accessibility.DefaultAccessibilitySnapshotManager
import com.datadog.android.rum.internal.domain.accessibility.NoOpAccessibilityReader
import com.datadog.android.rum.internal.domain.accessibility.NoOpAccessibilitySnapshotManager
import com.datadog.android.rum.internal.domain.battery.DefaultBatteryInfoProvider
import com.datadog.android.rum.internal.domain.display.DefaultDisplayInfoProvider
import com.datadog.android.rum.internal.domain.event.RumEventMapper
import com.datadog.android.rum.internal.domain.scope.RumSessionScope
import com.datadog.android.rum.internal.metric.slowframes.SlowFramesListener
import com.datadog.android.rum.internal.monitor.AdvancedRumMonitor
import com.datadog.android.rum.internal.monitor.NoOpAdvancedRumMonitor
import com.datadog.android.rum.internal.remoteconfig.ProcessForegroundCallback
import com.datadog.android.rum.internal.remoteconfig.RemoteConfigStore
import com.datadog.android.rum.internal.remoteconfig.RemoteConfigValues
import com.datadog.android.rum.internal.thread.NoOpScheduledExecutorService
import com.datadog.android.rum.internal.tracking.NoOpInteractionPredicate
import com.datadog.android.rum.internal.tracking.NoOpUserActionTrackingStrategy
import com.datadog.android.rum.internal.tracking.UserActionTrackingStrategy
import com.datadog.android.rum.internal.vitals.AggregatingVitalMonitor
import com.datadog.android.rum.internal.vitals.CpuUsageMonitor
import com.datadog.android.rum.internal.vitals.FPSVitalListener
import com.datadog.android.rum.internal.vitals.FrameStateListener
import com.datadog.android.rum.internal.vitals.FrameStatesAggregator
import com.datadog.android.rum.internal.vitals.NoOpVitalMonitor
import com.datadog.android.rum.internal.vitals.VitalReaderRunnable
import com.datadog.android.rum.model.ErrorEvent
import com.datadog.android.rum.tracking.InteractionPredicate
import com.datadog.android.rum.tracking.NoOpTrackingStrategy
import com.datadog.android.rum.tracking.NoOpViewTrackingStrategy
import com.datadog.android.rum.tracking.TrackingStrategy
import com.datadog.android.rum.tracking.ViewAttributesProvider
import com.datadog.android.rum.tracking.ViewTrackingStrategy
import com.datadog.android.rum.utils.config.ApplicationContextTestConfiguration
import com.datadog.android.rum.utils.config.MainLooperTestConfiguration
import com.datadog.android.rum.utils.forge.Configurator
import com.datadog.android.rum.utils.verifyLog
import com.datadog.tools.unit.annotations.TestConfigurationsProvider
import com.datadog.tools.unit.extensions.TestConfigurationExtension
import com.datadog.tools.unit.extensions.config.TestConfiguration
import com.datadog.tools.unit.forge.aThrowable
import com.datadog.tools.unit.forge.anException
import com.datadog.tools.unit.forge.exhaustiveAttributes
import com.datadog.tools.unit.getFieldValue
import com.google.gson.JsonObject
import fr.xgouchet.elmyr.Forge
import fr.xgouchet.elmyr.annotation.Forgery
import fr.xgouchet.elmyr.annotation.IntForgery
import fr.xgouchet.elmyr.annotation.LongForgery
import fr.xgouchet.elmyr.annotation.StringForgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.Extensions
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import org.mockito.quality.Strictness
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.Predicate

@Extensions(
    ExtendWith(MockitoExtension::class),
    ExtendWith(ForgeExtension::class),
    ExtendWith(TestConfigurationExtension::class)
)
@MockitoSettings(strictness = Strictness.LENIENT)
@ForgeConfiguration(Configurator::class)
internal class RumFeatureTest {

    private lateinit var testedFeature: RumFeature

    @Forgery
    lateinit var fakeApplicationId: UUID

    @Forgery
    lateinit var fakeConfiguration: RumFeature.Configuration

    @Mock
    lateinit var mockSdkCore: InternalSdkCore

    @Mock
    lateinit var mockRumMonitor: AdvancedRumMonitor

    @Mock
    lateinit var mockInternalLogger: InternalLogger

    @Mock
    lateinit var mockLateCrashReporter: LateCrashReporter

    @Mock
    lateinit var mockScheduledExecutorService: ScheduledExecutorService

    @BeforeEach
    fun `set up`() {
        whenever(mockSdkCore.internalLogger) doReturn mockInternalLogger
        whenever(mockSdkCore.timeProvider) doReturn mock()
        whenever(mockSdkCore.createScheduledExecutorService(any())) doReturn mockScheduledExecutorService

        val mockContentResolver = mock<ContentResolver>()
        whenever(appContext.mockInstance.contentResolver) doReturn mockContentResolver
        doNothing().whenever(appContext.mockInstance).registerComponentCallbacks(any())
        doNothing().whenever(appContext.mockInstance).unregisterComponentCallbacks(any())

        val mockResources = mock<Resources>()
        whenever(appContext.mockInstance.resources) doReturn mockResources
        whenever(mockResources.configuration) doReturn mock()

        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        GlobalRumMonitor.registerIfAbsent(mockRumMonitor, mockSdkCore)
    }

    @AfterEach
    fun `tear down`() {
        GlobalRumMonitor.clear()
    }

    @Test
    fun `M initialize persistence strategy W initialize()`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.dataWriter)
            .isInstanceOf(RumDataWriter::class.java)
    }

    @Test
    fun `M allow 24h storage W init()`() {
        // When
        val config = testedFeature.storageConfiguration

        // Then
        assertThat(config.oldBatchThreshold).isEqualTo(24L * 60L * 60L * 1000L)
    }

    @Test
    fun `M store sample rate W initialize()`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.sampleRate).isEqualTo(fakeConfiguration.sampleRate)
    }

    @ParameterizedTest
    @EnumSource(VitalsUpdateFrequency::class, names = ["NEVER"], mode = EnumSource.Mode.EXCLUDE)
    fun `M log slow frames disabled message W initialize() {slowFramesConfiguration is null}`(
        fakeFrequency: VitalsUpdateFrequency
    ) {
        // Given
        val configurationWithSlowFramesDisabled = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = fakeFrequency,
            slowFramesConfiguration = null

        )

        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            configurationWithSlowFramesDisabled,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        verifySlowFramesListenerLogMessage(SLOW_FRAMES_MONITORING_DISABLED_MESSAGE)
    }

    @ParameterizedTest
    @EnumSource(VitalsUpdateFrequency::class)
    fun `M have SlowFramesListener W initialize() {slowFramesConfiguration is not null}`(
        fakeFrequency: VitalsUpdateFrequency
    ) {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = fakeFrequency
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        verifyFrameStateAggregatorInitialized(anyMatchPredicate = { it is SlowFramesListener })
    }

    @ParameterizedTest
    @EnumSource(VitalsUpdateFrequency::class, names = ["NEVER"], mode = EnumSource.Mode.EXCLUDE)
    fun `M not have SlowFramesListener W initialize() {frequency != NEVER slowFrameConfiguration = null}`(
        fakeFrequency: VitalsUpdateFrequency
    ) {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = fakeFrequency,
            slowFramesConfiguration = null
        )

        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        verifyFrameStateAggregatorInitialized(noneMatchPredicate = { it is SlowFramesListener })
    }

    @ParameterizedTest
    @EnumSource(VitalsUpdateFrequency::class, names = ["NEVER"], mode = EnumSource.Mode.EXCLUDE)
    fun `M have FPSVitalListener W initialize { frequency != NEVER, slowFrameConfiguration = null }`(
        fakeFrequency: VitalsUpdateFrequency
    ) {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = fakeFrequency,
            slowFramesConfiguration = null
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.configuration.slowFramesConfiguration).isNull()
        assertThat(testedFeature.configuration.vitalsMonitorUpdateFrequency).isNotEqualTo(VitalsUpdateFrequency.NEVER)
        verifyFrameStateAggregatorInitialized(
            anyMatchPredicate = { it is FPSVitalListener }
        )
    }

    @Test
    fun `M frameStatesAggregator = null W initialize { frequency = NEVER, slowFrameConfiguration = null }`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = VitalsUpdateFrequency.NEVER,
            slowFramesConfiguration = null
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.frameStatesAggregator).isNull()
    }

    @Test
    fun `M frameStatesAggregator != null W initialize { frequency = AVERAGE }`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = VitalsUpdateFrequency.AVERAGE
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.frameStatesAggregator).isNotNull()
    }

    @Test
    fun `M frameStatesAggregator == null W initialize { frequency = AVERAGE, disableJankStats = true }`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = VitalsUpdateFrequency.AVERAGE,
            disableJankStats = true
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.frameStatesAggregator).isNull()
    }

    @Test
    fun `M set sample rate to 100 W initialize() {developer mode enabled}`() {
        // Given
        whenever(mockSdkCore.isDeveloperModeEnabled) doReturn true

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.sampleRate).isEqualTo(RumFeature.ALL_IN_SAMPLE_RATE)
        mockSdkCore.internalLogger.verifyLog(
            InternalLogger.Level.INFO,
            InternalLogger.Target.USER,
            RumFeature.DEVELOPER_MODE_SAMPLE_RATE_CHANGED_MESSAGE,
            mode = atLeastOnce()
        )
    }

    @Test
    fun `M store telemetry sample rate W initialize()`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.telemetrySampleRate)
            .isEqualTo(fakeConfiguration.telemetrySampleRate)
    }

    @Test
    fun `M store background tracking W initialize()`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.backgroundEventTracking)
            .isEqualTo(fakeConfiguration.backgroundEventTracking)
    }

    @Test
    fun `M store and register viewTrackingStrategy W initialize()`(
        @Forgery fakeApplicationId: UUID
    ) {
        // Given
        val mockViewTrackingStrategy = mock<ViewTrackingStrategy>()
        fakeConfiguration =
            fakeConfiguration.copy(viewTrackingStrategy = mockViewTrackingStrategy)
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.viewTrackingStrategy).isEqualTo(mockViewTrackingStrategy)
        verify(mockViewTrackingStrategy).register(mockSdkCore, appContext.mockInstance)
    }

    @Test
    fun `M set the NoOpUserActionTrackingStrategy W initialize() {userActionTracking = false}`() {
        // Given
        fakeConfiguration =
            fakeConfiguration.copy(userActionTracking = false)
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        RumFeatureAssert.assertThat(testedFeature)
            .hasNoOpUserActionTrackingStrategy()
    }

    @Test
    fun `M bundle the custom attributes providers W initialize()`(
        @IntForgery(0, 10) attributesCount: Int
    ) {
        // Given
        val mockProviders = Array<ViewAttributesProvider>(attributesCount) {
            mock()
        }
        fakeConfiguration = fakeConfiguration.copy(
            userActionTracking = true,
            touchTargetExtraAttributesProviders = mockProviders.toList()
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        RumFeatureAssert.assertThat(testedFeature)
            .hasUserActionTrackingStrategyLegacy()
            .hasActionTargetAttributeProviders(mockProviders)
    }

    @Test
    fun `M bundle only the default providers W initialize { providers not provided }`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            userActionTracking = true
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        RumFeatureAssert.assertThat(testedFeature)
            .hasUserActionTrackingStrategyLegacy()
            .hasDefaultActionTargetAttributeProviders()
    }

    @Test
    fun `M use the custom predicate W initialize()`() {
        // Given
        val mockInteractionPredicate: InteractionPredicate = mock()
        fakeConfiguration = fakeConfiguration.copy(
            userActionTracking = true,
            interactionPredicate = mockInteractionPredicate
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        RumFeatureAssert.assertThat(testedFeature)
            .hasUserActionTrackingStrategyLegacy()
            .hasInteractionPredicate(mockInteractionPredicate)
    }

    @Test
    fun `M use the NoOpInteractionPredicate W initialize() { predicate not provided }`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            userActionTracking = true,
            interactionPredicate = NoOpInteractionPredicate()
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        RumFeatureAssert.assertThat(testedFeature)
            .hasUserActionTrackingStrategyLegacy()
            .hasInteractionPredicateOfType(NoOpInteractionPredicate::class.java)
    }

    @Test
    fun `M build config with gestures enabled W initialize() {Android Q}`(
        @IntForgery(0, 10) attributesCount: Int
    ) {
        // Given
        val mockProviders = Array<ViewAttributesProvider>(attributesCount) {
            mock()
        }
        fakeConfiguration = fakeConfiguration.copy(
            userActionTracking = true,
            touchTargetExtraAttributesProviders = mockProviders.toList()
        )
        val mockBuildSdkVersionProvider = mock<BuildSdkVersionProvider>()
        whenever(mockBuildSdkVersionProvider.isAtLeastQ) doReturn true

        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter },
            mockBuildSdkVersionProvider
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        RumFeatureAssert.assertThat(testedFeature)
            .hasUserActionTrackingStrategyApi29()
            .hasActionTargetAttributeProviders(mockProviders)
    }

    @Test
    fun `M store longTaskTrackingStrategy W initialize()`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.longTaskTrackingStrategy)
            .isEqualTo(fakeConfiguration.longTaskTrackingStrategy)
        verify(fakeConfiguration.longTaskTrackingStrategy!!)
            .register(mockSdkCore, appContext.mockInstance)
    }

    @Test
    fun `M use noop viewTrackingStrategy W initialize()`() {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(viewTrackingStrategy = null),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.viewTrackingStrategy)
            .isInstanceOf(NoOpViewTrackingStrategy::class.java)
    }

    @Test
    fun `M use noop userActionTrackingStrategy W initialize()`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(userActionTracking = false)
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.actionTrackingStrategy)
            .isInstanceOf(NoOpUserActionTrackingStrategy::class.java)
    }

    @Test
    fun `M use noop longTaskTrackingStrategy W initialize()`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(longTaskTrackingStrategy = null)
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.longTaskTrackingStrategy)
            .isInstanceOf(NoOpTrackingStrategy::class.java)
    }

    @Test
    fun `M store eventMapper W initialize()`() {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.dataWriter).isInstanceOf(RumDataWriter::class.java)
        val serializer = (testedFeature.dataWriter as RumDataWriter).eventSerializer
        assertThat(serializer).isInstanceOf(MapperSerializer::class.java)
        val eventMapper = (serializer as MapperSerializer)
            .getFieldValue<EventMapper<*>, MapperSerializer<*>>("eventMapper")
        assertThat(eventMapper).isInstanceOf(RumEventMapper::class.java)
        val rumEventMapper = eventMapper as RumEventMapper
        assertThat(rumEventMapper.actionEventMapper)
            .isSameAs(fakeConfiguration.actionEventMapper)
        assertThat(rumEventMapper.errorEventMapper)
            .isSameAs(fakeConfiguration.errorEventMapper)
        assertThat(rumEventMapper.resourceEventMapper)
            .isSameAs(fakeConfiguration.resourceEventMapper)
        assertThat(rumEventMapper.viewEventMapper)
            .isSameAs(fakeConfiguration.viewEventMapper)
        assertThat(rumEventMapper.longTaskEventMapper)
            .isSameAs(fakeConfiguration.longTaskEventMapper)
        assertThat(rumEventMapper.telemetryConfigurationMapper)
            .isSameAs(fakeConfiguration.telemetryConfigurationMapper)
    }

    @ParameterizedTest
    @EnumSource(VitalsUpdateFrequency::class, names = ["NEVER"], mode = EnumSource.Mode.EXCLUDE)
    fun `M setup vital monitors W initialize { frequency != NEVER }`(
        fakeFrequency: VitalsUpdateFrequency,
        forge: Forge
    ) {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = fakeFrequency,
            slowFramesConfiguration = forge.aNullable { getForgery() }
        )

        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.cpuVitalMonitor)
            .isInstanceOf(CpuUsageMonitor::class.java)
        assertThat(testedFeature.memoryVitalMonitor)
            .isInstanceOf(AggregatingVitalMonitor::class.java)
        assertThat(testedFeature.frameRateVitalMonitor)
            .isInstanceOf(AggregatingVitalMonitor::class.java)
        assertThat(testedFeature.frameStatesAggregator)
            .isInstanceOf(FrameStatesAggregator::class.java)
        verifyFrameStateAggregatorInitialized(
            anyMatchPredicate = { it is FPSVitalListener }
        )
        argumentCaptor<FeatureContextUpdateReceiver> {
            verify(mockSdkCore, times(2))
                .setContextUpdateReceiver(capture())
            assertThat(testedFeature.rumContextUpdateReceivers).hasSize(allValues.size)
            assertThat(testedFeature.rumContextUpdateReceivers).isEqualTo(allValues.toSet())
        }
    }

    @Test
    fun `M not initialize the vital monitors W initialize { frequency = NEVER }`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = VitalsUpdateFrequency.NEVER
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.cpuVitalMonitor)
            .isInstanceOf(NoOpVitalMonitor::class.java)
        assertThat(testedFeature.memoryVitalMonitor)
            .isInstanceOf(NoOpVitalMonitor::class.java)
        assertThat(testedFeature.frameRateVitalMonitor)
            .isInstanceOf(NoOpVitalMonitor::class.java)
        assertThat(testedFeature.vitalExecutorService)
            .isInstanceOf(NoOpScheduledExecutorService::class.java)
    }

    @Test
    fun `M call onActivityStarted W enableJankStatsTracking()`() {
        // Given
        val activity: Activity = mock()
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        val mockFrameStatesAggregator = mock<FrameStatesAggregator>()
        testedFeature.frameStatesAggregator = mockFrameStatesAggregator

        // When
        testedFeature.enableJankStatsTracking(activity)

        // Then
        verify(mockFrameStatesAggregator).onActivityStarted(activity)
    }

    @Test
    fun `M use noop viewTrackingStrategy W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.viewTrackingStrategy)
            .isInstanceOf(NoOpViewTrackingStrategy::class.java)
    }

    @Test
    fun `M use noop userActionTrackingStrategy W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.actionTrackingStrategy)
            .isInstanceOf(NoOpUserActionTrackingStrategy::class.java)
    }

    @Test
    fun `M unregister strategies W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val mockActionTrackingStrategy: UserActionTrackingStrategy = mock()
        val mockViewTrackingStrategy: ViewTrackingStrategy = mock()
        val mockLongTaskTrackingStrategy: TrackingStrategy = mock()
        testedFeature.actionTrackingStrategy = mockActionTrackingStrategy
        testedFeature.viewTrackingStrategy = mockViewTrackingStrategy
        testedFeature.longTaskTrackingStrategy = mockLongTaskTrackingStrategy

        // When
        testedFeature.onStop()

        // Then
        verify(mockActionTrackingStrategy).unregister(appContext.mockInstance)
        verify(mockViewTrackingStrategy).unregister(appContext.mockInstance)
        verify(mockLongTaskTrackingStrategy).unregister(appContext.mockInstance)
    }

    @Test
    fun `M clean up all RUM context update receivers W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val rumContextUpdateReceivers = testedFeature.rumContextUpdateReceivers.toSet()

        // When
        testedFeature.onStop()

        // Then
        rumContextUpdateReceivers.forEach {
            verify(mockSdkCore).removeContextUpdateReceiver(it)
        }
        assertThat(testedFeature.rumContextUpdateReceivers).isEmpty()
    }

    @Test
    fun `M reset data writer W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.dataWriter).isInstanceOf(NoOpDataWriter::class.java)
    }

    @Test
    fun `M settle the withheld session and wait for storage W onStop()`() {
        // Given - the work runs on another thread, as the real write scope's does
        val mockRumScope = mock<FeatureScope>()
        val mockBatchWriter = mock<EventBatchWriter>()
        val storage = java.util.concurrent.Executors.newSingleThreadExecutor()
        val ranOn = java.util.concurrent.atomic.AtomicReference<Thread>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumScope
        whenever(mockRumScope.withWriteContext(any(), any())) doAnswer {
            val callback = it.getArgument<(DatadogContext, EventWriteScope) -> Unit>(it.arguments.lastIndex)
            val writeScope = object : EventWriteScope {
                override fun invoke(block: (EventBatchWriter) -> Unit) {
                    storage.execute {
                        ranOn.set(Thread.currentThread())
                        block(mockBatchWriter)
                    }
                }
            }
            callback.invoke(mock(), writeScope)
        }
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.withheldEvents?.engage()
        testedFeature.withheldEvents?.startWithholding("s1", mockBatchWriter)
        // the core takes the feature out of its registry before stopping it
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn null

        // When
        testedFeature.onStop()

        // Then - the stop returned only once the queued work had run
        assertThat(ranOn.get()).isNotNull.isNotSameAs(Thread.currentThread())
        assertThat(testedFeature.withheldEvents).isNull()
        storage.shutdown()
    }

    @Test
    fun `M not wait forever W onStop() { the write scope never runs }`() {
        // Given - a stop asked for from the RUM thread, whose context thread waits on it
        val mockRumScope = mock<FeatureScope>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumScope
        whenever(mockRumScope.withWriteContext(any(), any())) doAnswer { Unit }
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.withheldEvents?.engage()

        // When
        val started = System.nanoTime()
        testedFeature.onStop()

        // Then
        assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            .isLessThan(10_000)
        verify(mockInternalLogger).log(
            eq(InternalLogger.Level.WARN),
            eq(InternalLogger.Target.MAINTAINER),
            any(),
            anyOrNull(),
            any(),
            anyOrNull()
        )
    }

    @Test
    fun `M not wait W onStop() { no session withheld or watched }`() {
        // Given - a customer who never turned either switch on
        val mockRumScope = mock<FeatureScope>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumScope
        whenever(mockRumScope.withWriteContext(any(), any())) doAnswer { Unit }
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        val started = System.nanoTime()
        testedFeature.onStop()

        // Then - nothing queued, nothing waited for
        assertThat(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
            .isLessThan(1_000)
        verify(mockRumScope, never()).withWriteContext(any(), any())
    }

    @Test
    fun `M queue nothing W the app goes to the background { no session withheld or watched }`() {
        // Given - switched on, but no session drawn on error yet
        val mockRumScope = mock<FeatureScope>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumScope
        featureWith(onErrorSwitches(sessionOnError = true))
        testedFeature.onInitialize(appContext.mockInstance)
        val callback = registeredForegroundCallback()

        // When
        callback.onActivityStarted(mock())
        callback.onActivityStopped(mock())

        // Then
        verify(mockRumScope, never()).withWriteContext(any(), any())
    }

    @Test
    fun `M flush a waiting release W the app goes to the background { session withheld }`() {
        // Given
        val mockRumScope = mock<FeatureScope>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn mockRumScope
        featureWith(onErrorSwitches(sessionOnError = true))
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.withheldEvents?.engage()
        val callback = registeredForegroundCallback()

        // When
        callback.onActivityStarted(mock())
        callback.onActivityStopped(mock())

        // Then
        verify(mockRumScope).withWriteContext(any(), any())
    }

    @Test
    fun `M not watch the app going to the background W onInitialize() { on-error capture cannot be used }`() {
        // Given - neither switch, and no console that could turn one on
        featureWith(onErrorSwitches())

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        val captor = argumentCaptor<Application.ActivityLifecycleCallbacks>()
        verify(appContext.mockInstance, atLeast(0)).registerActivityLifecycleCallbacks(captor.capture())
        assertThat(captor.allValues.filterIsInstance<ProcessForegroundCallback>()).isEmpty()
    }

    private fun onErrorSwitches(sessionOnError: Boolean = false): RumFeature.Configuration =
        fakeConfiguration.copy(
            sessionOnError = sessionOnError,
            sessionReplayOnError = false,
            remoteConfigurationEnabled = false
        )

    private fun featureWith(configuration: RumFeature.Configuration) {
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            configuration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
    }

    @Test
    fun `M register and remove active user listener W feature starts and stops`(@Forgery context: DatadogContext) {
        featureWith(
            fakeConfiguration.copy(
                trackActiveDevices = true,
                customEndpointUrl = "https://example.com/rum",
                remoteConfigurationEnabled = false
            )
        )
        whenever(mockSdkCore.getDatadogContext()) doReturn context
        whenever(mockSdkCore.name) doReturn "default"
        whenever(mockSdkCore.createOkHttpCallFactory(any())) doReturn mock()
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.startActiveBeacon()
        val listener = argumentCaptor<(UserInfo, TrackingConsent) -> Unit>()
        verify(mockSdkCore).addUserInfoListener(listener.capture())

        testedFeature.onStop()

        verify(mockSdkCore).removeUserInfoListener(listener.firstValue)
        verify(mockScheduledExecutorService, atLeastOnce()).shutdownNow()
    }

    @Test
    fun `M not start active sender W beacon is disabled`(@Forgery context: DatadogContext) {
        featureWith(
            fakeConfiguration.copy(
                trackActiveDevices = false,
                customEndpointUrl = "https://example.com/rum",
                remoteConfigurationEnabled = false
            )
        )
        whenever(mockSdkCore.getDatadogContext()) doReturn context
        whenever(mockSdkCore.name) doReturn "default"
        whenever(mockSdkCore.getPersistenceExecutorService()) doReturn mock()
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.startActiveBeacon()
        verify(mockSdkCore, never()).addUserInfoListener(any())
        verify(mockSdkCore, never()).createOkHttpCallFactory(any())
    }

    @Test
    fun `M keep rum enableable W active beacon setup throws`(@Forgery context: DatadogContext) {
        featureWith(
            fakeConfiguration.copy(
                trackActiveDevices = true,
                customEndpointUrl = "https://example.com/rum",
                remoteConfigurationEnabled = false
            )
        )
        whenever(mockSdkCore.getDatadogContext()) doReturn context
        whenever(mockSdkCore.name) doReturn "default"
        whenever(mockSdkCore.createOkHttpCallFactory(any())) doThrow RuntimeException("boom")
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.startActiveBeacon()
        verify(mockSdkCore, never()).addUserInfoListener(any())
        verify(mockInternalLogger).log(
            eq(InternalLogger.Level.WARN),
            eq(InternalLogger.Target.MAINTAINER),
            any(),
            anyOrNull(),
            any(),
            anyOrNull()
        )
    }

    @Test
    fun `M drop withheld data W active consent storage throws`(@Forgery context: DatadogContext) {
        featureWith(
            fakeConfiguration.copy(
                trackActiveDevices = true,
                customEndpointUrl = "https://example.com/rum",
                remoteConfigurationEnabled = false
            )
        )
        val prefs = mock<SharedPreferences>()
        whenever(prefs.edit()).thenThrow(IllegalStateException("active storage"))
        whenever(appContext.mockInstance.getSharedPreferences(any(), any())) doReturn prefs
        whenever(mockSdkCore.getDatadogContext()) doReturn context
        whenever(mockSdkCore.name) doReturn "default"
        whenever(mockSdkCore.createOkHttpCallFactory(any())) doReturn mock()
        val scope = mock<FeatureScope>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn scope
        whenever(scope.withWriteContext(any(), any())) doAnswer {
            val callback = it.getArgument<(DatadogContext, EventWriteScope) -> Unit>(it.arguments.lastIndex)
            callback(
                context,
                object : EventWriteScope {
                    override fun invoke(block: (EventBatchWriter) -> Unit) = block(mock())
                }
            )
        }
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.startActiveBeacon()
        val withheld = mock<WithheldEventWriter>()
        testedFeature.withheldEvents = withheld

        testedFeature.onConsentUpdated(TrackingConsent.GRANTED, TrackingConsent.NOT_GRANTED)

        verify(prefs).edit()
        verify(withheld).dropHeldForConsent()
    }

    private fun registeredForegroundCallback(): ProcessForegroundCallback {
        val captor = argumentCaptor<Application.ActivityLifecycleCallbacks>()
        verify(appContext.mockInstance, atLeastOnce()).registerActivityLifecycleCallbacks(captor.capture())
        return captor.allValues.filterIsInstance<ProcessForegroundCallback>().single()
    }

    @Test
    fun `M remove associated monitor W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        GlobalRumMonitor.registerIfAbsent(mockRumMonitor, mockSdkCore)

        // When
        testedFeature.onStop()

        // Then
        assertThat(GlobalRumMonitor.isRegistered(mockSdkCore)).isFalse
        assertThat(GlobalRumMonitor.get(mockSdkCore)).isInstanceOf(NoOpAdvancedRumMonitor::class.java)
    }

    @ParameterizedTest
    @EnumSource(VitalsUpdateFrequency::class, names = ["NEVER"], mode = EnumSource.Mode.EXCLUDE)
    fun `M initialize vital executor W initialize { frequency != NEVER }()`(
        fakeFrequency: VitalsUpdateFrequency
    ) {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = fakeFrequency
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        argumentCaptor<Runnable> {
            verify(mockScheduledExecutorService, times(3)).schedule(
                capture(),
                eq(fakeFrequency.periodInMs),
                eq(TimeUnit.MILLISECONDS)
            )
            assertThat(allValues.filterIsInstance<VitalReaderRunnable>()).hasSize(2)
        }
    }

    @Test
    fun `M not initialize vital executor W initialize { frequency = NEVER }()`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            vitalsMonitorUpdateFrequency = VitalsUpdateFrequency.NEVER
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.vitalExecutorService)
            .isInstanceOf(NoOpScheduledExecutorService::class.java)
    }

    @Test
    fun `M initialize non-fatal ANR tracking  W initialize { trackNonFatalAnrs = true }()`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            trackNonFatalAnrs = true
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.anrDetectorRunnable)
            .isNotNull()
    }

    @Test
    fun `M not initialize non-fatal ANR tracking  W initialize { trackNonFatalAnrs = false }()`() {
        // Given
        fakeConfiguration = fakeConfiguration.copy(
            trackNonFatalAnrs = false
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.anrDetectorRunnable)
            .isNull()
    }

    @Test
    fun `M shut down vital executor W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val mockVitalExecutorService: ScheduledThreadPoolExecutor = mock()
        testedFeature.vitalExecutorService = mockVitalExecutorService

        // When
        testedFeature.onStop()

        // Then
        verify(mockVitalExecutorService).shutdownNow()
    }

    @Test
    fun `M reset vital executor W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.vitalExecutorService)
            .isInstanceOf(NoOpScheduledExecutorService::class.java)
    }

    @Test
    fun `M reset vital monitors W onStop()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.cpuVitalMonitor).isInstanceOf(NoOpVitalMonitor::class.java)
        assertThat(testedFeature.memoryVitalMonitor).isInstanceOf(NoOpVitalMonitor::class.java)
        assertThat(testedFeature.frameRateVitalMonitor).isInstanceOf(NoOpVitalMonitor::class.java)
    }

    @Test
    fun `M enable RUM debugging W enableDebugging()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.enableDebugging(mockRumMonitor)

        // Then
        assertThat(testedFeature.debugActivityLifecycleListener.get()).isNotNull
        verify(testedFeature.appContext as Application)
            .registerActivityLifecycleCallbacks(testedFeature.debugActivityLifecycleListener.get())
    }

    @Test
    fun `M enable RUM debugging only once W enableDebugging()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.enableDebugging(mockRumMonitor)
        testedFeature.enableDebugging(mockRumMonitor)

        // Then
        assertThat(testedFeature.debugActivityLifecycleListener.get()).isNotNull
        verify(testedFeature.appContext as Application)
            .registerActivityLifecycleCallbacks(testedFeature.debugActivityLifecycleListener.get())
    }

    @Test
    fun `M enable RUM debugging W enableDebugging(){RUM feature is not yet initialized}`() {
        // When
        testedFeature.enableDebugging(mockRumMonitor)

        // Then
        assertThat(testedFeature.debugActivityLifecycleListener).hasValue(null)
    }

    @Test
    fun `M disable RUM debugging W disableDebugging()`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.enableDebugging(mockRumMonitor)
        val listener = testedFeature.debugActivityLifecycleListener.get()

        // When
        testedFeature.disableDebugging()

        // Then
        assertThat(testedFeature.debugActivityLifecycleListener).hasValue(null)
        verify(testedFeature.appContext as Application)
            .unregisterActivityLifecycleCallbacks(listener)
    }

    // region FeatureEventReceiver#onReceive

    @Test
    fun `M log dev warning and do nothing else W onReceive() { unknown type }`() {
        // When
        testedFeature.onReceive(Any())

        // Then
        mockInternalLogger.verifyLog(
            InternalLogger.Level.WARN,
            InternalLogger.Target.USER,
            RumFeature.UNSUPPORTED_EVENT_TYPE.format(
                Locale.US,
                Any()::class.java.canonicalName
            )
        )

        verifyNoInteractions(mockRumMonitor)
    }

    @Test
    fun `M log dev warning and do nothing else W onReceive() { unknown type property value }`(
        forge: Forge
    ) {
        // Given
        val event = mapOf(
            "type" to forge.anAlphabeticalString()
        )

        // When
        testedFeature.onReceive(event)

        // Then
        mockInternalLogger.verifyLog(
            InternalLogger.Level.WARN,
            InternalLogger.Target.USER,
            RumFeature.UNKNOWN_EVENT_TYPE_PROPERTY_VALUE.format(
                Locale.US,
                event["type"]
            )
        )

        verifyNoInteractions(mockRumMonitor)
    }

    // endregion

    // region FeatureEventReceiver#onReceive + JVM crash

    @Test
    fun `M add crash W onReceive() { JVM crash event }`(
        @Forgery fakeThreads: List<ThreadDump>,
        forge: Forge
    ) {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val fakeThrowable = forge.aThrowable()
        val fakeMessage = forge.anAlphabeticalString()
        val event = JvmCrash.Rum(
            message = fakeMessage,
            throwable = fakeThrowable,
            threads = fakeThreads
        )

        // When
        testedFeature.onReceive(event)

        // Then
        verify(mockRumMonitor).addCrash(
            eq(fakeMessage),
            eq(RumErrorSource.SOURCE),
            eq(fakeThrowable),
            eq(fakeThreads),
            any(),
            isNull(),
            isNull(),
            isNull()
        )
        verifySlowFramesListenerLogMessage()
    }

    @Test
    fun `M persist before sending W onReceive() { JVM crash event, write not confirmed }`(
        @Forgery fakeThreads: List<ThreadDump>,
        @Forgery fakeDatadogContext: DatadogContext,
        forge: Forge
    ) {
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(crashBeaconEnabled = true, errorEventMapper = NoOpEventMapper()),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        whenever(mockSdkCore.getDatadogContext(any())) doReturn fakeDatadogContext
        val beaconExecutor = Executors.newSingleThreadExecutor()
        val callFactory = mock<okhttp3.Call.Factory>()
        whenever(mockSdkCore.createSingleThreadExecutorService("rum-crash-beacon")) doReturn beaconExecutor
        whenever(mockSdkCore.createOkHttpCallFactory(any())) doReturn callFactory
        testedFeature.onInitialize(appContext.mockInstance)
        val crashId = checkNotNull(testedFeature.crashBeacon).crashId
        val throwable = forge.aThrowable()
        val message = forge.anAlphabeticalString()

        testedFeature.onReceive(JvmCrash.Rum(message = message, throwable = throwable, threads = fakeThreads))

        // addCrash only queues work. No successful batch write was observed, so never network.
        verify(mockRumMonitor).addCrash(
            eq(message),
            eq(RumErrorSource.SOURCE),
            eq(throwable),
            eq(fakeThreads),
            any(),
            eq(crashId),
            isNull(),
            isNull()
        )
        verifyNoInteractions(callFactory)
        beaconExecutor.shutdownNow()
    }

    @Test
    fun `M notify native when RUM is ready W onInitialize()`() {
        val nativeFeature = mock<com.datadog.android.api.feature.FeatureScope>()
        whenever(mockSdkCore.getFeature(Feature.NDK_CRASH_REPORTS_FEATURE_NAME)) doReturn nativeFeature

        testedFeature.onInitialize(appContext.mockInstance)

        verify(nativeFeature).sendEvent(mapOf("type" to "ndk_crash_beacon_config_changed"))
    }

    @Test
    fun `M disarm the native crash beacon W onReceive() { arm request, beacon turned off at init }`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        var armed: Pair<Boolean, Int>? = null

        // When
        testedFeature.onReceive(
            mapOf(
                "type" to RumFeature.NDK_CRASH_BEACON_ARM_MESSAGE_TYPE,
                "onArm" to { enabled: Boolean, timeoutMs: Int -> armed = enabled to timeoutMs }
            )
        )

        // Then
        assertThat(testedFeature.crashBeacon).isNull()
        assertThat(armed).isEqualTo(false to CrashBeacon.DEFAULT_TIMEOUT_MS)
    }

    @Test
    fun `M send the native crash beacon under the crash id W onReceive() { beacon request }`(
        @Forgery fakeDatadogContext: DatadogContext
    ) {
        // Given
        // No custom error mapper: one skips beacons altogether.
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(errorEventMapper = NoOpEventMapper(), crashBeaconEnabled = true),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        whenever(mockSdkCore.getDatadogContext(any())) doReturn fakeDatadogContext
        val beaconExecutor = Executors.newSingleThreadExecutor()
        whenever(mockSdkCore.createSingleThreadExecutorService("rum-crash-beacon")) doReturn beaconExecutor
        whenever(mockSdkCore.createOkHttpCallFactory(any())) doReturn mock()
        testedFeature.onInitialize(appContext.mockInstance)
        val crashId = checkNotNull(testedFeature.crashBeacon).crashId
        val seenIds = mutableListOf<String>()
        var result: Triple<String, String, Long>? = null

        // When
        testedFeature.onReceive(
            mapOf(
                "type" to RumFeature.NDK_CRASH_BEACON_MESSAGE_TYPE,
                "crashType" to "SIGSEGV",
                "message" to "NDK crash detected with signal: SIGSEGV",
                "crashTimeMs" to 5_000L,
                "timeSinceAppStartMs" to 4_000L,
                "onCrashId" to { id: String -> seenIds += id },
                "onResult" to { id: String, status: String, durationMs: Long ->
                    result = Triple(id, status, durationMs)
                }
            )
        )

        // Then
        // Not visible to the user here (no app process state in a unit test): skipped on the
        // crashed thread, before an id is needed.
        assertThat(seenIds).isEmpty()
        assertThat(result).isEqualTo(Triple(crashId, CrashBeacon.STATUS_SKIPPED, 0L))
        beaconExecutor.shutdownNow()
    }

    @Test
    fun `M skip unfiltered beacons W onInitialize() { custom error mapper }`(
        @Forgery fakeDatadogContext: DatadogContext
    ) {
        val errorMapper: EventMapper<ErrorEvent> = mock()
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(errorEventMapper = errorMapper, crashBeaconEnabled = true),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        whenever(mockSdkCore.getDatadogContext(any())) doReturn fakeDatadogContext
        val beaconExecutor = Executors.newSingleThreadExecutor()
        whenever(mockSdkCore.createSingleThreadExecutorService("rum-crash-beacon")) doReturn beaconExecutor
        whenever(mockSdkCore.createOkHttpCallFactory(any())) doReturn mock()
        testedFeature.onInitialize(appContext.mockInstance)

        val result = checkNotNull(testedFeature.crashBeacon).send(
            datadogContext = { error("No raw context may be read") },
            crashType = "java.lang.IllegalStateException",
            message = "private message",
            crashTimeMs = 1_000_000L,
            timeSinceAppStartMs = 1_000L
        )

        assertThat(result?.beacon?.status).isEqualTo(CrashBeacon.STATUS_SKIPPED)
        verify(errorMapper, never()).map(any())
        beaconExecutor.shutdownNow()
    }

    @Test
    fun `M flag a session kept on error W jvmCrashBeaconContext() { RUM context only when asked for }`(
        @Forgery fakeDatadogContext: DatadogContext
    ) {
        // Given - the core includes a feature context only when it is named, like the real one
        val sessionId = "8f2c6b1e-6d55-4f5e-9a51-0c1b8a1e2f3d"
        val live = RumContext(
            sessionId = sessionId,
            sessionState = RumSessionScope.State.WITHHELD,
            sampledForError = true
        )
        whenever(mockSdkCore.getDatadogContext(any())) doAnswer {
            val names = it.getArgument<Set<String>>(0)
            fakeDatadogContext.copy(
                featuresContext = if (Feature.RUM_FEATURE_NAME in names) {
                    mapOf(Feature.RUM_FEATURE_NAME to live.toMap())
                } else {
                    emptyMap()
                }
            )
        }
        val reportContext = RumContext(sessionId = sessionId, sessionState = RumSessionScope.State.TRACKED)

        // When
        val context = testedFeature.jvmCrashBeaconContext(mockSdkCore, reportContext)

        // Then
        val sent = RumContext.fromFeatureContext(context?.featuresContext?.get(Feature.RUM_FEATURE_NAME).orEmpty())
        assertThat(sent.sessionId).isEqualTo(sessionId)
        assertThat(sent.sampledForError).isTrue
    }

    @Test
    fun `M still add the crash W onReceive() { JVM crash event, beacon throws before sending }`(
        @Forgery fakeThreads: List<ThreadDump>,
        @Forgery fakeDatadogContext: DatadogContext,
        forge: Forge
    ) {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(errorEventMapper = NoOpEventMapper(), crashBeaconEnabled = true),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        whenever(mockSdkCore.getDatadogContext(any())) doReturn fakeDatadogContext
        val beaconExecutor = Executors.newSingleThreadExecutor()
        whenever(mockSdkCore.createSingleThreadExecutorService("rum-crash-beacon")) doReturn beaconExecutor
        whenever(mockSdkCore.createOkHttpCallFactory(any())) doReturn mock()
        testedFeature.onInitialize(appContext.mockInstance)
        checkNotNull(testedFeature.crashBeacon)
        whenever(mockSdkCore.appStartTimeNs) doThrow IllegalStateException("broken core")
        val fakeThrowable = forge.aThrowable()
        val fakeMessage = forge.anAlphabeticalString()

        // When
        testedFeature.onReceive(JvmCrash.Rum(message = fakeMessage, throwable = fakeThrowable, threads = fakeThreads))

        // Then
        verify(mockRumMonitor).addCrash(
            eq(fakeMessage),
            eq(RumErrorSource.SOURCE),
            eq(fakeThrowable),
            eq(fakeThreads),
            any(),
            eq(checkNotNull(testedFeature.crashBeacon).crashId),
            isNull(),
            isNull()
        )
        beaconExecutor.shutdownNow()
    }

    @Test
    fun `M reuse the crashed thread's stack W crashStack() { JVM crash event }`(
        forge: Forge
    ) {
        val crashed = ThreadDump(name = "main", state = "runnable", stack = "already formatted", crashed = true)
        val other = ThreadDump(name = "worker", state = "waiting", stack = "other thread", crashed = false)
        val event = JvmCrash.Rum(
            message = forge.anAlphabeticalString(),
            throwable = forge.aThrowable(),
            threads = listOf(other, crashed)
        )

        assertThat(testedFeature.crashStack(event)).isEqualTo("already formatted")
    }

    @Test
    fun `M format the throwable W crashStack() { no crashed thread dump }`() {
        val throwable = IllegalStateException("boom")
        val event = JvmCrash.Rum(message = "boom", throwable = throwable, threads = emptyList())

        assertThat(testedFeature.crashStack(event))
            .startsWith("java.lang.IllegalStateException: boom")
    }

    @Test
    fun `M prepare no beacon W onInitialize() { beacon turned off at init }`() {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(crashBeaconEnabled = false),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.crashBeacon).isNull()
    }

    // endregion

    @Test
    fun `M forward to RUM NDK crash event handler W onReceive() { NDK crash event }`(
        @LongForgery fakeTimestamp: Long,
        @StringForgery fakeSignalName: String,
        @StringForgery fakeMessage: String,
        @StringForgery fakeStacktrace: String,
        @Forgery fakeViewEventJson: JsonObject
    ) {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val event = mutableMapOf(
            "type" to "ndk_crash",
            "timestamp" to fakeTimestamp,
            "signalName" to fakeSignalName,
            "stacktrace" to fakeStacktrace,
            "message" to fakeMessage,
            "lastViewEvent" to fakeViewEventJson
        )

        // When
        testedFeature.onReceive(event)

        // Then
        verify(mockLateCrashReporter)
            .handleNdkCrashEvent(
                event,
                testedFeature.dataWriter
            )
        verifySlowFramesListenerLogMessage()
        verifyNoInteractions(mockRumMonitor)
    }

    @Test
    fun `M draw a sampled session W drawSessionForLateCrash() { rate keeps it }`() {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(sessionOnError = true, beforeSampling = null),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        testedFeature.sampleRate = 100f

        // When
        val session = testedFeature.drawSessionForLateCrash()

        // Then
        assertThat(session).isEqualTo(
            DatadogLateCrashReporter.CrashSession(
                checkNotNull(session).id,
                fakeApplicationId.toString(),
                100f,
                sampledForError = false
            )
        )
        assertThat(UUID.fromString(session.id)).isNotNull
    }

    @Test
    fun `M draw a session kept on error W drawSessionForLateCrash() { rate misses it, on error }`() {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(sessionOnError = true, beforeSampling = null),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        testedFeature.sampleRate = 0f
        testedFeature.withheldEvents = mock()

        // When
        val session = testedFeature.drawSessionForLateCrash()

        // Then
        assertThat(session).isEqualTo(
            DatadogLateCrashReporter.CrashSession(
                checkNotNull(session).id,
                fakeApplicationId.toString(),
                0f,
                sampledForError = true
            )
        )
        assertThat(UUID.fromString(session.id)).isNotNull
    }

    @Test
    fun `M draw no session W drawSessionForLateCrash() { rate misses it, no on error }`() {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(sessionOnError = false, beforeSampling = null),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        testedFeature.sampleRate = 0f
        testedFeature.withheldEvents = mock()

        // When + Then
        assertThat(testedFeature.drawSessionForLateCrash()).isNull()
    }

    @Test
    fun `M follow the console W drawSessionForLateCrash() { console turned on error on }`() {
        // Given
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            fakeConfiguration.copy(sessionOnError = false, beforeSampling = null),
            lateCrashReporterFactory = { mockLateCrashReporter }
        )
        testedFeature.sampleRate = 100f
        testedFeature.withheldEvents = mock()
        testedFeature.remoteConfigStore = mock<RemoteConfigStore>().apply {
            whenever(snapshot()) doReturn RemoteConfigValues(sessionSampleRate = 0f, sessionOnError = true)
        }

        // When
        val session = testedFeature.drawSessionForLateCrash()

        // Then
        assertThat(session?.sampledForError).isTrue
        assertThat(session?.sampleRate).isEqualTo(0f)
    }

    @Test
    fun `M consume last fatal ANR crash W consumeLastFatalAnr()`(
        @Forgery fakeViewEventJson: JsonObject,
        forge: Forge
    ) {
        // Given
        val appExitInfo = forge.anApplicationExitInfoList(mustInclude = ApplicationExitInfo.REASON_ANR)

        val mockActivityManager = mock<ActivityManager>()
        whenever(
            mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)
        ) doReturn appExitInfo
        whenever(
            appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)
        ) doReturn mockActivityManager
        val mockExecutor = mockSameThreadExecutorService()
        whenever(mockSdkCore.lastViewEvent) doReturn fakeViewEventJson
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.consumeLastFatalAnr(mockExecutor)

        // Then
        verify(mockLateCrashReporter)
            .handleAnrCrash(
                eq(appExitInfo.first { it.reason == ApplicationExitInfo.REASON_ANR }),
                eq(fakeViewEventJson),
                anyOrNull(),
                any(),
                eq(testedFeature.dataWriter)
            )
    }

    @Test
    fun `M pass the runs around the ANR W consumeLastFatalAnr()`(
        @Forgery fakeViewEventJson: JsonObject
    ) {
        // Given - most recent first: another process, the ANR, then the run before it
        fun exit(reason: Int, process: String, timestamp: Long) = mock<ApplicationExitInfo>().apply {
            whenever(this.reason) doReturn reason
            whenever(processName) doReturn process
            whenever(this.timestamp) doReturn timestamp
        }
        val anr = exit(ApplicationExitInfo.REASON_ANR, "app", 3_000L)
        val appExitInfo = listOf(
            exit(ApplicationExitInfo.REASON_EXIT_SELF, "app:remote", 4_000L),
            anr,
            exit(ApplicationExitInfo.REASON_EXIT_SELF, "app:remote", 2_500L),
            exit(ApplicationExitInfo.REASON_USER_REQUESTED, "app", 2_000L),
            exit(ApplicationExitInfo.REASON_CRASH, "app", 1_000L)
        )
        val mockActivityManager = mock<ActivityManager>()
        whenever(mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)) doReturn appExitInfo
        whenever(appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)) doReturn mockActivityManager
        whenever(mockSdkCore.lastViewEvent) doReturn fakeViewEventJson
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.consumeLastFatalAnr(mockSameThreadExecutorService())

        // Then
        verify(mockLateCrashReporter).handleAnrCrash(anr, fakeViewEventJson, 2_000L, true, testedFeature.dataWriter)
    }

    @Test
    fun `M take the ANR of this process W consumeLastFatalAnr() { a newer ANR of another process }`(
        @Forgery fakeViewEventJson: JsonObject
    ) {
        // Given
        fun exit(reason: Int, process: String, timestamp: Long) = mock<ApplicationExitInfo>().apply {
            whenever(this.reason) doReturn reason
            whenever(processName) doReturn process
            whenever(this.timestamp) doReturn timestamp
        }
        val ownAnr = exit(ApplicationExitInfo.REASON_ANR, "app", 3_000L)
        val appExitInfo = listOf(
            exit(ApplicationExitInfo.REASON_ANR, "app:remote", 4_000L),
            ownAnr,
            exit(ApplicationExitInfo.REASON_EXIT_SELF, "app", 2_000L)
        )
        val mockActivityManager = mock<ActivityManager>()
        whenever(mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)) doReturn appExitInfo
        whenever(appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)) doReturn mockActivityManager
        whenever(mockSdkCore.lastViewEvent) doReturn fakeViewEventJson
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.currentProcessName = { "app" }

        // When
        testedFeature.consumeLastFatalAnr(mockSameThreadExecutorService())

        // Then
        verify(mockLateCrashReporter).handleAnrCrash(ownAnr, fakeViewEventJson, 2_000L, true, testedFeature.dataWriter)
    }

    @Test
    fun `M report no ANR W consumeLastFatalAnr() { only another process had one }`() {
        // Given
        val remoteAnr = mock<ApplicationExitInfo>().apply {
            whenever(reason) doReturn ApplicationExitInfo.REASON_ANR
            whenever(processName) doReturn "app:remote"
        }
        val mockActivityManager = mock<ActivityManager>()
        whenever(mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)) doReturn listOf(remoteAnr)
        whenever(appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)) doReturn mockActivityManager
        testedFeature.onInitialize(appContext.mockInstance)
        testedFeature.currentProcessName = { "app" }

        // When
        testedFeature.consumeLastFatalAnr(mockSameThreadExecutorService())

        // Then
        verifyNoInteractions(mockLateCrashReporter)
    }

    @Test
    fun `M tell the ANR did not end the last run W consumeLastFatalAnr() { the process ran again }`() {
        // Given
        fun exit(reason: Int, timestamp: Long) = mock<ApplicationExitInfo>().apply {
            whenever(this.reason) doReturn reason
            whenever(processName) doReturn "app"
            whenever(this.timestamp) doReturn timestamp
        }
        val anr = exit(ApplicationExitInfo.REASON_ANR, 3_000L)
        val appExitInfo = listOf(exit(ApplicationExitInfo.REASON_EXIT_SELF, 4_000L), anr)
        val mockActivityManager = mock<ActivityManager>()
        whenever(mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)) doReturn appExitInfo
        whenever(appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)) doReturn mockActivityManager
        whenever(mockSdkCore.lastViewEvent) doReturn null
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.consumeLastFatalAnr(mockSameThreadExecutorService())

        // Then
        verify(mockLateCrashReporter).handleAnrCrash(anr, null, null, false, testedFeature.dataWriter)
    }

    @Test
    fun `M consume last fatal ANR crash W consumeLastFatalAnr() { no last view event }`(
        forge: Forge
    ) {
        // Given
        val appExitInfo = forge.anApplicationExitInfoList(mustInclude = ApplicationExitInfo.REASON_ANR)

        val mockActivityManager = mock<ActivityManager>()
        whenever(
            mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)
        ) doReturn appExitInfo
        whenever(
            appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)
        ) doReturn mockActivityManager
        val mockExecutor = mockSameThreadExecutorService()
        whenever(mockSdkCore.lastViewEvent) doReturn null
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.consumeLastFatalAnr(mockExecutor)

        // Then
        // Reported in a session of its own, see DatadogLateCrashReporter.
        verify(mockLateCrashReporter).handleAnrCrash(
            eq(appExitInfo.first { it.reason == ApplicationExitInfo.REASON_ANR }),
            isNull(),
            anyOrNull(),
            any(),
            eq(testedFeature.dataWriter)
        )
    }

    @Test
    fun `M not consume last fatal ANR crash W consumeLastFatalAnr() { no known ANR exit }`(
        @Forgery fakeViewEventJson: JsonObject,
        forge: Forge
    ) {
        // Given
        val appExitInfo = forge.anApplicationExitInfoList()
            .filter { it.reason != ApplicationExitInfo.REASON_ANR }

        val mockActivityManager = mock<ActivityManager>()
        whenever(
            mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)
        ) doReturn appExitInfo
        whenever(
            appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)
        ) doReturn mockActivityManager
        val mockExecutor = mockSameThreadExecutorService()
        whenever(mockSdkCore.lastViewEvent) doReturn fakeViewEventJson
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.consumeLastFatalAnr(mockExecutor)

        // Then
        verifySlowFramesListenerLogMessage()
        verifyNoInteractions(mockLateCrashReporter)
    }

    @Test
    fun `M log error W consumeLastFatalAnr() { error getting historical exit reasons }`(
        forge: Forge
    ) {
        // Given
        val mockActivityManager = mock<ActivityManager>()
        val exceptionThrown = forge.anException()
        whenever(
            mockActivityManager.getHistoricalProcessExitReasons(null, 0, 0)
        ) doThrow exceptionThrown
        whenever(
            appContext.mockInstance.getSystemService(Context.ACTIVITY_SERVICE)
        ) doReturn mockActivityManager
        val mockExecutor = mockSameThreadExecutorService()
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.consumeLastFatalAnr(mockExecutor)

        // Then
        verifyNoInteractions(mockLateCrashReporter)
        mockInternalLogger.verifyLog(
            InternalLogger.Level.ERROR,
            InternalLogger.Target.MAINTAINER,
            RumFeature.FAILED_TO_GET_HISTORICAL_EXIT_REASONS,
            exceptionThrown
        )
    }

    @Test
    fun `M return true W isTrackNonFatalAnrsEnabledByDefault() { Android Q and below }`() {
        // Given
        val mockBuildSdkVersionProvider = mock<BuildSdkVersionProvider>()
        whenever(mockBuildSdkVersionProvider.isAtLeastR) doReturn false

        // When
        val isEnabled = RumFeature.isTrackNonFatalAnrsEnabledByDefault(mockBuildSdkVersionProvider)

        // Then
        assertThat(isEnabled).isTrue()
    }

    @Test
    fun `M return false W isTrackNonFatalAnrsEnabledByDefault() { Android R and above }`() {
        // Given
        val mockBuildSdkVersionProvider = mock<BuildSdkVersionProvider>()
        whenever(mockBuildSdkVersionProvider.isAtLeastR) doReturn true

        // When
        val isEnabled = RumFeature.isTrackNonFatalAnrsEnabledByDefault(mockBuildSdkVersionProvider)

        // Then
        assertThat(isEnabled).isFalse()
    }

    // region FeatureEventReceiver#onReceive + logger error

    @Test
    fun `M add error W onReceive() { logger error event }`(
        forge: Forge
    ) {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val fakeThrowable = forge.aNullable { forge.aThrowable() }
        val fakeMessage = forge.anAlphabeticalString()
        val fakeAttributes = forge.aNullable { forge.exhaustiveAttributes() }
        val event = mutableMapOf(
            "type" to "logger_error",
            "message" to fakeMessage,
            "throwable" to fakeThrowable,
            "attributes" to fakeAttributes
        )

        // When
        testedFeature.onReceive(event)

        // Then
        verify(mockRumMonitor).addError(
            fakeMessage,
            RumErrorSource.LOGGER,
            fakeThrowable,
            fakeAttributes?.toMap() ?: emptyMap()
        )

        verifySlowFramesListenerLogMessage()
    }

    @Test
    fun `M log dev warning W onReceive() { logger error event + missing message field }`(
        forge: Forge
    ) {
        // Given
        val fakeThrowable = forge.aNullable { forge.aThrowable() }
        val fakeAttributes = forge.aNullable { forge.exhaustiveAttributes() }
        val event = mutableMapOf(
            "type" to "logger_error",
            "throwable" to fakeThrowable,
            "attributes" to fakeAttributes
        )

        // When
        testedFeature.onReceive(event)

        // Then
        mockInternalLogger.verifyLog(
            InternalLogger.Level.WARN,
            listOf(InternalLogger.Target.USER, InternalLogger.Target.TELEMETRY),
            RumFeature.LOG_ERROR_EVENT_MISSING_MANDATORY_FIELDS
        )

        verifyNoInteractions(mockRumMonitor)
    }

    @Test
    fun `M add error with stacktrace W onReceive() { logger error with stacktrace event }`(
        forge: Forge
    ) {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val fakeStacktrace = forge.aNullable { forge.anAlphabeticalString() }
        val fakeMessage = forge.anAlphabeticalString()
        val fakeAttributes = forge.aNullable { forge.exhaustiveAttributes() }
        val event = mutableMapOf(
            "type" to "logger_error_with_stacktrace",
            "message" to fakeMessage,
            "stacktrace" to fakeStacktrace,
            "attributes" to fakeAttributes
        )

        // When
        testedFeature.onReceive(event)

        // Then
        verify(mockRumMonitor).addErrorWithStacktrace(
            fakeMessage,
            RumErrorSource.LOGGER,
            fakeStacktrace,
            fakeAttributes?.toMap() ?: emptyMap()
        )

        verifySlowFramesListenerLogMessage()
    }

    @Test
    fun `M log dev warning W onReceive() {logger error event with stacktrace + missing message field}`(
        forge: Forge
    ) {
        // Given
        val fakeThrowable = forge.aNullable { forge.aThrowable() }
        val fakeAttributes = forge.aNullable { forge.exhaustiveAttributes() }

        val event = mutableMapOf(
            "type" to "logger_error_with_stacktrace",
            "throwable" to fakeThrowable,
            "attributes" to fakeAttributes
        )

        // When
        testedFeature.onReceive(event)

        // Then
        mockInternalLogger.verifyLog(
            InternalLogger.Level.WARN,
            listOf(InternalLogger.Target.USER, InternalLogger.Target.TELEMETRY),
            RumFeature.LOG_ERROR_WITH_STACKTRACE_EVENT_MISSING_MANDATORY_FIELDS
        )

        verifyNoInteractions(mockRumMonitor)
    }

    // endregion

    // region FeatureEventReceiver#onReceive + webview notification

    @Test
    fun `M notify webview event received W onReceive() {webview event received}`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val event = mapOf(
            "type" to "web_view_ingested_notification"
        )

        // When
        testedFeature.onReceive(event)

        // Then
        verify(mockRumMonitor).sendWebViewEvent()
        verifySlowFramesListenerLogMessage()
    }

    // endregion

    // region FeatureEventReceiver#onReceive + telemetry event

    @Test
    fun `M handle telemetry event W onReceive()`(
        @Forgery fakeInternalTelemetryEvent: InternalTelemetryEvent
    ) {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onReceive(fakeInternalTelemetryEvent)

        // Then
        verify(mockRumMonitor).sendTelemetryEvent(fakeInternalTelemetryEvent)
        verifyNoMoreInteractions(mockRumMonitor)
        verifySlowFramesListenerLogMessage()
    }

    // endregion

    // region FeatureEventReceiver#onReceive + flag events

    @Test
    fun `M call addFeatureFlagEvaluation W onReceive() { RumFlagEvaluationMessage }`(forge: Forge) {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)
        val fakeFlagKey = forge.anAlphabeticalString()
        val fakeValue = forge.anAsciiString()
        val fakeEvent = RumFlagEvaluationMessage(
            flagKey = fakeFlagKey,
            value = fakeValue
        )

        // When
        testedFeature.onReceive(fakeEvent)

        // Then
        verify(mockRumMonitor).addFeatureFlagEvaluation(
            name = fakeFlagKey,
            value = fakeValue
        )
    }

    // endregion

    // region infoProviders

    @Test
    fun `M have noop accessibility classes W onInitialize { collectAccessibility not set or explicit false }`() {
        // Given
        val configWithoutAccessibility = fakeConfiguration.copy(
            collectAccessibility = false
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            configWithoutAccessibility,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.accessibilityReader).isInstanceOf(NoOpAccessibilityReader::class.java)
        assertThat(
            testedFeature.accessibilitySnapshotManager
        ).isInstanceOf(NoOpAccessibilitySnapshotManager::class.java)
    }

    @Test
    fun `M set accessibility classes to implementation W onInitialize { collectAccessibility set true }`() {
        // Given
        val configWithAccessibility = fakeConfiguration.copy(
            collectAccessibility = true
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            configWithAccessibility,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.accessibilityReader).isInstanceOf(DefaultAccessibilityReader::class.java)
        assertThat(
            testedFeature.accessibilitySnapshotManager
        ).isInstanceOf(DefaultAccessibilitySnapshotManager::class.java)
    }

    @Test
    fun `M cleanup accessibility classes W onStop`() {
        // Given
        val configWithoutAccessibility = fakeConfiguration.copy(
            collectAccessibility = true
        )
        testedFeature = RumFeature(
            mockSdkCore,
            fakeApplicationId.toString(),
            configWithoutAccessibility,
            lateCrashReporterFactory = { mockLateCrashReporter }
        )

        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.accessibilityReader).isInstanceOf(NoOpAccessibilityReader::class.java)
        assertThat(
            testedFeature.accessibilitySnapshotManager
        ).isInstanceOf(NoOpAccessibilitySnapshotManager::class.java)
    }

    @Test
    fun `M setup BatteryInfoProvider W onInitialize`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.batteryInfoProvider).isInstanceOf(DefaultBatteryInfoProvider::class.java)
    }

    @Test
    fun `M cleanup BatteryInfoProvider W onStop`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.batteryInfoProvider).isInstanceOf(InfoProvider::class.java)
    }

    @Test
    fun `M setup DisplayInfoProvider W onInitialize`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.displayInfoProvider).isInstanceOf(DefaultDisplayInfoProvider::class.java)
    }

    @Test
    fun `M cleanup DisplayInfoProvider W onStop`() {
        // Given
        testedFeature.onInitialize(appContext.mockInstance)

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.displayInfoProvider).isInstanceOf(InfoProvider::class.java)
    }

    @Test
    fun `M set initialized to true W onInitialize`() {
        // Before
        assertThat(testedFeature.initialized).isFalse()

        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.initialized).isTrue()
    }

    @Test
    fun `M set initialized to false W onStop`() {
        // When
        testedFeature.onInitialize(appContext.mockInstance)

        // Then
        assertThat(testedFeature.initialized).isTrue()

        // When
        testedFeature.onStop()

        // Then
        assertThat(testedFeature.initialized).isFalse()
    }

    // endregion

    private fun verifyFrameStateAggregatorInitialized(
        anyMatchPredicate: Predicate<FrameStateListener> = Predicate { true },
        noneMatchPredicate: Predicate<FrameStateListener> = Predicate { false }
    ) {
        assertThat(testedFeature.frameStatesAggregator).isNotNull
        val frameStatesAggregator = testedFeature.frameStatesAggregator as FrameStatesAggregator
        verify(appContext.mockInstance).registerActivityLifecycleCallbacks(frameStatesAggregator)
        assertThat(frameStatesAggregator.frameStateListeners).anyMatch(anyMatchPredicate)
        assertThat(frameStatesAggregator.frameStateListeners).noneMatch(noneMatchPredicate)
    }

    private fun verifySlowFramesListenerLogMessage(message: String = SLOW_FRAMES_MONITORING_ENABLED_MESSAGE) {
        mockInternalLogger.verifyLog(
            InternalLogger.Level.INFO,
            InternalLogger.Target.USER,
            message
        )
    }

    private fun Forge.anApplicationExitInfoList(
        mustInclude: Int? = null
    ): List<ApplicationExitInfo> {
        val appExitInfos = aList {
            mock<ApplicationExitInfo>().apply {
                whenever(reason) doReturn anApplicationExitInfoReason()
            }
        }.toMutableList()
        if (mustInclude != null && !appExitInfos.any { it.reason == mustInclude }) {
            appExitInfos[anElementFrom(appExitInfos.indices.toList())] =
                mock<ApplicationExitInfo>().apply {
                    whenever(reason) doReturn mustInclude
                }
        }
        return appExitInfos
    }

    private fun Forge.anApplicationExitInfoReason(): Int {
        return anElementFrom(
            ApplicationExitInfo.REASON_UNKNOWN,
            ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            ApplicationExitInfo.REASON_PERMISSION_CHANGE,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED,
            ApplicationExitInfo.REASON_OTHER,
            ApplicationExitInfo.REASON_FREEZER,
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED
        )
    }

    private fun mockSameThreadExecutorService(): ExecutorService {
        return mock<ExecutorService>().apply {
            whenever(execute(any())) doAnswer {
                it.getArgument<Runnable>(0).run()
            }
        }
    }

    companion object {
        val appContext = ApplicationContextTestConfiguration(Application::class.java)
        private val mainLooper = MainLooperTestConfiguration()

        @TestConfigurationsProvider
        @JvmStatic
        fun getTestConfigurations(): List<TestConfiguration> {
            return listOf(appContext, mainLooper)
        }
    }

    @Test
    fun `M remember consent withdrawal before creating crash queue even if consent is restored`() {
        val scope = mock<com.datadog.android.api.feature.FeatureScope>()
        val store = mock<com.datadog.android.api.storage.datastore.DataStoreHandler>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn scope
        whenever(scope.dataStore) doReturn store
        whenever(mockScheduledExecutorService.schedule(any<Runnable>(), eq(30L), eq(TimeUnit.SECONDS)))
            .thenReturn(mock<java.util.concurrent.ScheduledFuture<Any>>())
        testedFeature.onConsentUpdated(TrackingConsent.GRANTED, TrackingConsent.NOT_GRANTED)
        verifyNoInteractions(store)
        testedFeature.onConsentUpdated(TrackingConsent.NOT_GRANTED, TrackingConsent.GRANTED)
        testedFeature.lateCrashQueue()
        verify(store, times(2)).removeValue(any(), anyOrNull())
    }

    @Test
    fun `M time out absent write context callback without relying on vital collection`() {
        val scope = mock<com.datadog.android.api.feature.FeatureScope>()
        val store = mock<com.datadog.android.api.storage.datastore.DataStoreHandler>()
        val timeouts = mutableListOf<Runnable>()
        whenever(mockSdkCore.getFeature(Feature.RUM_FEATURE_NAME)) doReturn scope
        whenever(mockSdkCore.trackingConsent) doReturn TrackingConsent.GRANTED
        whenever(scope.dataStore) doReturn store
        whenever(mockScheduledExecutorService.schedule(any<Runnable>(), eq(30L), eq(TimeUnit.SECONDS))) doAnswer {
            timeouts.add(it.getArgument(0))
            mock<java.util.concurrent.ScheduledFuture<Any>>()
        }
        whenever(store.value<JsonObject>(any(), anyOrNull(), any(), any())) doAnswer {
            it.getArgument<com.datadog.android.api.storage.datastore.DataStoreReadCallback<JsonObject>>(2)
                .onSuccess(null)
        }
        whenever(store.setValue<JsonObject>(any(), any(), any(), anyOrNull(), any())) doAnswer {
            it.getArgument<com.datadog.android.api.storage.datastore.DataStoreWriteCallback>(3).onSuccess()
        }
        val queue = checkNotNull(testedFeature.lateCrashQueue())
        var prepared = 0
        val prepare = {
            prepared++
            listOf(com.datadog.android.api.storage.RawBatchEvent("{}".toByteArray()))
        }
        queue.submit("one", prepare) {}
        queue.submit("two", prepare) {}
        assertThat(prepared).isEqualTo(1)
        timeouts.first().run()
        assertThat(prepared).isEqualTo(2)
        verify(scope, times(2)).withWriteContext(any(), any())
    }
}
