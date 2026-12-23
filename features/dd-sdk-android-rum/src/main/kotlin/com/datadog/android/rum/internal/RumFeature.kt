/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.AnyThread
import androidx.annotation.RequiresApi
import com.datadog.android.api.InternalLogger
import com.datadog.android.api.context.DatadogContext
import com.datadog.android.api.context.UserInfo
import com.datadog.android.api.feature.EventWriteScope
import com.datadog.android.api.feature.Feature
import com.datadog.android.api.feature.FeatureContextUpdateReceiver
import com.datadog.android.api.feature.FeatureEventReceiver
import com.datadog.android.api.feature.FeatureScope
import com.datadog.android.api.feature.FeatureSdkCore
import com.datadog.android.api.feature.StorageBackedFeature
import com.datadog.android.api.net.RequestFactory
import com.datadog.android.api.storage.DataWriter
import com.datadog.android.api.storage.EventBatchWriter
import com.datadog.android.api.storage.EventType
import com.datadog.android.api.storage.FeatureStorageConfiguration
import com.datadog.android.api.storage.NoOpDataWriter
import com.datadog.android.core.FeatureDataClearListener
import com.datadog.android.core.InternalSdkCore
import com.datadog.android.core.feature.event.JvmCrash
import com.datadog.android.core.internal.utils.executeSafe
import com.datadog.android.core.internal.utils.scheduleSafe
import com.datadog.android.event.EventMapper
import com.datadog.android.event.MapperSerializer
import com.datadog.android.event.NoOpEventMapper
import com.datadog.android.internal.flags.RumFlagEvaluationMessage
import com.datadog.android.internal.system.BuildSdkVersionProvider
import com.datadog.android.internal.telemetry.InternalTelemetryEvent
import com.datadog.android.internal.utils.loggableStackTrace
import com.datadog.android.privacy.TrackingConsent
import com.datadog.android.privacy.TrackingConsentProviderCallback
import com.datadog.android.rum.BeforeSamplingCallback
import com.datadog.android.rum.ForegroundStateTracker
import com.datadog.android.rum.GlobalRumMonitor
import com.datadog.android.rum.RumErrorSource
import com.datadog.android.rum.RumSessionListener
import com.datadog.android.rum.RumSessionType
import com.datadog.android.rum.configuration.SlowFramesConfiguration
import com.datadog.android.rum.configuration.VitalsUpdateFrequency
import com.datadog.android.rum.internal.active.ActiveBeaconController
import com.datadog.android.rum.internal.anr.ANRDetectorRunnable
import com.datadog.android.rum.internal.crash.CrashBeacon
import com.datadog.android.rum.internal.crash.JvmCrashPersistence
import com.datadog.android.rum.internal.crash.JvmCrashPersistence.Companion.withSampledForErrorOf
import com.datadog.android.rum.internal.crash.LateCrashQueue
import com.datadog.android.rum.internal.debug.UiRumDebugListener
import com.datadog.android.rum.internal.domain.InfoProvider
import com.datadog.android.rum.internal.domain.RumContext
import com.datadog.android.rum.internal.domain.RumDataWriter
import com.datadog.android.rum.internal.domain.Time
import com.datadog.android.rum.internal.domain.WithheldEventWriter
import com.datadog.android.rum.internal.domain.accessibility.AccessibilityInfo
import com.datadog.android.rum.internal.domain.accessibility.AccessibilitySnapshotManager
import com.datadog.android.rum.internal.domain.accessibility.DefaultAccessibilityReader
import com.datadog.android.rum.internal.domain.accessibility.DefaultAccessibilitySnapshotManager
import com.datadog.android.rum.internal.domain.accessibility.NoOpAccessibilityReader
import com.datadog.android.rum.internal.domain.accessibility.NoOpAccessibilitySnapshotManager
import com.datadog.android.rum.internal.domain.battery.BatteryInfo
import com.datadog.android.rum.internal.domain.battery.DefaultBatteryInfoProvider
import com.datadog.android.rum.internal.domain.battery.NoOpBatteryInfoProvider
import com.datadog.android.rum.internal.domain.display.DefaultDisplayInfoProvider
import com.datadog.android.rum.internal.domain.display.DisplayInfo
import com.datadog.android.rum.internal.domain.display.NoOpDisplayInfoProvider
import com.datadog.android.rum.internal.domain.event.RumEventMapper
import com.datadog.android.rum.internal.domain.event.RumEventMetaDeserializer
import com.datadog.android.rum.internal.domain.event.RumEventMetaSerializer
import com.datadog.android.rum.internal.domain.event.RumEventSerializer
import com.datadog.android.rum.internal.domain.event.RumViewEventFilter
import com.datadog.android.rum.internal.domain.scope.RumSessionScope
import com.datadog.android.rum.internal.instrumentation.MainLooperLongTaskStrategy
import com.datadog.android.rum.internal.instrumentation.UserActionTrackingStrategyApi29
import com.datadog.android.rum.internal.instrumentation.UserActionTrackingStrategyLegacy
import com.datadog.android.rum.internal.instrumentation.gestures.DatadogGesturesTracker
import com.datadog.android.rum.internal.instrumentation.insights.InsightsCollector
import com.datadog.android.rum.internal.instrumentation.insights.NoOpInsightsCollector
import com.datadog.android.rum.internal.metric.slowframes.DefaultSlowFramesListener
import com.datadog.android.rum.internal.metric.slowframes.DefaultUISlownessMetricDispatcher
import com.datadog.android.rum.internal.metric.slowframes.SlowFramesListener
import com.datadog.android.rum.internal.monitor.AdvancedRumMonitor
import com.datadog.android.rum.internal.monitor.DatadogRumMonitor
import com.datadog.android.rum.internal.net.RumRequestFactory
import com.datadog.android.rum.internal.remoteconfig.ProcessForegroundCallback
import com.datadog.android.rum.internal.remoteconfig.RemoteConfigController
import com.datadog.android.rum.internal.remoteconfig.RemoteConfigStore
import com.datadog.android.rum.internal.startup.RumAppStartupDetector
import com.datadog.android.rum.internal.startup.RumFirstDrawTimeReporter
import com.datadog.android.rum.internal.startup.RumStartupScenario
import com.datadog.android.rum.internal.startup.RumTTIDInfo
import com.datadog.android.rum.internal.thread.NoOpScheduledExecutorService
import com.datadog.android.rum.internal.tracking.JetpackViewAttributesProvider
import com.datadog.android.rum.internal.tracking.NoOpInteractionPredicate
import com.datadog.android.rum.internal.tracking.NoOpUserActionTrackingStrategy
import com.datadog.android.rum.internal.tracking.UserActionTrackingStrategy
import com.datadog.android.rum.internal.utils.percent
import com.datadog.android.rum.internal.vitals.AggregatingVitalMonitor
import com.datadog.android.rum.internal.vitals.CPUVitalReader
import com.datadog.android.rum.internal.vitals.CpuUsageLifecycleCallbacks
import com.datadog.android.rum.internal.vitals.CpuUsageMonitor
import com.datadog.android.rum.internal.vitals.CpuUsageReader
import com.datadog.android.rum.internal.vitals.FPSVitalListener
import com.datadog.android.rum.internal.vitals.FrameStateListener
import com.datadog.android.rum.internal.vitals.FrameStatesAggregator
import com.datadog.android.rum.internal.vitals.MemoryVitalReader
import com.datadog.android.rum.internal.vitals.NoOpVitalMonitor
import com.datadog.android.rum.internal.vitals.VitalMonitor
import com.datadog.android.rum.internal.vitals.VitalObserver
import com.datadog.android.rum.internal.vitals.VitalReader
import com.datadog.android.rum.internal.vitals.VitalReaderRunnable
import com.datadog.android.rum.metric.interactiontonextview.LastInteractionIdentifier
import com.datadog.android.rum.metric.interactiontonextview.NoOpLastInteractionIdentifier
import com.datadog.android.rum.metric.interactiontonextview.TimeBasedInteractionIdentifier
import com.datadog.android.rum.metric.networksettled.InitialResourceIdentifier
import com.datadog.android.rum.metric.networksettled.NoOpInitialResourceIdentifier
import com.datadog.android.rum.metric.networksettled.TimeBasedInitialResourceIdentifier
import com.datadog.android.rum.model.ActionEvent
import com.datadog.android.rum.model.ErrorEvent
import com.datadog.android.rum.model.LongTaskEvent
import com.datadog.android.rum.model.ResourceEvent
import com.datadog.android.rum.model.ViewEvent
import com.datadog.android.rum.model.VitalAppLaunchEvent
import com.datadog.android.rum.model.VitalOperationStepEvent
import com.datadog.android.rum.tracking.ActionTrackingStrategy
import com.datadog.android.rum.tracking.ActivityViewTrackingStrategy
import com.datadog.android.rum.tracking.InteractionPredicate
import com.datadog.android.rum.tracking.NoOpActionTrackingStrategy
import com.datadog.android.rum.tracking.NoOpTrackingStrategy
import com.datadog.android.rum.tracking.NoOpViewTrackingStrategy
import com.datadog.android.rum.tracking.TrackingStrategy
import com.datadog.android.rum.tracking.ViewAttributesProvider
import com.datadog.android.rum.tracking.ViewTrackingStrategy
import com.datadog.android.telemetry.model.TelemetryConfigurationEvent
import com.google.gson.JsonObject
import java.io.File
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * RUM feature class, which needs to be registered with Datadog SDK instance.
 */
@Suppress("TooManyFunctions")
internal class RumFeature(
    private val sdkCore: FeatureSdkCore,
    internal val applicationId: String,
    internal val configuration: Configuration,
    private val lateCrashReporterFactory: (InternalSdkCore) -> LateCrashReporter = {
        DatadogLateCrashReporter(it)
    },
    private val buildSdkVersionProvider: BuildSdkVersionProvider = BuildSdkVersionProvider.DEFAULT
) : StorageBackedFeature, FeatureEventReceiver, TrackingConsentProviderCallback, FeatureDataClearListener {

    internal var dataWriter: DataWriter<Any> = NoOpDataWriter()
    internal val initialized = AtomicBoolean(false)

    internal var sampleRate: Float = 0f
    internal var telemetrySampleRate: Float = 0f
    internal var telemetryConfigurationSampleRate: Float = 0f
    internal var backgroundEventTracking: Boolean = false
    internal var trackFrustrations: Boolean = false

    internal var viewTrackingStrategy: ViewTrackingStrategy = NoOpViewTrackingStrategy()
    internal var actionTrackingStrategy: UserActionTrackingStrategy =
        NoOpUserActionTrackingStrategy()
    internal var longTaskTrackingStrategy: TrackingStrategy = NoOpTrackingStrategy()

    internal var cpuVitalMonitor: VitalMonitor = NoOpVitalMonitor()
    private var cpuUsageForegroundCallback: Application.ActivityLifecycleCallbacks? = null
    internal var memoryVitalMonitor: VitalMonitor = NoOpVitalMonitor()
    internal var frameRateVitalMonitor: VitalMonitor = NoOpVitalMonitor()

    internal var debugActivityLifecycleListener =
        AtomicReference<Application.ActivityLifecycleCallbacks>(null)
    internal var frameStatesAggregator: Application.ActivityLifecycleCallbacks? = null
    internal var sessionListener: RumSessionListener = NoOpRumSessionListener()

    internal var vitalExecutorService: ScheduledExecutorService = NoOpScheduledExecutorService()
    private var anrDetectorExecutorService: ExecutorService? = null
    internal var anrDetectorRunnable: ANRDetectorRunnable? = null
    internal lateinit var appContext: Context

    /**
     * FLASHCAT FORK - the sampling rates the console last sent, and the job that keeps them fresh.
     * Both stay null when the app did not opt in, which is what makes remote configuration cost
     * nothing — no storage, no request, no behaviour change — for everyone who has not asked for it.
     */
    internal var remoteConfigStore: RemoteConfigStore? = null

    // FLASHCAT FORK - null when the init configuration turns crash beacons off.
    internal var crashBeacon: CrashBeacon? = null
    internal val jvmCrashPersistence = JvmCrashPersistence {
        (sdkCore as? InternalSdkCore)?.rootStorageDir?.let {
            File(it, "jvm-crash-beacon/$applicationId")
        }
    }
    internal var remoteConfigController: RemoteConfigController? = null
    private var remoteConfigForegroundCallback: ProcessForegroundCallback? = null
    private var activeBeaconController: ActiveBeaconController? = null
    private var activeBeaconForegroundListener: ((Boolean) -> Unit)? = null
    private var activeBeaconUserListener: ((UserInfo, TrackingConsent) -> Unit)? = null

    /**
     * FLASHCAT FORK - where the sessions kept only on error hold their events, see
     * `RumConfiguration.Builder.setSessionOnError`. Every RUM event of a collected session passes
     * through it.
     */
    internal var withheldEvents: WithheldEventWriter? = null

    // FLASHCAT FORK - the name of this process, or null when unknown. Replaced in tests.
    internal var currentProcessName: () -> String? = {
        @Suppress("TooGenericExceptionCaught", "SwallowedException")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Application.getProcessName() else null
        } catch (e: RuntimeException) {
            null
        }
    }

    // FLASHCAT FORK - draws the session of a late crash that belongs to no known session.
    private val lateCrashSessionRandom = SecureRandom()
    private var withheldEventsBackgroundCallback: ProcessForegroundCallback? = null

    // The core takes the feature out of its registry before it stops it, so a stop can no longer
    // look the scope up: it is kept from the first time it was looked up.
    private var rumFeatureScope: FeatureScope? = null
    internal var initialResourceIdentifier: InitialResourceIdentifier = NoOpInitialResourceIdentifier()
    internal var lastInteractionIdentifier: LastInteractionIdentifier? = NoOpLastInteractionIdentifier()
    internal var slowFramesListener: SlowFramesListener? = null
    internal var accessibilityReader: InfoProvider<AccessibilityInfo> = NoOpAccessibilityReader()
    internal var accessibilitySnapshotManager: AccessibilitySnapshotManager = NoOpAccessibilitySnapshotManager()
    internal var batteryInfoProvider: InfoProvider<BatteryInfo> = NoOpBatteryInfoProvider()
    internal var displayInfoProvider: InfoProvider<DisplayInfo> = NoOpDisplayInfoProvider()
    internal val rumContextUpdateReceivers = mutableSetOf<FeatureContextUpdateReceiver>()
    internal var insightsCollector: InsightsCollector = NoOpInsightsCollector()

    private val lateCrashEventHandler by lazy { lateCrashReporterFactory(sdkCore as InternalSdkCore) }
    private var rumAppStartupDetector: RumAppStartupDetector? = null

    // Latched, never cleared: once the native detector has reported a launch it owns them for
    // the rest of the process, and a host framework fallback must stay out of its way.
    private val appStartupDetectedNatively = AtomicBoolean(false)
    private val appLaunchFallbackReported = AtomicBoolean(false)

    // region Feature

    override val name: String = Feature.RUM_FEATURE_NAME

    @Suppress("LongMethod")
    override fun onInitialize(appContext: Context) {
        this.appContext = appContext

        if (configuration.collectAccessibility) {
            accessibilityReader = DefaultAccessibilityReader(
                internalLogger = sdkCore.internalLogger,
                applicationContext = appContext,
                timeProvider = sdkCore.timeProvider
            )
            accessibilitySnapshotManager = DefaultAccessibilitySnapshotManager(accessibilityReader)
        }

        initialResourceIdentifier = configuration.initialResourceIdentifier
        lastInteractionIdentifier = configuration.lastInteractionIdentifier
        insightsCollector = configuration.insightsCollector

        val rumDataWriter = createDataWriter(
            configuration,
            sdkCore as InternalSdkCore
        )
        dataWriter = rumDataWriter
        withheldEvents = createWithheldEventWriter(rumDataWriter, appContext)
        // Registered before it is initialized, so it can be looked up now - and must be, see onStop.
        rumFeatureScope = sdkCore.getFeature(Feature.RUM_FEATURE_NAME)

        sampleRate = if (sdkCore.isDeveloperModeEnabled) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.INFO,
                InternalLogger.Target.USER,
                { DEVELOPER_MODE_SAMPLE_RATE_CHANGED_MESSAGE }
            )
            ALL_IN_SAMPLE_RATE
        } else {
            configuration.sampleRate
        }
        telemetrySampleRate = configuration.telemetrySampleRate
        telemetryConfigurationSampleRate = configuration.telemetryConfigurationSampleRate
        backgroundEventTracking = configuration.backgroundEventTracking
        trackFrustrations = configuration.trackFrustrations
        batteryInfoProvider = DefaultBatteryInfoProvider(
            applicationContext = appContext,
            timeProvider = sdkCore.timeProvider
        )
        displayInfoProvider = DefaultDisplayInfoProvider(
            applicationContext = appContext,
            internalLogger = sdkCore.internalLogger
        )

        configuration.viewTrackingStrategy?.let { viewTrackingStrategy = it }
        actionTrackingStrategy = if (configuration.userActionTracking) {
            provideUserTrackingStrategy(
                configuration.touchTargetExtraAttributesProviders.toTypedArray(),
                configuration.interactionPredicate,
                composeActionTrackingStrategy = configuration.composeActionTrackingStrategy,
                buildSdkVersionProvider,
                sdkCore.internalLogger
            )
        } else {
            NoOpUserActionTrackingStrategy()
        }
        configuration.longTaskTrackingStrategy?.let { longTaskTrackingStrategy = it }

        val frequency = configuration.vitalsMonitorUpdateFrequency
        val slowFrameListenerConfiguration = configuration.slowFramesConfiguration
        if (frequency != VitalsUpdateFrequency.NEVER || slowFrameListenerConfiguration != null) {
            initializeVitalExecutorService(frequency)
            initializeCpuVitalMonitor(frequency)
            initializeMemoryVitalMonitor(frequency)
            if (!configuration.disableJankStats) {
                initializeFrameStatesAggregator(
                    application = appContext as? Application,
                    listeners = listOfNotNull(
                        initializeSlowFrameListener(slowFrameListenerConfiguration),
                        initializeFPSVitalMonitor(frequency)
                    )
                )
            }
        }

        if (configuration.trackNonFatalAnrs) {
            initializeANRDetector()
        }

        startRemoteConfiguration(appContext)

        crashBeacon = createCrashBeacon()

        registerTrackingStrategies(appContext)

        sessionListener = configuration.sessionListener

        initRumAppStartupDetector()

        sdkCore.setEventReceiver(name, this)
        notifyNdkCrashBeacon()

        initialized.set(true)
    }

    private fun initializeFrameStatesAggregator(
        application: Application?,
        listeners: List<FrameStateListener>
    ) {
        frameStatesAggregator = FrameStatesAggregator(listeners, sdkCore.internalLogger)
        application?.registerActivityLifecycleCallbacks(frameStatesAggregator)
    }

    private fun initializeSlowFrameListener(
        slowFramesConfiguration: SlowFramesConfiguration?
    ): FrameStateListener? {
        slowFramesListener = if (slowFramesConfiguration != null) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.INFO,
                InternalLogger.Target.USER,
                { SLOW_FRAMES_MONITORING_ENABLED_MESSAGE }
            )
            DefaultSlowFramesListener(
                configuration = slowFramesConfiguration,
                metricDispatcher = DefaultUISlownessMetricDispatcher(
                    slowFramesConfiguration,
                    sdkCore.internalLogger
                ),
                insightsCollector = insightsCollector,
                timeProvider = sdkCore.timeProvider
            )
        } else {
            sdkCore.internalLogger.log(
                InternalLogger.Level.INFO,
                InternalLogger.Target.USER,
                { SLOW_FRAMES_MONITORING_DISABLED_MESSAGE }
            )
            null
        }

        return slowFramesListener
    }

    override val requestFactory: RequestFactory by lazy {
        RumRequestFactory(
            customEndpointUrl = configuration.customEndpointUrl,
            viewEventFilter = RumViewEventFilter(
                eventMetaDeserializer = RumEventMetaDeserializer(sdkCore.internalLogger)
            ),
            internalLogger = sdkCore.internalLogger,
            enrichCrash = jvmCrashPersistence::enrich
        )
    }

    override val storageConfiguration: FeatureStorageConfiguration = FeatureStorageConfiguration.DEFAULT.copy(
        oldBatchThreshold = RUM_TTL_24H
    )

    // The internal and RUM artifacts use different Maven groups within the same SDK.
    @SuppressLint("RestrictedApi")
    override fun onStop() {
        sdkCore.removeEventReceiver(name)

        stopActiveBeacon()

        remoteConfigForegroundCallback?.let { (appContext as? Application)?.unregisterActivityLifecycleCallbacks(it) }
        remoteConfigForegroundCallback = null
        remoteConfigController?.stop()
        remoteConfigController = null
        remoteConfigStore = null
        crashBeacon?.shutdown()
        crashBeacon = null

        withheldEventsBackgroundCallback?.let { (appContext as? Application)?.unregisterActivityLifecycleCallbacks(it) }
        withheldEventsBackgroundCallback = null
        // The withheld session ends with the SDK: released if it errored, thrown away if not. The
        // write scope only queues the work, and the core shuts its executors down without draining
        // them once the features are stopped, so this waits for the work to have run - but never
        // without a bound: a stop asked for from the RUM thread would otherwise wait on a context
        // thread that is itself waiting on the RUM thread.
        withheldEvents?.takeIf { it.mayHaveSessionToSettle() }?.let { writer ->
            val settled = CountDownLatch(1)
            withRumWriteScope {
                writer.stop(it)
                settled.countDown()
            }
            waitForStop(settled)
        }
        withheldEvents = null
        rumFeatureScope = null

        rumContextUpdateReceivers.forEach {
            sdkCore.removeContextUpdateReceiver(it)
        }
        rumContextUpdateReceivers.clear()

        unregisterTrackingStrategies(appContext)

        dataWriter = NoOpDataWriter()

        viewTrackingStrategy = NoOpViewTrackingStrategy()
        actionTrackingStrategy = NoOpUserActionTrackingStrategy()
        longTaskTrackingStrategy = NoOpTrackingStrategy()

        cpuUsageForegroundCallback?.let { (appContext as? Application)?.unregisterActivityLifecycleCallbacks(it) }
        cpuUsageForegroundCallback = null
        (cpuVitalMonitor as? CpuUsageMonitor)?.stop()
        cpuVitalMonitor = NoOpVitalMonitor()
        memoryVitalMonitor = NoOpVitalMonitor()
        frameRateVitalMonitor = NoOpVitalMonitor()

        lateCrashExecutor?.shutdownNow()
        lateCrashExecutor = null
        vitalExecutorService.shutdownNow()
        anrDetectorExecutorService?.shutdownNow()
        anrDetectorRunnable?.stop()
        vitalExecutorService = NoOpScheduledExecutorService()
        sessionListener = NoOpRumSessionListener()

        cleanupInfoProviders()

        rumAppStartupDetector?.destroy()
        rumAppStartupDetector = null

        GlobalRumMonitor.unregister(sdkCore)
        initialized.set(false)
    }

    override fun onClearData() {
        activeBeaconController?.clearData()
    }

    // endregion

    private fun cleanupInfoProviders() {
        if (configuration.collectAccessibility) {
            accessibilityReader.cleanup()
            accessibilityReader = NoOpAccessibilityReader()
            accessibilitySnapshotManager = NoOpAccessibilitySnapshotManager()
        }

        batteryInfoProvider.cleanup()
        batteryInfoProvider = NoOpBatteryInfoProvider()
        displayInfoProvider.cleanup()
        displayInfoProvider = NoOpDisplayInfoProvider()
    }

    /**
     * FLASHCAT FORK - the buffer the sessions kept only on error hold their events in. Its release
     * timer only hands the release back to the storage thread, so the main looper is enough to carry
     * it; and a release still waiting for the timer goes at once when the app leaves the foreground,
     * since the process may not live to see the timer fire.
     */
    private fun createWithheldEventWriter(rumDataWriter: RumDataWriter, appContext: Context): WithheldEventWriter {
        val handler = Handler(Looper.getMainLooper())
        val writer = WithheldEventWriter(
            delegate = rumDataWriter,
            internalLogger = sdkCore.internalLogger,
            elapsedTimeNs = { sdkCore.timeProvider.getDeviceElapsedTimeNanos() },
            scheduleRelease = { delayMs, release, drop ->
                JitteredRelease(release, drop).schedule(handler, delayMs)
            },
            replayRecordsCount = ::resolveReplayRecordsCount,
            releaseReplay = { sessionId ->
                tellSessionReplay(
                    RumSessionScope.RUM_SESSION_RELEASED_BUS_MESSAGE,
                    sessionId
                )
            },
            discardReplay = { sessionId ->
                tellSessionReplay(
                    RumSessionScope.RUM_SESSION_DISCARDED_BUS_MESSAGE,
                    sessionId
                )
            },
            expectReplayRelease = { sessionId ->
                tellSessionReplay(
                    RumSessionScope.RUM_SESSION_ERRORED_BUS_MESSAGE,
                    sessionId
                )
            }
        )
        // Only where on-error capture can be used: switched on here, or by the console.
        val canBeUsed = configuration.sessionOnError || configuration.sessionReplayOnError ||
            configuration.remoteConfigurationEnabled
        (appContext as? Application)?.takeIf { canBeUsed }?.let { application ->
            val callback = ProcessForegroundCallback(
                onForeground = {},
                // Nothing is queued for a customer who never turned either switch on.
                onBackground = { if (writer.mayHaveSessionToSettle()) withRumWriteScope(writer::flushScheduledRelease) }
            )
            application.registerActivityLifecycleCallbacks(callback)
            withheldEventsBackgroundCallback = callback
        }
        return writer
    }

    /** FLASHCAT FORK - runs the block on the storage thread, after the RUM writes submitted so far. */
    private fun withRumWriteScope(block: (EventBatchWriter) -> Unit) {
        rumFeatureScope()?.withWriteContext { _, writeScope -> writeScope(block) }
    }

    /**
     * FLASHCAT FORK - a release of withheld events waiting for its jitter. Once the jitter runs out it
     * writes under the consent in force then, like any event. Should consent be withdrawn first, it
     * runs at once through a write scope taken when it was scheduled, provided consent was granted
     * then - see [WithheldEventWriter.ScheduledRelease].
     */
    private inner class JitteredRelease(
        private val release: (EventBatchWriter) -> Unit,
        private val drop: () -> Unit
    ) : WithheldEventWriter.ScheduledRelease, Runnable {

        private val grantedScope = AtomicReference<EventWriteScope?>(null)
        private val captured = AtomicBoolean(false)
        private val withdrawn = AtomicBoolean(false)
        private val settled = AtomicBoolean(false)

        fun schedule(handler: Handler, delayMs: Long): JitteredRelease {
            handler.postDelayed(this, delayMs)
            rumFeatureScope()?.withWriteContext { datadogContext, scope ->
                if (datadogContext.trackingConsent == TrackingConsent.GRANTED) grantedScope.set(scope)
                captured.set(true)
                if (withdrawn.get()) settleWithdrawn()
            }
            return this
        }

        override fun run() {
            rumFeatureScope()?.withWriteContext { datadogContext, scope ->
                // Consent withdrawn, and its callback not run yet.
                if (datadogContext.trackingConsent == TrackingConsent.NOT_GRANTED) {
                    runNow()
                } else {
                    settle { scope(release) }
                }
            }
        }

        override fun runNow() {
            withdrawn.set(true)
            if (captured.get()) settleWithdrawn()
        }

        private fun settleWithdrawn() = settle {
            val scope = grantedScope.get()
            if (scope != null) scope(release) else drop()
        }

        private fun settle(action: () -> Unit) {
            if (settled.compareAndSet(false, true)) action()
        }
    }

    private fun waitForStop(settled: CountDownLatch) {
        val done = try {
            settled.await(STOP_DRAIN_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!done) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.WARN,
                InternalLogger.Target.MAINTAINER,
                { STOP_DRAIN_FAILED_MESSAGE }
            )
        }
    }

    private fun rumFeatureScope(): FeatureScope? {
        rumFeatureScope = rumFeatureScope ?: sdkCore.getFeature(Feature.RUM_FEATURE_NAME)
        return rumFeatureScope
    }

    // FLASHCAT FORK - the withheld events are not in the storage consent governs: what was held
    // under the consent now withdrawn is dropped here, whether or not an event follows to see it.
    override fun onConsentUpdated(previousConsent: TrackingConsent, newConsent: TrackingConsent) {
        try {
            activeBeaconController?.onConsent(newConsent)
        } catch (e: Exception) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.WARN,
                InternalLogger.Target.MAINTAINER,
                { "Unable to update active beacon consent; continuing regular consent handling." },
                e
            )
        }
        if (newConsent != TrackingConsent.NOT_GRANTED) return
        crashQueueConsentDenied = true
        crashQueue?.clear()
        withheldEvents?.let { writer -> withRumWriteScope { writer.dropHeldForConsent() } }
    }

    /** FLASHCAT FORK - what became of a withheld session's events, for the replay held with them. */
    private fun tellSessionReplay(message: String, sessionId: String) {
        sdkCore.getFeature(Feature.SESSION_REPLAY_FEATURE_NAME)?.sendEvent(
            mapOf(
                RumSessionScope.SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to message,
                RumSessionScope.RUM_SESSION_ID_BUS_MESSAGE_KEY to sessionId
            )
        )
    }

    /** FLASHCAT FORK - the replay records a view has, sent or still held by Session Replay. */
    private fun resolveReplayRecordsCount(viewId: String, includeHeld: Boolean): Long {
        val sessionReplayContext =
            sdkCore.getFeatureContext(Feature.SESSION_REPLAY_FEATURE_NAME, useContextThread = false)
        val viewMetadata = sessionReplayContext[viewId] as? Map<*, *> ?: return 0L
        val sent = viewMetadata[FeaturesContextResolver.VIEW_RECORDS_COUNT_KEY] as? Long ?: 0L
        if (!includeHeld) return sent
        val held = viewMetadata[FeaturesContextResolver.VIEW_WITHHELD_RECORDS_COUNT_KEY] as? Long ?: 0L
        return sent + held
    }

    private fun createDataWriter(
        configuration: Configuration,
        sdkCore: InternalSdkCore
    ): RumDataWriter {
        return RumDataWriter(
            eventSerializer = MapperSerializer(
                RumEventMapper(
                    viewEventMapper = configuration.viewEventMapper,
                    errorEventMapper = configuration.errorEventMapper,
                    resourceEventMapper = configuration.resourceEventMapper,
                    actionEventMapper = configuration.actionEventMapper,
                    longTaskEventMapper = configuration.longTaskEventMapper,
                    vitalOperationStepEventMapper = configuration.vitalOperationStepEventMapper,
                    vitalAppLaunchEventMapper = configuration.vitalAppLaunchEventMapper,
                    telemetryConfigurationMapper = configuration.telemetryConfigurationMapper,
                    internalLogger = sdkCore.internalLogger
                ),
                RumEventSerializer(sdkCore.internalLogger)
            ),
            eventMetaSerializer = RumEventMetaSerializer(),
            sdkCore = sdkCore,
            onCrashWritten = jvmCrashPersistence::onWritten,
            lateCrashSerializer = MapperSerializer(
                RumEventMapper(
                    viewEventMapper = configuration.viewEventMapper,
                    errorEventMapper = configuration.errorEventMapper,
                    internalLogger = sdkCore.internalLogger,
                    allowDroppingCrash = true
                ),
                RumEventSerializer(sdkCore.internalLogger)
            )
        )
    }

    // region FeatureEventReceiver

    override fun onReceive(event: Any) {
        when (event) {
            is Map<*, *> -> handleMapLikeEvent(event)
            is JvmCrash.Rum -> addJvmCrash(event)
            is InternalTelemetryEvent -> handleTelemetryEvent(event)
            is RumFlagEvaluationMessage -> handleFlagEvaluationEvent(event)
            else -> {
                sdkCore.internalLogger.log(
                    InternalLogger.Level.WARN,
                    InternalLogger.Target.USER,
                    { UNSUPPORTED_EVENT_TYPE.format(Locale.US, event::class.java.canonicalName) }
                )
            }
        }
    }

    // endregion

    // region Internal
    private fun handleFlagEvaluationEvent(event: RumFlagEvaluationMessage) {
        (GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor)?.addFeatureFlagEvaluation(
            name = event.flagKey,
            value = event.value
        )
    }

    private fun handleMapLikeEvent(event: Map<*, *>) {
        when (event["type"]) {
            NDK_CRASH_BUS_MESSAGE_TYPE ->
                lateCrashEventHandler.handleNdkCrashEvent(event, dataWriter)

            NDK_CRASH_BEACON_ARM_MESSAGE_TYPE -> armNdkCrashBeacon(event)

            NDK_CRASH_BEACON_MESSAGE_TYPE -> sendNdkCrashBeacon(event)

            LOGGER_ERROR_BUS_MESSAGE_TYPE -> addLoggerError(event)
            LOGGER_ERROR_WITH_STACK_TRACE_MESSAGE_TYPE -> addLoggerErrorWithStacktrace(event)
            WEB_VIEW_INGESTED_NOTIFICATION_MESSAGE_TYPE -> {
                (GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor)?.sendWebViewEvent()
            }

            WEB_VIEW_WITHHELD_EVENT_MESSAGE_TYPE -> {
                val webEvent = event[WEB_VIEW_EVENT_KEY] as? JsonObject
                val writer = withheldEvents
                if (webEvent != null && writer != null) {
                    withRumWriteScope { writer.writeWebEvent(it, webEvent) }
                }
            }

            WEB_VIEW_ERROR_MESSAGE_TYPE -> {
                val sessionId = event[WEB_VIEW_SESSION_ID_KEY] as? String
                val writer = withheldEvents
                if (sessionId != null && writer != null && writer.mayHaveSessionToSettle()) {
                    withRumWriteScope { writer.onWebViewError(sessionId) }
                }
            }

            TELEMETRY_SESSION_REPLAY_SKIP_FRAME -> addSessionReplaySkippedFrame()
            FLUSH_AND_STOP_MONITOR_MESSAGE_TYPE -> {
                (GlobalRumMonitor.get(sdkCore) as? DatadogRumMonitor)?.let {
                    it.stopKeepAliveCallback()
                    it.drainExecutorService()
                }
            }

            else -> {
                sdkCore.internalLogger.log(
                    InternalLogger.Level.WARN,
                    InternalLogger.Target.USER,
                    { UNKNOWN_EVENT_TYPE_PROPERTY_VALUE.format(Locale.US, event["type"]) }
                )
            }
        }
    }

    private fun handleTelemetryEvent(event: InternalTelemetryEvent) {
        val advancedRumMonitor = GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor ?: return
        advancedRumMonitor.sendTelemetryEvent(event)
    }

    @AnyThread
    internal fun enableDebugging(advancedRumMonitor: AdvancedRumMonitor) {
        if (!initialized.get()) {
            InternalLogger.UNBOUND.log(
                InternalLogger.Level.WARN,
                InternalLogger.Target.USER,
                { "$RUM_FEATURE_NOT_YET_INITIALIZED Cannot enable RUM debugging." }
            )
            return
        }
        val context = appContext
        synchronized(debugActivityLifecycleListener) {
            if (context is Application && debugActivityLifecycleListener.get() == null) {
                val listener = UiRumDebugListener(sdkCore, advancedRumMonitor)
                debugActivityLifecycleListener.set(listener)
                context.registerActivityLifecycleCallbacks(listener)
            }
        }
    }

    @AnyThread
    internal fun disableDebugging() {
        val context = appContext
        synchronized(debugActivityLifecycleListener) {
            if (debugActivityLifecycleListener.get() != null && context is Application) {
                val listener = debugActivityLifecycleListener.get()
                context.unregisterActivityLifecycleCallbacks(listener)
                debugActivityLifecycleListener.set(null)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    internal fun consumeLastFatalAnr(rumEventsExecutorService: ExecutorService) {
        val activityManager =
            appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val exitReasons = try {
            // from docs: Returns: a list of ApplicationExitInfo records matching the criteria,
            // sorted in the order from most recent to least recent.
            activityManager.getHistoricalProcessExitReasons(null, 0, 0)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.ERROR,
                InternalLogger.Target.MAINTAINER,
                { FAILED_TO_GET_HISTORICAL_EXIT_REASONS },
                e
            )
            null
        } ?: return
        // FLASHCAT FORK - only the exits of this process: the last view read here, and the RUM state
        // it stands for, are this process's. An ANR of another process of the app (a `:remote`
        // service) would be attached to a view it never had, or get a session of its own in data
        // that process never tracked. Every exit is kept when the name is unknown.
        val processName = currentProcessName()
        val ownExits = if (processName == null) {
            exitReasons
        } else {
            exitReasons.filter { it.processName == processName }
        }
        val anrIndex = ownExits.indexOfFirst { it.reason == ApplicationExitInfo.REASON_ANR }
        if (anrIndex < 0) return
        val lastKnownAnr = ownExits[anrIndex]
        // FLASHCAT FORK - the runs of the same process around the ANR: the one before it bounds when
        // the crashed run started, and none after it means the ANR ended the last run.
        val sameProcess = { info: ApplicationExitInfo -> info.processName == lastKnownAnr.processName }
        val isLastExit = ownExits.subList(0, anrIndex).none(sameProcess)
        val previousExitTimestamp = ownExits.subList(anrIndex + 1, ownExits.size)
            .firstOrNull(sameProcess)?.timestamp

        rumEventsExecutorService.executeSafe("Send fatal ANR", sdkCore.internalLogger) {
            // FLASHCAT FORK - an ANR with no last view is still reported, see DatadogLateCrashReporter.
            lateCrashEventHandler.handleAnrCrash(
                lastKnownAnr,
                (sdkCore as InternalSdkCore).lastViewEvent,
                previousExitTimestamp,
                isLastExit,
                dataWriter
            )
        }
    }

    /**
     * FLASHCAT FORK - draws the session of a crash reported on the next launch that belongs to no
     * session known there, exactly like a new session would be drawn now: kept at the current rate,
     * else kept on error if on-error capture is on (the crash is its error), else not kept.
     */
    internal fun drawSessionForLateCrash(): DatadogLateCrashReporter.CrashSession? {
        val sampling = RumSessionScope.resolveSampling(
            sampleRate,
            configuration.sessionOnError,
            remoteConfigStore?.snapshot(),
            configuration.beforeSampling,
            sdkCore.internalLogger
        )
        return when {
            lateCrashSessionRandom.nextFloat() < sampling.rate.percent() ->
                DatadogLateCrashReporter.CrashSession(
                    UUID.randomUUID().toString(),
                    applicationId,
                    sampling.rate,
                    sampledForError = false
                )
            sampling.onError && withheldEvents != null ->
                DatadogLateCrashReporter.CrashSession(
                    UUID.randomUUID().toString(),
                    applicationId,
                    0f,
                    sampledForError = true
                )
            else -> null
        }
    }

    private var crashQueue: LateCrashQueue? = null
    private var lateCrashExecutor: ScheduledExecutorService? = null

    @Volatile private var crashQueueConsentDenied = false

    @Synchronized
    internal fun lateCrashQueue(): LateCrashQueue? {
        crashQueue?.let { return it }
        val core = sdkCore as InternalSdkCore
        val scope = core.getFeature(Feature.RUM_FEATURE_NAME) ?: return null
        val store = scope.dataStore
        val namespace = UUID.nameUUIDFromBytes(
            "$applicationId:${currentProcessName()}".toByteArray(Charsets.UTF_8)
        )
        val executor = core.createScheduledExecutorService("rum-late-crash").also { lateCrashExecutor = it }
        return LateCrashQueue(
            store,
            "late-crashes-$namespace",
            canWrite = { core.trackingConsent != TrackingConsent.NOT_GRANTED },
            now = { core.timeProvider.getDeviceTimestampMillis() },
            scheduleTimeout = { timeout ->
                val future = executor.schedule(Runnable { timeout() }, 30, TimeUnit.SECONDS)
                val cancel: () -> Unit = {
                    future.cancel(false)
                    Unit
                }
                cancel
            },
            logFailure = { message, error ->
                core.internalLogger.log(
                    InternalLogger.Level.WARN,
                    InternalLogger.Target.MAINTAINER,
                    { message },
                    error
                )
            },
            write = { events, completed ->
                scope.withWriteContext { _, writeScope ->
                    try {
                        writeScope { batch ->
                            try {
                                val writer = dataWriter as? RumDataWriter
                                val allowed = core.trackingConsent != TrackingConsent.NOT_GRANTED
                                completed(
                                    allowed && writer != null && events.all {
                                        writer.writeSerialized(batch, it, EventType.CRASH)
                                    }
                                )
                            } catch (e: Exception) {
                                core.internalLogger.log(
                                    InternalLogger.Level.WARN,
                                    InternalLogger.Target.MAINTAINER,
                                    { "Late crash batch write failed; retaining data for retry" },
                                    e
                                )
                                completed(false)
                            }
                        }
                    } catch (e: Exception) {
                        completed(false)
                    }
                }
            }
        ).also {
            crashQueue = it
            if (crashQueueConsentDenied) it.clear()
        }
    }

    internal fun resumeLateCrashes() {
        lateCrashQueue()?.resume()
    }

    /**
     * Enables the tracking of JankStats for the given activity. This should only be necessary for the
     * initial activity of an application if Datadog is initialized after that activity is created.
     * @param activity the activity to track
     */
    internal fun enableJankStatsTracking(activity: Activity) {
        try {
            @Suppress("UnsafeThirdPartyFunctionCall")
            frameStatesAggregator?.onActivityStarted(activity)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.ERROR,
                InternalLogger.Target.TELEMETRY,
                { FAILED_TO_ENABLE_JANK_STATS_TRACKING_MANUALLY },
                e
            )
        }
    }

    private fun registerTrackingStrategies(appContext: Context) {
        actionTrackingStrategy.register(sdkCore, appContext)
        viewTrackingStrategy.register(sdkCore, appContext)
        longTaskTrackingStrategy.register(sdkCore, appContext)
    }

    private fun unregisterTrackingStrategies(appContext: Context?) {
        actionTrackingStrategy.unregister(appContext)
        viewTrackingStrategy.unregister(appContext)
        longTaskTrackingStrategy.unregister(appContext)
    }

    private fun initializeVitalExecutorService(frequency: VitalsUpdateFrequency) {
        if (frequency == VitalsUpdateFrequency.NEVER) {
            return
        }
        @Suppress("UnsafeThirdPartyFunctionCall") // pool size can't be <= 0
        vitalExecutorService = sdkCore.createScheduledExecutorService("rum-vital")
    }

    private fun initializeCpuVitalMonitor(frequency: VitalsUpdateFrequency) {
        if (frequency == VitalsUpdateFrequency.NEVER) return

        val reader = CpuUsageReader(sdkCore.internalLogger)
        val processInfo = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(processInfo)
        val monitor = CpuUsageMonitor(
            reader::read,
            Runtime.getRuntime().availableProcessors(),
            processInfo.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        )
        cpuVitalMonitor = monitor
        (appContext as? Application)?.let { application ->
            val callback = CpuUsageLifecycleCallbacks(
                vitalExecutorService,
                sdkCore.internalLogger,
                monitor::setForeground
            )
            application.registerActivityLifecycleCallbacks(callback)
            cpuUsageForegroundCallback = callback
        }
        monitor.start(vitalExecutorService, frequency.periodInMs, sdkCore.internalLogger)
        initializeVitalMonitor(
            CPUVitalReader(internalLogger = sdkCore.internalLogger),
            cpuVitalMonitor,
            frequency.periodInMs
        )
    }

    private fun initializeMemoryVitalMonitor(frequency: VitalsUpdateFrequency) {
        if (frequency == VitalsUpdateFrequency.NEVER) return

        memoryVitalMonitor = AggregatingVitalMonitor()
        initializeVitalMonitor(
            MemoryVitalReader(internalLogger = sdkCore.internalLogger),
            memoryVitalMonitor,
            frequency.periodInMs
        )
    }

    private fun initializeFPSVitalMonitor(frequency: VitalsUpdateFrequency): FPSVitalListener? {
        if (frequency == VitalsUpdateFrequency.NEVER) return null

        frameRateVitalMonitor = AggregatingVitalMonitor()
        return FPSVitalListener(frameRateVitalMonitor)
    }

    private fun initializeVitalMonitor(
        vitalReader: VitalReader,
        vitalObserver: VitalObserver,
        periodInMs: Long
    ) {
        val readerRunnable = VitalReaderRunnable(
            sdkCore,
            vitalReader,
            vitalObserver,
            vitalExecutorService,
            periodInMs
        ).apply {
            sdkCore.setContextUpdateReceiver(this)
            rumContextUpdateReceivers += this
        }
        vitalExecutorService.scheduleSafe(
            "Vitals monitoring",
            periodInMs,
            TimeUnit.MILLISECONDS,
            sdkCore.internalLogger,
            readerRunnable
        )
    }

    private fun initializeANRDetector() {
        val detectorRunnable = ANRDetectorRunnable(sdkCore, Handler(Looper.getMainLooper()))
        anrDetectorExecutorService = sdkCore.createSingleThreadExecutorService("rum-anr-detection")
        anrDetectorExecutorService?.executeSafe(
            "ANR detection",
            sdkCore.internalLogger,
            detectorRunnable
        )
        anrDetectorRunnable = detectorRunnable
    }

    /**
     * FLASHCAT FORK - a native crash cannot ask anything at the crash, so the NDK feature arms its
     * signal handler ahead of it with what RUM says: beacons are off without RUM's own, or when the
     * console turned them off.
     */
    private fun notifyNdkCrashBeacon() {
        sdkCore.getFeature(Feature.NDK_CRASH_REPORTS_FEATURE_NAME)?.sendEvent(
            mapOf("type" to "ndk_crash_beacon_config_changed")
        )
    }

    private fun armNdkCrashBeacon(event: Map<*, *>) {
        @Suppress("UNCHECKED_CAST")
        val onArm = event["onArm"] as? (Boolean, Int) -> Unit ?: return
        val beacon = crashBeacon
        if (beacon == null) {
            onArm(false, CrashBeacon.DEFAULT_TIMEOUT_MS)
        } else {
            val (enabled, timeoutMs) = beacon.armState()
            onArm(enabled, timeoutMs)
        }
    }

    /**
     * FLASHCAT FORK - sends the beacon of a native crash, on the NDK feature's beacon thread while
     * the crashed thread waits. The crash report was written first, so its id goes back through
     * `onCrashId` before anything is sent, and the outcome through `onResult`.
     */
    @Suppress("ReturnCount")
    private fun sendNdkCrashBeacon(event: Map<*, *>) {
        val beacon = crashBeacon ?: return
        val internalCore = sdkCore as? InternalSdkCore ?: return
        val crashType = event["crashType"] as? String ?: return
        val message = event["message"] as? String ?: return
        val stack = event["stack"] as? String ?: ""
        val crashTimeMs = event["crashTimeMs"] as? Long ?: return
        val timeSinceAppStartMs = event["timeSinceAppStartMs"] as? Long ?: return

        @Suppress("UNCHECKED_CAST")
        val onCrashId = event["onCrashId"] as? (String) -> Unit ?: return

        @Suppress("UNCHECKED_CAST")
        val onResult = event["onResult"] as? (String, String, Long) -> Unit ?: return

        @Suppress("UNCHECKED_CAST")
        val onDispatch = event["onDispatch"] as? (Long) -> Unit ?: {}

        val result = beacon.send(
            datadogContext = { internalCore.getDatadogContext(withFeatureContexts = setOf(Feature.RUM_FEATURE_NAME)) },
            crashType = crashType,
            message = message,
            stack = stack,
            sourceType = "ndk",
            crashTimeMs = crashTimeMs,
            timeSinceAppStartMs = timeSinceAppStartMs,
            onCrashId = onCrashId,
            onDispatch = onDispatch,
            // The signal handler started waiting before this thread was even woken.
            waitMarginMs = NATIVE_WAIT_MARGIN_MS,
            waitTimeoutMs = event["waitTimeoutMs"] as? Long
        ) ?: return
        onResult(beacon.crashId, result.beacon.status, result.beacon.duration ?: 0L)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun addJvmCrash(crashEvent: JvmCrash.Rum) {
        val monitor = GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor ?: return
        val now = Time()
        val beacon = crashBeacon
        val reservation = beacon?.reserve()
        val pending = if (beacon != null && reservation != null) {
            jvmCrashPersistence.begin(beacon.crashId, beacon.timeoutMs())
        } else {
            null
        }
        var result: CrashBeacon.Result? = null
        try {
            // Enqueue the complete crash FIRST, with a stable id. Merely enqueueing is not proof
            // of persistence: onWritten observes the actual batch writer's successful return.
            monitor.addCrash(
                crashEvent.message,
                RumErrorSource.SOURCE,
                crashEvent.throwable,
                crashEvent.threads,
                eventTime = now,
                errorId = pending?.id
            )
            if (pending == null || beacon == null) return
            val report = pending.awaitReport() ?: return
            val internalCore = sdkCore as? InternalSdkCore ?: return
            val error = report.getAsJsonObject("error")
            val reportContext = JvmCrashPersistence.rumContext(report)
            result = beacon.send(
                datadogContext = { jvmCrashBeaconContext(internalCore, reportContext) },
                crashType = crashEvent.throwable.javaClass.let { it.canonicalName ?: it.name },
                message = crashEvent.message,
                stack = crashStack(crashEvent),
                crashTimeMs = now.timestamp,
                timeSinceAppStartMs = error.get("time_since_app_start").asLong,
                waitTimeoutMs = (pending.remainingMs() - JVM_BEACON_RESULT_MARGIN_MS).coerceAtLeast(0),
                reservation = reservation,
                persistedDate = report.get("date").asLong,
                persistedForeground = report.getAsJsonObject("view").get("in_foreground")?.asBoolean
            )
        } catch (_: Throwable) {
            // Never enqueue another copy. A failed/slow write skips networking; a failed beacon
            // cannot remove the complete report already written by normal RUM persistence.
        } finally {
            if (pending != null) finishJvmCrash(pending, result?.beacon)
        }
    }

    /**
     * The stack the full report stores: the crashed thread's, already formatted by the exception
     * handler, so a crash out of memory does not format it again. A failure must not cost the beacon.
     */
    @Suppress("TooGenericExceptionCaught")
    internal fun crashStack(crashEvent: JvmCrash.Rum): String = try {
        crashEvent.threads.firstOrNull { it.crashed }?.stack ?: crashEvent.throwable.loggableStackTrace()
    } catch (_: Throwable) {
        ""
    }

    /**
     * FLASHCAT FORK - the context a JVM crash's beacon is sent with: the RUM context of the
     * persisted report, plus whether the live session (read with the RUM feature context, which is
     * only included when asked for) is kept only on error.
     */
    internal fun jvmCrashBeaconContext(internalCore: InternalSdkCore, reportContext: RumContext): DatadogContext? =
        internalCore.getDatadogContext(withFeatureContexts = setOf(Feature.RUM_FEATURE_NAME))?.let { context ->
            context.copy(
                featuresContext = context.featuresContext +
                    (Feature.RUM_FEATURE_NAME to reportContext.withSampledForErrorOf(context).toMap())
            )
        }

    @Suppress("TooGenericExceptionCaught")
    private fun finishJvmCrash(pending: JvmCrashPersistence.Pending, result: ErrorEvent.Beacon?) {
        if (result == null) {
            jvmCrashPersistence.finish(pending, null)
            return
        }
        try {
            // Outcome I/O uses the existing worker and the remaining budget too. A slow disk must
            // not block the crashed thread indefinitely after the HTTP timeout has already elapsed.
            (sdkCore as InternalSdkCore).getPersistenceExecutorService().execute {
                jvmCrashPersistence.finish(pending, result)
            }
            pending.finished.await(pending.remainingMs(), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            jvmCrashPersistence.finish(pending, null)
        }
    }

    private fun addLoggerError(loggerErrorEvent: Map<*, *>) {
        val throwable = loggerErrorEvent[EVENT_THROWABLE_PROPERTY] as? Throwable
        val message = loggerErrorEvent[EVENT_MESSAGE_PROPERTY] as? String

        @Suppress("UNCHECKED_CAST")
        val attributes = loggerErrorEvent[EVENT_ATTRIBUTES_PROPERTY] as? Map<String, Any?>

        if (message == null) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.WARN,
                listOf(InternalLogger.Target.USER, InternalLogger.Target.TELEMETRY),
                { LOG_ERROR_EVENT_MISSING_MANDATORY_FIELDS }
            )
            return
        }

        (GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor)?.addError(
            message,
            RumErrorSource.LOGGER,
            throwable,
            attributes ?: emptyMap()
        )
    }

    private fun addLoggerErrorWithStacktrace(loggerErrorEvent: Map<*, *>) {
        val stacktrace = loggerErrorEvent[EVENT_STACKTRACE_PROPERTY] as? String
        val message = loggerErrorEvent[EVENT_MESSAGE_PROPERTY] as? String

        @Suppress("UNCHECKED_CAST")
        val attributes = loggerErrorEvent[EVENT_ATTRIBUTES_PROPERTY] as? Map<String, Any?>

        if (message == null) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.WARN,
                listOf(InternalLogger.Target.USER, InternalLogger.Target.TELEMETRY),
                { LOG_ERROR_WITH_STACKTRACE_EVENT_MISSING_MANDATORY_FIELDS }
            )
            return
        }

        (GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor)?.addErrorWithStacktrace(
            message,
            RumErrorSource.LOGGER,
            stacktrace,
            attributes ?: emptyMap()
        )
    }

    private fun addSessionReplaySkippedFrame() {
        (GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor)?.addSessionReplaySkippedFrame()
    }

    /**
     * Claims the right to report an app launch from a host framework fallback.
     *
     * The native detector is authoritative whenever it can see the launch: it fires from the
     * first Activity's pre-create, which always precedes any frame a host framework could
     * render. So a host may call in unconditionally - it only wins when the detector never saw
     * the launch, which is exactly the case the fallback exists for. The second latch keeps
     * several engines in the same process from each reporting the same launch.
     */
    internal fun claimAppLaunchFallback(): Boolean {
        if (appStartupDetectedNatively.get()) return false
        return appLaunchFallbackReported.compareAndSet(false, true)
    }

    private fun initRumAppStartupDetector() {
        rumAppStartupDetector = RumAppStartupDetector.create(
            application = appContext.applicationContext as Application,
            sdkCore = sdkCore as InternalSdkCore,
            listener = object : RumAppStartupDetector.Listener {
                private val rumFirstDrawTimeReporter = RumFirstDrawTimeReporter.create(sdkCore = sdkCore)

                override fun onAppStartupDetected(scenario: RumStartupScenario) {
                    val activity = scenario.activity.get() ?: return
                    val rumMonitor = (GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor) ?: return

                    // Recorded only once we know this detection will actually be reported: a
                    // detection we cannot report must not lock out the fallback.
                    appStartupDetectedNatively.set(true)

                    rumMonitor.sendAppStartEvent(scenario)

                    val callback = object : RumFirstDrawTimeReporter.Callback {
                        override fun onFirstFrameDrawn(timestampNs: Long) {
                            val durationNs = timestampNs - scenario.initialTime.nanoTime
                            val info = RumTTIDInfo(
                                scenario = scenario,
                                durationNs = durationNs
                            )

                            rumMonitor.sendTTIDEvent(info)
                        }
                    }

                    rumFirstDrawTimeReporter.subscribeToFirstFrameDrawn(
                        activity = activity,
                        callback = callback
                    )
                }
            }
        )
    }

    /**
     * FLASHCAT FORK - prepares the crash beacon, so a crash only has to send it. Best-effort like
     * the remote configuration: without the SDK context, crashes are reported on the next launch
     * only, as before.
     */
    private fun createCrashBeacon(): CrashBeacon? {
        if (!configuration.crashBeaconEnabled) return null
        val context = (sdkCore as? InternalSdkCore)?.getDatadogContext() ?: return null
        val intakeUrl = configuration.customEndpointUrl ?: (context.site.intakeEndpoint + RUM_INTAKE_PATH)
        return CrashBeacon(
            url = CrashBeacon.buildUrl(intakeUrl, context.clientToken),
            applicationId = applicationId,
            callFactory = sdkCore.createOkHttpCallFactory(),
            executor = sdkCore.createSingleThreadExecutorService("rum-crash-beacon"),
            internalLogger = sdkCore.internalLogger,
            configuration = remoteConfigStore?.crashBeaconConfiguration ?: CrashBeacon.Configuration(),
            hasCustomErrorEventMapper = configuration.errorEventMapper !is NoOpEventMapper<*>,
            isInForeground = {
                val info = ActivityManager.RunningAppProcessInfo()
                ActivityManager.getMyMemoryState(info)
                CrashBeacon.isUserVisible(info.importance)
            }
        )
    }

    /**
     * FLASHCAT FORK - begins keeping the console's configuration fresh.
     *
     * Everything about it is best-effort: if the SDK context is not readable yet, or storage is
     * unavailable, the app simply keeps the values it was initialised with. Nothing here
     * may delay initialisation or interrupt collection.
     */
    private fun startRemoteConfiguration(appContext: Context) {
        if (!configuration.remoteConfigurationEnabled) return

        val context = (sdkCore as? InternalSdkCore)?.getDatadogContext() ?: return
        val intakeUrl = configuration.customEndpointUrl ?: (context.site.intakeEndpoint + RUM_INTAKE_PATH)

        val store = RemoteConfigStore(
            appContext = appContext,
            storeKey = RemoteConfigStore.buildStoreKey(
                context = context,
                intakeUrl = intakeUrl,
                applicationId = applicationId
            ),
            internalLogger = sdkCore.internalLogger,
            onCrashBeaconConfigurationChanged = ::notifyNdkCrashBeacon
        )
        remoteConfigStore = store

        remoteConfigController = RemoteConfigController(
            sdkCore = sdkCore,
            configUrl = RemoteConfigController.buildConfigUrl(
                intakeUrl = intakeUrl,
                clientToken = context.clientToken,
                env = context.env,
                appVersion = context.version,
                sdkVersion = context.sdkVersion,
                source = context.source
            ),
            store = store,
            initialSessionSampleRate = sampleRate,
            initialSessionOnError = configuration.sessionOnError,
            callFactory = sdkCore.createOkHttpCallFactory(),
            executor = sdkCore.createScheduledExecutorService("rum-remote-config"),
            // Looked up when it fires rather than captured now: the monitor is registered after
            // features are initialised, and by the time a response comes back it is there.
            restartSession = {
                (GlobalRumMonitor.get(sdkCore) as? AdvancedRumMonitor)?.resetSession()
            }
        ).also { controller ->
            controller.start()

            // An app in the background may not run another session for hours. Asking again on the
            // way back to the foreground — when the console allows it — is what makes the
            // console's change land soon after someone reopens the app, and it costs the app no
            // code of its own.
            (appContext as? Application)?.let { application ->
                val callback = ProcessForegroundCallback(onForeground = { controller.refreshIfStale() })
                application.registerActivityLifecycleCallbacks(callback)
                remoteConfigForegroundCallback = callback
            }
        }
    }

    // FLASHCAT FORK - the independent active sender must never abort Rum.enable.
    @SuppressLint("RestrictedApi")
    internal fun startActiveBeacon() {
        try {
            startActiveBeaconUnsafe()
        } catch (e: Exception) {
            stopActiveBeacon()
            sdkCore.internalLogger.log(
                InternalLogger.Level.WARN,
                InternalLogger.Target.MAINTAINER,
                { "Unable to start the active beacon; active reporting is disabled." },
                e
            )
        }
    }

    @SuppressLint("RestrictedApi")
    private fun stopActiveBeacon() {
        activeBeaconForegroundListener?.let { ForegroundStateTracker.removeListener(it) }
        activeBeaconForegroundListener = null
        activeBeaconUserListener?.let { (sdkCore as? InternalSdkCore)?.removeUserInfoListener(it) }
        activeBeaconUserListener = null
        activeBeaconController?.stop()
        activeBeaconController = null
    }

    @SuppressLint("RestrictedApi")
    private fun startActiveBeaconUnsafe() {
        val core = sdkCore as? InternalSdkCore ?: return
        val context = core.getDatadogContext() ?: return
        val intake = configuration.customEndpointUrl ?: (context.site.intakeEndpoint + RUM_INTAKE_PATH)
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName() ?: "pid-${android.os.Process.myPid()}"
        } else {
            val manager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            manager?.runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
                ?: "pid-${android.os.Process.myPid()}"
        }
        if (!configuration.trackActiveDevices) {
            // A disabled feature cannot hear a later consent withdrawal; remove its old queue now.
            val name = ActiveBeaconController.storeName(core.name, applicationId, intake, processName)
            core.getPersistenceExecutorService().executeSafe("clear disabled active beacon", sdkCore.internalLogger) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        appContext.deleteSharedPreferences(name)
                    } else {
                        appContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().apply()
                    }
                } catch (e: SecurityException) {
                    sdkCore.internalLogger.log(
                        InternalLogger.Level.WARN,
                        InternalLogger.Target.MAINTAINER,
                        { "Unable to clear disabled active beacon storage." },
                        e
                    )
                } catch (e: IllegalStateException) {
                    sdkCore.internalLogger.log(
                        InternalLogger.Level.WARN,
                        InternalLogger.Target.MAINTAINER,
                        { "Unable to clear disabled active beacon storage." },
                        e
                    )
                }
            }
            return
        }
        try {
            ActiveBeaconController.buildEndpoint(intake)
        } catch (e: IllegalArgumentException) {
            sdkCore.internalLogger.log(
                InternalLogger.Level.WARN,
                InternalLogger.Target.MAINTAINER,
                { "The active beacon endpoint is invalid; active reporting is disabled." },
                e
            )
            return
        }
        val executor = core.createScheduledExecutorService("rum-active-beacon")
        val controller = try {
            ActiveBeaconController(
                core, context, appContext, applicationId, intake, configuration.trackAnonymousUser,
                executor, core.createOkHttpCallFactory(), processName
            )
        } catch (e: Exception) {
            executor.shutdownNow()
            throw e
        }
        activeBeaconController = controller
        val listener: (UserInfo, TrackingConsent) -> Unit = controller::onUserInfo
        activeBeaconUserListener = listener
        core.addUserInfoListener(listener)
        // addListener delivers the current state, which starts the first trigger in the foreground.
        (appContext as? Application)?.let { application ->
            ForegroundStateTracker.register(application)
            val foregroundListener: (Boolean) -> Unit = controller::onForeground
            activeBeaconForegroundListener = foregroundListener
            ForegroundStateTracker.addListener(foregroundListener)
        }
    }

    // endregion

    internal data class Configuration(
        val customEndpointUrl: String?,
        val sampleRate: Float,
        val telemetrySampleRate: Float,
        val telemetryConfigurationSampleRate: Float,
        val userActionTracking: Boolean,
        val touchTargetExtraAttributesProviders: List<ViewAttributesProvider>,
        val interactionPredicate: InteractionPredicate,
        val viewTrackingStrategy: ViewTrackingStrategy?,
        val longTaskTrackingStrategy: TrackingStrategy?,
        val viewEventMapper: EventMapper<ViewEvent>,
        val errorEventMapper: EventMapper<ErrorEvent>,
        val resourceEventMapper: EventMapper<ResourceEvent>,
        val actionEventMapper: EventMapper<ActionEvent>,
        val longTaskEventMapper: EventMapper<LongTaskEvent>,
        val vitalOperationStepEventMapper: EventMapper<VitalOperationStepEvent>,
        val vitalAppLaunchEventMapper: EventMapper<VitalAppLaunchEvent>,
        val telemetryConfigurationMapper: EventMapper<TelemetryConfigurationEvent>,
        val backgroundEventTracking: Boolean,
        val trackFrustrations: Boolean,
        val trackNonFatalAnrs: Boolean,
        val vitalsMonitorUpdateFrequency: VitalsUpdateFrequency,
        val sessionListener: RumSessionListener,
        val initialResourceIdentifier: InitialResourceIdentifier,
        val lastInteractionIdentifier: LastInteractionIdentifier?,
        val slowFramesConfiguration: SlowFramesConfiguration?,
        val composeActionTrackingStrategy: ActionTrackingStrategy,
        val additionalConfig: Map<String, Any>,
        val trackAnonymousUser: Boolean,
        val rumSessionTypeOverride: RumSessionType?,
        val collectAccessibility: Boolean,
        val disableJankStats: Boolean,
        val insightsCollector: InsightsCollector,
        // FLASHCAT FORK - opt in to taking the sampling rates from the console.
        val remoteConfigurationEnabled: Boolean = false,
        // FLASHCAT FORK - the host application's last word on the session draw, consulted after
        // the console's rate. Null unless the app set one.
        val beforeSampling: BeforeSamplingCallback? = null,
        // FLASHCAT FORK - keep, withheld until they report an error, the sessions the session
        // sample rate does not keep.
        val sessionOnError: Boolean = false,
        // FLASHCAT FORK - the same for the replay of a collected session the replay rate does not
        // keep.
        val sessionReplayOnError: Boolean = false,
        // FLASHCAT FORK - crash beacon, opt-in for both JVM and native crashes.
        val crashBeaconEnabled: Boolean = false,
        val trackActiveDevices: Boolean = true
    )

    internal companion object {
        /**
         * The stop is usually called on the main thread, and the core's own shutdown already waits
         * up to three seconds: together with the Session Replay's wait this keeps a stop well under
         * the five seconds of an ANR. A release still queued after it is lost, like any queued event.
         */
        private const val STOP_DRAIN_WAIT_MS = 500L
        internal const val STOP_DRAIN_FAILED_MESSAGE =
            "Could not wait for the withheld session to be settled before the SDK stopped."

        // FLASHCAT FORK - sent by the WebView feature: an event of a WebView in a withheld session,
        // and an error raised in a WebView of a collected one.
        internal const val WEB_VIEW_WITHHELD_EVENT_MESSAGE_TYPE = "web_view_withheld_event"
        internal const val WEB_VIEW_ERROR_MESSAGE_TYPE = "web_view_error"
        internal const val WEB_VIEW_EVENT_KEY = "event"
        internal const val WEB_VIEW_SESSION_ID_KEY = "sessionId"

        internal const val NDK_CRASH_BUS_MESSAGE_TYPE = "ndk_crash"

        private const val JVM_BEACON_RESULT_MARGIN_MS = 100L

        // FLASHCAT FORK - sent by the NDK feature, see NdkCrashBeacon.
        internal const val NDK_CRASH_BEACON_ARM_MESSAGE_TYPE = "ndk_crash_beacon_arm"
        internal const val NDK_CRASH_BEACON_MESSAGE_TYPE = "ndk_crash_beacon"
        private const val NATIVE_WAIT_MARGIN_MS = 250L
        internal const val LOGGER_ERROR_BUS_MESSAGE_TYPE = "logger_error"
        internal const val LOGGER_ERROR_WITH_STACK_TRACE_MESSAGE_TYPE = "logger_error_with_stacktrace"
        internal const val WEB_VIEW_INGESTED_NOTIFICATION_MESSAGE_TYPE = "web_view_ingested_notification"
        internal const val TELEMETRY_SESSION_REPLAY_SKIP_FRAME = "sr_skipped_frame"
        internal const val FLUSH_AND_STOP_MONITOR_MESSAGE_TYPE = "flush_and_stop_monitor"

        internal val RUM_TTL_24H = TimeUnit.HOURS.toMillis(24)
        internal const val ALL_IN_SAMPLE_RATE: Float = 100f
        internal const val DEFAULT_SAMPLE_RATE: Float = 100f
        internal const val DEFAULT_TELEMETRY_SAMPLE_RATE: Float = 20f
        internal const val DEFAULT_TELEMETRY_CONFIGURATION_SAMPLE_RATE: Float = 20f
        internal const val DEFAULT_LONG_TASK_THRESHOLD_MS = 100L
        internal const val DD_TELEMETRY_CONFIG_SAMPLE_RATE_TAG =
            "_dd.telemetry.configuration_sample_rate"

        internal val DEFAULT_RUM_CONFIG = Configuration(
            customEndpointUrl = null,
            sampleRate = DEFAULT_SAMPLE_RATE,
            telemetrySampleRate = DEFAULT_TELEMETRY_SAMPLE_RATE,
            telemetryConfigurationSampleRate = DEFAULT_TELEMETRY_CONFIGURATION_SAMPLE_RATE,
            userActionTracking = true,
            touchTargetExtraAttributesProviders = emptyList(),
            interactionPredicate = NoOpInteractionPredicate(),
            viewTrackingStrategy = ActivityViewTrackingStrategy(false),
            longTaskTrackingStrategy = MainLooperLongTaskStrategy(DEFAULT_LONG_TASK_THRESHOLD_MS),
            viewEventMapper = NoOpEventMapper(),
            errorEventMapper = NoOpEventMapper(),
            resourceEventMapper = NoOpEventMapper(),
            actionEventMapper = NoOpEventMapper(),
            longTaskEventMapper = NoOpEventMapper(),
            vitalOperationStepEventMapper = NoOpEventMapper(),
            vitalAppLaunchEventMapper = NoOpEventMapper(),
            telemetryConfigurationMapper = NoOpEventMapper(),
            backgroundEventTracking = false,
            trackFrustrations = true,
            trackNonFatalAnrs = isTrackNonFatalAnrsEnabledByDefault(),
            vitalsMonitorUpdateFrequency = VitalsUpdateFrequency.AVERAGE,
            sessionListener = NoOpRumSessionListener(),
            initialResourceIdentifier = TimeBasedInitialResourceIdentifier(),
            lastInteractionIdentifier = TimeBasedInteractionIdentifier(),
            composeActionTrackingStrategy = NoOpActionTrackingStrategy(),
            additionalConfig = emptyMap(),
            trackAnonymousUser = true,
            slowFramesConfiguration = SlowFramesConfiguration.DEFAULT,
            rumSessionTypeOverride = null,
            collectAccessibility = false,
            disableJankStats = false,
            insightsCollector = NoOpInsightsCollector()
        )

        internal const val EVENT_MESSAGE_PROPERTY = "message"
        internal const val EVENT_THROWABLE_PROPERTY = "throwable"
        internal const val EVENT_ATTRIBUTES_PROPERTY = "attributes"
        internal const val EVENT_STACKTRACE_PROPERTY = "stacktrace"

        internal const val UNSUPPORTED_EVENT_TYPE =
            "RUM feature receive an event of unsupported type=%s."
        internal const val UNKNOWN_EVENT_TYPE_PROPERTY_VALUE =
            "RUM feature received an event with unknown value of \"type\" property=%s."
        internal const val FAILED_TO_GET_HISTORICAL_EXIT_REASONS =
            "Couldn't get historical exit reasons"
        internal const val LOG_ERROR_EVENT_MISSING_MANDATORY_FIELDS =
            "RUM feature received a log event" +
                " where mandatory message field is either missing or has a wrong type."
        internal const val LOG_ERROR_WITH_STACKTRACE_EVENT_MISSING_MANDATORY_FIELDS =
            "RUM feature received a log event with stacktrace" +
                " where mandatory message field is either missing or has a wrong type."
        internal const val DEVELOPER_MODE_SAMPLE_RATE_CHANGED_MESSAGE =
            "Developer mode enabled, setting RUM sample rate to 100%."
        internal const val SLOW_FRAMES_MONITORING_ENABLED_MESSAGE =
            "Slow frames monitoring enabled."
        internal const val SLOW_FRAMES_MONITORING_DISABLED_MESSAGE =
            "Slow frames monitoring disabled."

        // FLASHCAT FORK - where the RUM intake lives under a site host; the configuration endpoint
        // sits beside it, which is also how the private-deployment nginx template is laid out.
        internal const val RUM_INTAKE_PATH = "/api/v2/rum"

        internal const val RUM_FEATURE_NOT_YET_INITIALIZED =
            "RUM feature is not initialized yet, you need to register it with a" +
                " SDK instance by calling SdkCore#registerFeature method."
        internal const val FAILED_TO_ENABLE_JANK_STATS_TRACKING_MANUALLY =
            "Manually enabling JankStats tracking threw an exception."

        private fun provideUserTrackingStrategy(
            touchTargetExtraAttributesProviders: Array<ViewAttributesProvider>,
            interactionPredicate: InteractionPredicate,
            composeActionTrackingStrategy: ActionTrackingStrategy,
            buildSdkVersionProvider: BuildSdkVersionProvider,
            internalLogger: InternalLogger
        ): UserActionTrackingStrategy {
            val gesturesTracker =
                provideGestureTracker(
                    customProviders = touchTargetExtraAttributesProviders,
                    interactionPredicate = interactionPredicate,
                    composeActionTrackingStrategy = composeActionTrackingStrategy,
                    internalLogger = internalLogger
                )
            return if (buildSdkVersionProvider.isAtLeastQ) {
                UserActionTrackingStrategyApi29(gesturesTracker)
            } else {
                UserActionTrackingStrategyLegacy(gesturesTracker)
            }
        }

        private fun provideGestureTracker(
            customProviders: Array<ViewAttributesProvider>,
            interactionPredicate: InteractionPredicate,
            composeActionTrackingStrategy: ActionTrackingStrategy,
            internalLogger: InternalLogger
        ): DatadogGesturesTracker {
            val defaultProviders = arrayOf(JetpackViewAttributesProvider())
            val providers = customProviders + defaultProviders
            return DatadogGesturesTracker(
                providers,
                interactionPredicate,
                composeActionsTrackingStrategy = composeActionTrackingStrategy,
                internalLogger
            )
        }

        internal fun isTrackNonFatalAnrsEnabledByDefault(
            buildSdkVersionProvider: BuildSdkVersionProvider = BuildSdkVersionProvider.DEFAULT
        ): Boolean {
            return !buildSdkVersionProvider.isAtLeastR
        }
    }
}
