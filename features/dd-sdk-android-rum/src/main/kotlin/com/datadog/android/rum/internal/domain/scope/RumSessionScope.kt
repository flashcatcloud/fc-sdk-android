/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.domain.scope

import androidx.annotation.WorkerThread
import com.datadog.android.api.InternalLogger
import com.datadog.android.api.context.DatadogContext
import com.datadog.android.api.feature.EventWriteScope
import com.datadog.android.api.feature.Feature
import com.datadog.android.api.storage.DataWriter
import com.datadog.android.api.storage.NoOpDataWriter
import com.datadog.android.core.InternalSdkCore
import com.datadog.android.core.internal.net.FirstPartyHostHeaderTypeResolver
import com.datadog.android.internal.profiling.ProfilerStopEvent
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
import com.datadog.android.rum.internal.remoteconfig.decodeCustomValues
import com.datadog.android.rum.internal.startup.RumSessionScopeStartupManager
import com.datadog.android.rum.internal.utils.percent
import com.datadog.android.rum.internal.vitals.VitalMonitor
import com.datadog.android.rum.metric.interactiontonextview.LastInteractionIdentifier
import com.datadog.android.rum.metric.networksettled.InitialResourceIdentifier
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@Suppress("LongParameterList")
internal class RumSessionScope(
    override val parentScope: RumScope,
    private val sdkCore: InternalSdkCore,
    private val sessionEndedMetricDispatcher: SessionMetricDispatcher,
    internal val sampleRate: Float,
    internal val backgroundTrackingEnabled: Boolean,
    trackFrustrations: Boolean,
    viewChangedListener: RumViewChangedListener?,
    internal val firstPartyHostHeaderTypeResolver: FirstPartyHostHeaderTypeResolver,
    cpuVitalMonitor: VitalMonitor,
    memoryVitalMonitor: VitalMonitor,
    frameRateVitalMonitor: VitalMonitor,
    private val sessionListener: RumSessionListener?,
    applicationDisplayed: Boolean,
    networkSettledResourceIdentifier: InitialResourceIdentifier,
    lastInteractionIdentifier: LastInteractionIdentifier?,
    slowFramesListener: SlowFramesListener?,
    accessibilitySnapshotManager: AccessibilitySnapshotManager,
    batteryInfoProvider: InfoProvider<BatteryInfo>,
    displayInfoProvider: InfoProvider<DisplayInfo>,
    private val sessionInactivityNanos: Long = DEFAULT_SESSION_INACTIVITY_NS,
    private val sessionMaxDurationNanos: Long = DEFAULT_SESSION_MAX_DURATION_NS,
    rumSessionTypeOverride: RumSessionType?,
    private val rumSessionScopeStartupManagerFactory: () -> RumSessionScopeStartupManager,
    insightsCollector: InsightsCollector,
    // FLASHCAT FORK - rates the console can change without the app shipping a new release. Null
    // when the app did not opt in, which is what keeps this whole path inert by default.
    private val remoteConfig: RemoteConfigStore? = null,
    // FLASHCAT FORK - fired after each draw, so the stored configuration is re-fetched on the only
    // rhythm that can matter: a changed value can only apply to the next session anyway.
    private val onSessionDrawn: () -> Unit = {},
    // FLASHCAT FORK - the host application's last word on the draw, consulted after the console's
    // rate. Null unless the app set one.
    private val beforeSampling: BeforeSamplingCallback? = null,
    // FLASHCAT FORK - whether the host application has asked for this user's sessions to be
    // collected regardless of the rates. Passed in rather than owned here because it outlives any
    // one session: the application asked for the user, not for whichever session happened to be
    // running when it asked. [RumApplicationScope] holds it and hands it to every session it makes.
    internal var forcedSession: Boolean = false,
    // FLASHCAT FORK - where a session kept only on error holds its events until it reports one.
    // Null where there is nothing to buffer with, and then no session is drawn on error.
    private val withheldEvents: WithheldEventWriter? = null,
    // FLASHCAT FORK - the init values of `sessionOnError` and `sessionReplayOnError`; the console's
    // values win over them.
    private val sessionOnError: Boolean = false,
    private val sessionReplayOnError: Boolean = false
) : RumScope {

    // FLASHCAT FORK - the rate the current session's events report as their configured sample
    // rate. It is the rate the draw actually used - the console's where it set one, the app's hook
    // where that had the last word - rather than whatever was passed to init, so that anything
    // extrapolating from it lands on the population the session was drawn from. A forced session is
    // the one case where the two part company: see `renewSession`.
    internal var effectiveSampleRate: Float = sampleRate

    // FLASHCAT FORK - the configuration the current session was drawn under, so its events can
    // report the rates and the settings version that actually decided them. Null when the app did
    // not opt in: events then keep reporting the init values, which in that case are the values
    // the draw used anyway.
    internal var drawnConfiguration: DrawnConfiguration? = null
        private set

    internal var sessionId = RumContext.NULL_UUID
    internal var sessionState: State = State.NOT_TRACKED

    // FLASHCAT FORK - whether the current session is kept only because of `sessionOnError`. Unlike
    // [State.WITHHELD] it stays true once the session has reported its error, so what is stored can
    // be told apart from a plainly sampled session - its detail only starts where the buffer reached.
    internal var sampledForError: Boolean = false
        private set

    // FLASHCAT FORK - the replay switch the current session was drawn under. Session Replay draws
    // the replay itself and decides from this whether a replay it did not keep is kept on error.
    private var replayOnError: Boolean = false

    // FLASHCAT FORK - whether the current session is a collected one whose replay may be kept on
    // error: its end is reported to the buffer like a withheld session's, so Session Replay hears
    // what became of the replay it holds.
    private var replayWatched: Boolean = false

    private var startReason: StartReason = StartReason.USER_APP_LAUNCH
    internal var isActive: Boolean = true
    private val sessionStartNs = AtomicLong(elapsedRealtimeNs())

    private val lastUserInteractionNs = AtomicLong(0L)

    private val random = SecureRandom()

    private val noOpWriter = NoOpDataWriter<Any>()

    private var rumSessionScopeStartupManager: RumSessionScopeStartupManager? = null

    @Suppress("LongParameterList")
    internal var childScope: RumViewManagerScope? = RumViewManagerScope(
        parentScope = this,
        sdkCore = sdkCore,
        sessionEndedMetricDispatcher = sessionEndedMetricDispatcher,
        backgroundTrackingEnabled = backgroundTrackingEnabled,
        trackFrustrations = trackFrustrations,
        viewChangedListener = viewChangedListener,
        firstPartyHostHeaderTypeResolver = firstPartyHostHeaderTypeResolver,
        cpuVitalMonitor = cpuVitalMonitor,
        memoryVitalMonitor = memoryVitalMonitor,
        frameRateVitalMonitor = frameRateVitalMonitor,
        applicationDisplayed = applicationDisplayed,
        sampleRate = sampleRate,
        initialResourceIdentifier = networkSettledResourceIdentifier,
        slowFramesListener = slowFramesListener,
        lastInteractionIdentifier = lastInteractionIdentifier,
        rumSessionTypeOverride = rumSessionTypeOverride,
        accessibilitySnapshotManager = accessibilitySnapshotManager,
        batteryInfoProvider = batteryInfoProvider,
        displayInfoProvider = displayInfoProvider,
        insightsCollector = insightsCollector
    )

    internal val activeView: RumViewScope?
        get() = if (isActive() && childScope != null) {
            childScope?.activeView
        } else {
            null
        }

    enum class State(val asString: String) {
        NOT_TRACKED("NOT_TRACKED"),
        TRACKED("TRACKED"),

        // FLASHCAT FORK - collected but withheld until the session reports an error, at which point
        // it becomes TRACKED. Nothing of it reaches the intake before then, so to everything outside
        // RUM - and to the host application - it reads as not tracked.
        WITHHELD("WITHHELD"),
        EXPIRED("EXPIRED");

        companion object {
            fun fromString(string: String?): State? {
                return values().firstOrNull { it.asString == string }
            }
        }
    }

    enum class StartReason(val asString: String) {
        USER_APP_LAUNCH("user_app_launch"),
        INACTIVITY_TIMEOUT("inactivity_timeout"),
        MAX_DURATION("max_duration"),
        BACKGROUND_LAUNCH("background_launch"),
        PREWARM("prewarm"),
        FROM_NON_INTERACTIVE_SESSION("from_non_interactive_session"),
        EXPLICIT_STOP("explicit_stop")
        ;

        companion object {
            fun fromString(string: String?): StartReason? {
                return values().firstOrNull { it.asString == string }
            }
        }
    }

    // region RumScope

    @WorkerThread
    override fun handleEvent(
        event: RumRawEvent,
        datadogContext: DatadogContext,
        writeScope: EventWriteScope,
        writer: DataWriter<Any>
    ): RumScope? {
        val now = elapsedRealtimeNs()
        if (event is RumRawEvent.ResetSession) {
            // FLASHCAT FORK - two kinds of session must not be renewed here. A stopped one is
            // draining: renewing it would mint a session id under a scope whose own context already
            // reports the session as inactive, and would announce that session to the host
            // application's listener. A forced one would only ever be replaced by an identical
            // forced session, so the renewal buys nothing and costs the view the user is on.
            // A configuration change cannot create activity. Expired sessions are renewed by
            // the next interaction; maximum-duration renewal keeps its normal start reason.
            if (isActive && !forcedSession && sessionId != RumContext.NULL_UUID &&
                now - lastUserInteractionNs.get() < sessionInactivityNanos &&
                now - sessionStartNs.get() < sessionMaxDurationNanos &&
                !isKeptOnErrorUnderCurrentSettings()
            ) {
                renewSession(event.eventTime, now, StartReason.EXPLICIT_STOP, datadogContext, writeScope)
            }
        } else if (event is RumRawEvent.SetForcedSession && isActive) {
            // FLASHCAT FORK - the escape hatch for "collect this user NOW": the application knows
            // who needs debugging, the SDK only provides the switch. From here on every draw keeps
            // the session. [RumApplicationScope] remembers the same thing for the sessions that
            // come after this one, including the ones that follow a `stopSession()`.
            forcedSession = true
            // A session already being collected keeps running: RUM cannot retro-collect what a
            // running session already dropped, so cutting it in two would gain nothing. One kept
            // only on error has collected everything, so it is simply released now, without waiting
            // for an error or for the jitter. One that was NOT collected restarts now, so a
            // collected one takes its place.
            if (sampledForError && (sessionState == State.TRACKED || sessionState == State.WITHHELD)) {
                val releasedSessionId = sessionId
                writeScope { withheldEvents?.forceRelease(releasedSessionId, it) }
                if (sessionState == State.WITHHELD) sessionState = State.TRACKED
            } else if (sessionState != State.TRACKED) {
                renewSession(event.eventTime, now, StartReason.EXPLICIT_STOP, datadogContext, writeScope)
                // Forcing is a deliberate act of the host application; without this the renewal
                // is immediately re-expired when no user interaction happened yet.
                lastUserInteractionNs.set(now)
            }
        } else if (event is RumRawEvent.StopSession) {
            stopSession(writeScope)
        }

        // FLASHCAT FORK - the session reported its error since the last event: it is a collected
        // session from here on. Its events still pass through the buffer, which holds them until the
        // release it scheduled has gone out, so they leave in order.
        if (sessionState == State.WITHHELD && withheldEvents?.isReleased(sessionId) == true) {
            sessionState = State.TRACKED
        }

        updateSession(event, now, datadogContext, writeScope)

        val actualWriter = when (sessionState) {
            State.TRACKED -> writer
            // FLASHCAT FORK - a stopped session that never errored is thrown away at the stop; what
            // its views still drain has nowhere to go. Nothing may be held while consent is
            // withdrawn either, and what was held under the consent now withdrawn goes too.
            State.WITHHELD -> if (!isActive) {
                noOpWriter
            } else if (datadogContext.trackingConsent == TrackingConsent.NOT_GRANTED) {
                val heldSessionId = sessionId
                writeScope { withheldEvents?.dropHeld(heldSessionId) }
                noOpWriter
            } else {
                withheldEvents ?: noOpWriter
            }
            else -> noOpWriter
        }

        val rumContext = activeView?.getRumContext() ?: getRumContext()

        when (event) {
            // FLASHCAT FORK - app launch vitals stay with plainly collected sessions: the launch
            // profile they hand to the profiler is uploaded on its own and cannot be withheld.
            is RumRawEvent.AppStartTTIDEvent -> {
                if (sessionState == State.TRACKED) {
                    rumSessionScopeStartupManager?.onTTIDEvent(
                        event = event,
                        datadogContext = datadogContext,
                        writeScope = writeScope,
                        writer = actualWriter,
                        rumContext = rumContext,
                        customAttributes = getCustomAttributes()
                    )
                } else {
                    // can refactor in the future by moving session state check into RumSessionScopeStartupManager
                    sdkCore.getFeature(Feature.PROFILING_FEATURE_NAME)?.sendEvent(
                        ProfilerStopEvent.TTID()
                    )
                }
            }
            is RumRawEvent.AppStartEvent -> {
                if (sessionState == State.TRACKED) {
                    rumSessionScopeStartupManager?.onAppStartEvent(event = event)
                }
            }
            is RumRawEvent.AppStartTTFDEvent -> {
                if (sessionState == State.TRACKED) {
                    rumSessionScopeStartupManager?.onTTFDEvent(
                        event = event,
                        datadogContext = datadogContext,
                        writeScope = writeScope,
                        writer = actualWriter,
                        rumContext = rumContext,
                        customAttributes = getCustomAttributes()
                    )
                }
            }
            is RumRawEvent.SdkInit -> {}
            else -> {
                childScope =
                    childScope?.handleEvent(event, datadogContext, writeScope, actualWriter) as? RumViewManagerScope
            }
        }

        return if (isSessionComplete()) {
            null
        } else {
            this
        }
    }

    override fun getRumContext(): RumContext {
        val parentContext = parentScope.getRumContext()
        return parentContext.copy(
            sessionId = sessionId,
            sessionState = sessionState,
            sessionStartReason = startReason,
            isSessionActive = isActive,
            sampledForError = sampledForError
        )
    }

    override fun isActive(): Boolean {
        return isActive
    }

    // endregion

    // region Internal

    private fun stopSession(writeScope: EventWriteScope) {
        isActive = false
        sessionEndedMetricDispatcher.onSessionStopped(sessionId)
        endWithheldSession(writeScope)
    }

    /**
     * FLASHCAT FORK - the current session ends: what it withheld is released if it reported an
     * error, and thrown away if not. Posted to the write scope so it lands after the session's own
     * pending writes.
     */
    private fun endWithheldSession(writeScope: EventWriteScope) {
        if (!sampledForError && !replayWatched) return
        val endedSessionId = sessionId
        writeScope { withheldEvents?.endSession(endedSessionId, it) }
    }

    /**
     * FLASHCAT FORK - whether a reset asked for by the console must leave this session alone: a
     * session kept on error, under anything but the emergency stop. It is a collected session,
     * and redrawing it under a new rate would throw away what the switch exists to keep - on every
     * first fetch and every release of the app, when the console says a zero rate with the switch
     * on, which is the ordinary configuration for "only the sessions that error". Only the stop -
     * a zero rate with the switch off - ends it, as it ends every collected session.
     */
    private fun isKeptOnErrorUnderCurrentSettings(): Boolean {
        if (!sampledForError) return false
        val sampling = resolveSampling(remoteConfig?.snapshot())
        return !(sampling.rate == 0f && !sampling.onError)
    }

    private fun isSessionComplete(): Boolean {
        return !isActive && childScope == null
    }

    // Session limits include deep sleep. Event timestamps and view durations keep their own clocks.
    private fun elapsedRealtimeNs(): Long =
        TimeUnit.MILLISECONDS.toNanos(sdkCore.timeProvider.getDeviceElapsedRealtimeMillis())

    @Suppress("ComplexMethod")
    private fun updateSession(
        event: RumRawEvent,
        now: Long,
        datadogContext: DatadogContext,
        writeScope: EventWriteScope
    ) {
        val isNewSession = sessionId == RumContext.NULL_UUID

        val timeSinceLastInteractionNs = now - lastUserInteractionNs.get()
        val isExpired = timeSinceLastInteractionNs >= sessionInactivityNanos
        val timeSinceSessionStartNs = now - sessionStartNs.get()
        val isTimedOut = timeSinceSessionStartNs >= sessionMaxDurationNanos

        val isInteraction = (event is RumRawEvent.StartView) || (event is RumRawEvent.StartAction)
        val isBackgroundEvent = event.javaClass in RumViewManagerScope.validBackgroundEventTypes
        val isSdkInitInForeground = event is RumRawEvent.SdkInit && event.isAppInForeground
        val isSdkInitInBackground = event is RumRawEvent.SdkInit && !event.isAppInForeground

        // When the session is expired, time-out or stopSession API is called, session ended metric should be sent
        if (isExpired || isTimedOut || isActive.not()) {
            sessionEndedMetricDispatcher.endMetric(sessionId, sdkCore.time.serverTimeOffsetMs)
        }

        // FLASHCAT FORK - where on-error capture is in use, a stopped session draining alongside the
        // one that replaced it must not draw a new session: that draw would take the withheld
        // buffer of the session actually running. A session kept on error keeps its own state, as
        // what it still drains belongs to the session it was; any other expires and writes nothing
        // more. An application that does not use on-error capture goes through the upstream path.
        if (!isActive && (isExpired || isTimedOut) && isOnErrorCaptureInUse()) {
            if (!sampledForError && !replayWatched) sessionState = State.EXPIRED
            return
        }

        if (isInteraction || isSdkInitInForeground) {
            if (isNewSession || isExpired || isTimedOut) {
                val reason = if (isNewSession) {
                    StartReason.USER_APP_LAUNCH
                } else if (isExpired) {
                    StartReason.INACTIVITY_TIMEOUT
                } else {
                    StartReason.MAX_DURATION
                }
                renewSession(event.eventTime, now, reason, datadogContext, writeScope)
            }
            lastUserInteractionNs.set(now)
        } else if (isExpired) {
            val isFatalError = isActive && event is RumRawEvent.AddError && event.isFatal
            if ((backgroundTrackingEnabled || isFatalError) && (isBackgroundEvent || isSdkInitInBackground)) {
                renewSession(event.eventTime, now, StartReason.BACKGROUND_LAUNCH, datadogContext, writeScope)
                lastUserInteractionNs.set(now)
            } else {
                if (sessionState != State.EXPIRED) endWithheldSession(writeScope)
                sessionState = State.EXPIRED
            }
        } else if (isTimedOut) {
            renewSession(event.eventTime, now, StartReason.MAX_DURATION, datadogContext, writeScope)
        }

        updateSessionStateForSessionReplay(sessionState, sessionId)
    }

    /**
     * FLASHCAT FORK - on-error capture is switched on, here or by the console, or a session already
     * used it. Read only for a stopped session, never for one that runs.
     */
    private fun isOnErrorCaptureInUse(): Boolean {
        val writer = withheldEvents ?: return false
        val remoteValues = remoteConfig?.snapshot()
        return (remoteValues?.sessionOnError ?: sessionOnError) ||
            (remoteValues?.sessionReplayOnError ?: sessionReplayOnError) ||
            writer.mayHaveSessionToSettle()
    }

    @Suppress("LongMethod")
    private fun renewSession(
        time: Time,
        now: Long,
        reason: StartReason,
        datadogContext: DatadogContext,
        writeScope: EventWriteScope
    ) {
        endWithheldSession(writeScope)
        // FLASHCAT FORK - read the console's rate here, at the one moment a session's fate is
        // decided. A session already running is never redrawn, so a rate arriving mid-session
        // cannot start or stop collecting for someone in the middle of using the app.
        // Order matters: the console's rate first, then the app's own hook. The hook is the last
        // word precisely so an allow-list can keep collecting a visitor the console's rate would
        // drop.
        val remoteValues = remoteConfig?.snapshot()
        val sampling = resolveSampling(remoteValues)
        val drawRate = sampling.rate
        val keepSession = forcedSession || random.nextFloat() < drawRate.percent()
        // FLASHCAT FORK - only for sessions the rate missed, so a session is never counted by both.
        sampledForError = !keepSession && sampling.onError && withheldEvents != null
        // FLASHCAT FORK - a forced session was not drawn, so it does not report a rate it was drawn
        // at. It reports the rate that describes it: every session like it is kept. Reporting the
        // rate it would have been drawn at instead would have the intake weight one deliberately
        // kept session as the whole population that rate implies - a session forced at a rate of 1
        // would count as a hundred - and would leave nothing to tell it from a lucky draw.
        // A session kept only because it errored reports 0 for the same reason: it stands for
        // itself, and 0 is what the intake reads as "one session, do not scale".
        effectiveSampleRate = when {
            forcedSession -> FORCED_SAMPLE_RATE
            sampledForError -> 0f
            else -> drawRate
        }
        childScope?.sampleRate = effectiveSampleRate
        startReason = reason
        sessionState = when {
            keepSession -> State.TRACKED
            sampledForError -> State.WITHHELD
            else -> State.NOT_TRACKED
        }
        sessionId = UUID.randomUUID().toString()
        // A stopped session draining alongside the one that replaced it does not speak for the slot.
        if (isActive) markSession(time.timestamp, datadogContext, writeScope)
        replayOnError = withheldEvents != null && (remoteValues?.sessionReplayOnError ?: sessionReplayOnError)
        val drawnSessionId = sessionId
        replayWatched = !sampledForError && keepSession && replayOnError
        // Before the work is queued: the stop decides from this whether there is anything to settle.
        if (sampledForError || replayWatched) withheldEvents?.engage()
        if (sampledForError) {
            writeScope { withheldEvents?.startWithholding(drawnSessionId, it) }
        } else if (replayWatched) {
            // The replay may be kept on error only, and the error that releases it is judged
            // after the mappers like the events' own.
            writeScope { withheldEvents?.watchForError(drawnSessionId, it) }
        }
        // FLASHCAT FORK - remember which console configuration this session was drawn under: its
        // events report that version for as long as it lives, so an auditor can recover the exact
        // settings from the console's history. A forced session reports none: it was kept whatever
        // the console said, so naming a version would credit that version with a session it did not
        // decide. This is the reporting the other SDKs use.
        drawnConfiguration = if (forcedSession) {
            null
        } else {
            remoteValues?.let { config ->
                DrawnConfiguration(version = config.version ?: 0)
            }
        }
        childScope?.drawnConfiguration = drawnConfiguration
        sessionStartNs.set(now)
        rumSessionScopeStartupManager = rumSessionScopeStartupManagerFactory()
        childScope?.renewViewScopes(time)
        if (keepSession) {
            sessionEndedMetricDispatcher.startMetric(
                sessionId = sessionId,
                startReason = reason,
                ntpOffsetAtStartMs = sdkCore.time.serverTimeOffsetMs,
                backgroundEventTracking = backgroundTrackingEnabled
            )
        }
        // FLASHCAT FORK - a session kept on error reports as discarded: until it errors it does not
        // exist at the intake, and an id handed out now could not be looked up.
        sessionListener?.onSessionStarted(sessionId, !keepSession)
        // FLASHCAT FORK - the draw is done, so now is the moment to ask again: the response lands
        // in storage for the NEXT session's draw, which is exactly the next-session semantics the
        // console promises. Nothing here waits for the request.
        onSessionDrawn()
    }

    /**
     * FLASHCAT FORK - every draw marks the slot of the last view with its session, until the
     * session's first view replaces the marker. A crash before that view is then known at the next
     * launch for one of this session: not reported if the session was left out of the sample, and
     * reported in this session, as drawn, if it was kept - not drawn a second time, which would
     * keep a kept session's crash only at the rate squared.
     */
    private fun markSession(timestamp: Long, datadogContext: DatadogContext, writeScope: EventWriteScope) {
        val marker = if (sessionState == State.NOT_TRACKED) {
            DatadogLateCrashReporter.untrackedSessionMarker(sessionId, timestamp)
        } else {
            DatadogLateCrashReporter.trackedSessionMarker(
                DatadogLateCrashReporter.CrashSession(
                    id = sessionId,
                    applicationId = parentScope.getRumContext().applicationId,
                    sampleRate = effectiveSampleRate,
                    sampledForError = sampledForError,
                    version = datadogContext.version,
                    buildVersion = datadogContext.versionCode.toString()
                ),
                timestamp
            )
        }
        writeScope {
            // Read before it is replaced: what the previous run left there is still owed to its
            // crash, which may be read after this.
            sdkCore.lastViewEvent
            sdkCore.writeLastViewEvent(marker)
        }
    }

    /** FLASHCAT FORK - the rate a session is drawn at, and whether one the rate misses is kept on error. */
    internal data class Sampling(val rate: Float, val onError: Boolean)

    private fun resolveSampling(remoteValues: RemoteConfigValues?): Sampling =
        resolveSampling(sampleRate, sessionOnError, remoteValues, beforeSampling, sdkCore.internalLogger)

    private fun updateSessionStateForSessionReplay(state: State, sessionId: String) {
        // FLASHCAT FORK - where on-error capture is in use, a stopped session draining alongside the
        // one that replaced it has no business announcing itself as current: Session Replay would
        // take each turn as a new session, and throw away what it holds for the one actually
        // running. An application that does not use on-error capture keeps the upstream behaviour.
        if (!isActive && isOnErrorCaptureInUse()) return
        val keepSession = (state == State.TRACKED)
        sdkCore.getFeature(Feature.SESSION_REPLAY_FEATURE_NAME)?.sendEvent(
            mapOf(
                SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY to RUM_SESSION_RENEWED_BUS_MESSAGE,
                RUM_KEEP_SESSION_BUS_MESSAGE_KEY to keepSession,
                // FLASHCAT FORK - a forced session must come out with replay, so Session Replay
                // skips its own draw when this is set.
                RUM_SESSION_FORCED_BUS_MESSAGE_KEY to forcedSession,
                RUM_SESSION_ID_BUS_MESSAGE_KEY to sessionId,
                // FLASHCAT FORK - what Session Replay needs to keep a replay on error: whether the
                // session's events are kept on error (its replay then waits with them), the replay
                // switch it was drawn under, and whether its replay may go out.
                RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY to sampledForError,
                RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY to replayOnError,
                // Read only once on-error capture is in use: this runs for every event, and the
                // writer's lock may be held by the storage thread.
                RUM_SESSION_RELEASED_BUS_MESSAGE_KEY to (
                    withheldEvents?.takeIf { it.mayHaveSessionToSettle() }?.isReplayReleased(sessionId) == true
                    )
            )
        )
    }

    // endregion

    companion object {

        internal const val SESSION_REPLAY_BUS_MESSAGE_TYPE_KEY = "type"
        internal const val RUM_SESSION_RENEWED_BUS_MESSAGE = "rum_session_renewed"
        internal const val RUM_KEEP_SESSION_BUS_MESSAGE_KEY = "keepSession"
        internal const val RUM_SESSION_FORCED_BUS_MESSAGE_KEY = "sessionForced"
        internal const val RUM_SESSION_ID_BUS_MESSAGE_KEY = "sessionId"
        internal const val RUM_SESSION_ON_ERROR_BUS_MESSAGE_KEY = "sessionOnError"
        internal const val RUM_REPLAY_ON_ERROR_BUS_MESSAGE_KEY = "sessionReplayOnError"
        internal const val RUM_SESSION_RELEASED_BUS_MESSAGE_KEY = "sessionReleased"
        internal const val RUM_SESSION_RELEASED_BUS_MESSAGE = "rum_session_released"
        internal const val RUM_SESSION_DISCARDED_BUS_MESSAGE = "rum_session_discarded"
        internal const val RUM_SESSION_ERRORED_BUS_MESSAGE = "rum_session_errored"

        private const val MAX_SAMPLE_RATE = 100f

        /**
         * FLASHCAT FORK - what a draw made now would use: the console's values where it set them,
         * the init values where it did not, and the host application's hook with the last word on
         * the rate. The hook's documented contract is that 0 never collects, so a rate it sets to 0
         * turns the on-error switch off too - "never" must not quietly become "on error". A rate it
         * leaves alone leaves the switch alone. Shared with a crash reported on the next launch that
         * needs a session of its own, which is drawn like any new session.
         */
        internal fun resolveSampling(
            sampleRate: Float,
            sessionOnError: Boolean,
            remoteValues: RemoteConfigValues?,
            beforeSampling: BeforeSamplingCallback?,
            internalLogger: InternalLogger
        ): Sampling {
            val rate = remoteValues?.sessionSampleRate ?: sampleRate
            val onError = remoteValues?.sessionOnError ?: sessionOnError
            val override = askBeforeSampling(beforeSampling, rate, remoteValues?.custom, internalLogger)
            return if (override == null) {
                Sampling(rate, onError)
            } else {
                Sampling(override, onError && override != 0f)
            }
        }

        /**
         * FLASHCAT FORK - asks the host application's hook for the rate to draw with, or null to
         * keep the incoming one. Anything unusable — a throw, a null, a rate outside 0..100 — leaves
         * the incoming rate alone: a mistake in the host application must never take a customer's
         * collection down with it.
         */
        private fun askBeforeSampling(
            beforeSampling: BeforeSamplingCallback?,
            rate: Float,
            customJson: String?,
            internalLogger: InternalLogger
        ): Float? {
            val hook = beforeSampling ?: return null
            val override = try {
                val custom = decodeCustomValues(customJson)
                hook.sampleRate(BeforeSamplingContext(sessionSampleRate = rate, custom = custom))
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                internalLogger.log(
                    InternalLogger.Level.ERROR,
                    InternalLogger.Target.USER,
                    { BEFORE_SAMPLING_THREW_MESSAGE.format(rate) },
                    e
                )
                null
            }
            return if (override == null || override.isNaN() || override < 0f || override > MAX_SAMPLE_RATE) {
                null
            } else {
                override
            }
        }

        // FLASHCAT FORK - what a forced session reports as its rate: it is kept unconditionally,
        // which is what a rate of a hundred means.
        internal const val FORCED_SAMPLE_RATE = 100f

        internal const val BEFORE_SAMPLING_THREW_MESSAGE =
            "The beforeSampling callback failed; drawing this session at %s instead."

        internal val DEFAULT_SESSION_INACTIVITY_NS = TimeUnit.MINUTES.toNanos(15)
        internal val DEFAULT_SESSION_MAX_DURATION_NS = TimeUnit.HOURS.toNanos(4)
    }
}
