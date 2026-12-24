/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.integration

import com.datadog.android.api.feature.Feature
import com.datadog.android.core.stub.StubSDKCore
import com.datadog.android.rum.GlobalRumMonitor
import com.datadog.android.rum.Rum
import com.datadog.android.rum.RumActionType
import com.datadog.android.rum.RumConfiguration
import com.datadog.android.rum.RumErrorSource
import com.datadog.android.rum.RumMonitor
import com.datadog.android.rum.RumResourceKind
import com.datadog.android.rum.RumResourceMethod
import com.datadog.android.rum.integration.tests.assertj.hasRumEvent
import com.datadog.android.rum.integration.tests.elmyr.RumIntegrationForgeConfigurator
import com.datadog.android.rum.integration.tests.utils.MainLooperTestConfiguration
import com.datadog.android.rum.metric.interactiontonextview.LastInteractionIdentifier
import com.datadog.android.rum.metric.interactiontonextview.PreviousViewLastInteractionContext
import com.datadog.android.rum.metric.interactiontonextview.TimeBasedInteractionIdentifier
import com.datadog.android.rum.metric.networksettled.InitialResourceIdentifier
import com.datadog.android.rum.metric.networksettled.NetworkSettledResourceContext
import com.datadog.android.rum.metric.networksettled.TimeBasedInitialResourceIdentifier
import com.datadog.android.tests.assertj.StubEventsAssert.Companion.assertThat
import com.datadog.tools.unit.annotations.TestConfigurationsProvider
import com.datadog.tools.unit.extensions.TestConfigurationExtension
import com.datadog.tools.unit.extensions.config.TestConfiguration
import fr.xgouchet.elmyr.Forge
import fr.xgouchet.elmyr.annotation.LongForgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.RepetitionInfo
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.Extensions
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.quality.Strictness
import java.io.IOException
import java.util.concurrent.TimeUnit

@Extensions(
    ExtendWith(MockitoExtension::class),
    ExtendWith(ForgeExtension::class),
    ExtendWith(TestConfigurationExtension::class)
)
@ForgeConfiguration(RumIntegrationForgeConfigurator::class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ViewLoadingTimeMetricsTests {

    private lateinit var stubSdkCore: StubSDKCore

    private lateinit var clock: RumEventClock
    private val fakeApplicationId = "test-application"
    private val viewKey = "current-view"
    private val viewName = "Current"
    private val previousViewKey = "previous-view"
    private val previousViewName = "Previous"
    private val resourceKey = "request"
    private val resourceUrl = "https://example.com/data"
    private val lastInteractionName = "last-interaction"
    private var resourceStatus = 0
    private var resourceSize = 0L
    private lateinit var rumResourceMethod: RumResourceMethod
    private lateinit var rumResourceKind: RumResourceKind

    @BeforeEach
    fun `set up`(forge: Forge) {
        stubSdkCore = StubSDKCore(forge)
        resourceStatus = forge.anInt(min = 200, max = 600)
        resourceSize = forge.aLong(min = 0)
        rumResourceMethod = forge.aValueFrom(RumResourceMethod::class.java)
        rumResourceKind = forge.aValueFrom(RumResourceKind::class.java)
        clock = RumEventClock()
    }

    @AfterEach
    fun tearDown() {
        if (::clock.isInitialized) clock.close()
        if (::stubSdkCore.isInitialized) {
            stubSdkCore.getFeature(Feature.RUM_FEATURE_NAME)?.unwrap<Feature>()?.onStop()
        }
    }

    // region Time to network settle

    @RepeatedTest(10)
    fun `M provide the TTNS metric for each view W initial resource was stopped and sent`(
        repetition: RepetitionInfo
    ) {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        val appExpectedTtnsTime = startInitialResource(monitor, repetition)
        monitor.stopResource(resourceKey, resourceStatus, resourceSize, rumResourceKind)
        clock.advanceBy(15)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(4)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Custom event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("resource")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasResourceUrl(resourceUrl)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasResourceCount(1)
            }
            .hasRumEvent(index = 3) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M provide consistent TTNS metric for each view event W view updated multiple times`(
        forge: Forge,
        repetition: RepetitionInfo
    ) {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        val appExpectedTtnsTime = startInitialResource(monitor, repetition)
        monitor.stopResource(resourceKey, resourceStatus, resourceSize, rumResourceKind)
        monitor.addTiming(forge.anAlphabeticalString())
        clock.advanceBy(100)
        monitor.addTiming(forge.anAlphabeticalString())
        clock.advanceBy(15)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Custom event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("resource")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasResourceUrl(resourceUrl)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasResourceCount(1)
            }
            .hasRumEvent(index = 3) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasResourceCount(1)
            }
            .hasRumEvent(index = 4) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasResourceCount(1)
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M provide the TTNS metric for each view event W initial resource stopped with error`(
        forge: Forge,
        repetition: RepetitionInfo
    ) {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        val appExpectedTtnsTime = startInitialResource(monitor, repetition)
        val errorMessage = forge.anAlphabeticalString()
        val errorSource = forge.aValueFrom(RumErrorSource::class.java)
        monitor.stopResourceWithError(resourceKey, resourceStatus, errorMessage, errorSource, IOException(errorMessage))
        clock.advanceBy(15)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Error event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("error")
                hasViewUrl(viewKey)
                hasViewName(viewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasErrorCount(1)
                doesNotHaveNetworkSettledTime()
                hasResourceCount(0)
            }
            .hasRumEvent(index = 3) {
                // Failed requests are emitted as resources as well as errors.
                hasType("resource")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasResourceUrl(resourceUrl)
            }
            .hasRumEvent(index = 4) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasErrorCount(1)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasResourceCount(1)
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasErrorCount(1)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M provide the TTNS metric for each view event W resource stopped with error, error dropped by mapper`(
        forge: Forge,
        repetition: RepetitionInfo
    ) {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .setErrorEventMapper { null }
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        val appExpectedTtnsTime = startInitialResource(monitor, repetition)
        val errorMessage = forge.anAlphabeticalString()
        val errorSource = forge.aValueFrom(RumErrorSource::class.java)
        monitor.stopResourceWithError(resourceKey, resourceStatus, errorMessage, errorSource, IOException(errorMessage))
        clock.advanceBy(15)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(4)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Dropping the error does not drop the failed resource.
                hasType("resource")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasResourceUrl(resourceUrl)
            }
            .hasRumEvent(index = 2) {
                // Resource completion updates the view and TTNS.
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasErrorCount(0)
                hasResourceCount(1)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasViewName(viewName)
            }
            .hasRumEvent(index = 3) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasErrorCount(0)
                hasResourceCount(1)
                hasNetworkSettledTime(appExpectedTtnsTime)
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M not provide the TTNS metric W initial resource dropped through mapper`() {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .setResourceEventMapper({ null })
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        monitor.startView(viewKey, viewName)
        clock.advanceBy(25)
        monitor.startResource(resourceKey, rumResourceMethod, resourceUrl)
        clock.advanceBy(100)
        monitor.stopResource(resourceKey, resourceStatus, resourceSize, rumResourceKind)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(2)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveNetworkSettledTime()
                hasViewName(viewName)
                hasResourceCount(0)
            }
    }

    @RepeatedTest(10)
    fun `M not provide TTNS metric W default identifier, resource dropped`() {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        monitor.startView(viewKey, viewName)
        // Advance past the default threshold in the default identifier (100ms)
        clock.advanceBy(110)
        monitor.startResource(resourceKey, rumResourceMethod, resourceUrl)
        clock.advanceBy(100)
        monitor.stopResource(resourceKey, resourceStatus, resourceSize, rumResourceKind)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(4)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Custom event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("resource")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasResourceUrl(resourceUrl.toString())
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveNetworkSettledTime()
                hasResourceCount(1)
            }
            .hasRumEvent(index = 3) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveNetworkSettledTime()
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M not provide TTNS metric W default identifier, custom threshold, resource dropped`(
        @LongForgery(min = 100, max = 400) resourceIdentifierThresholdMs: Long
    ) {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .setInitialResourceIdentifier(TimeBasedInitialResourceIdentifier(resourceIdentifierThresholdMs))
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        monitor.startView(viewKey, viewName)
        // Advance past the custom threshold
        clock.advanceBy(resourceIdentifierThresholdMs + 10)
        monitor.startResource(resourceKey, rumResourceMethod, resourceUrl)
        clock.advanceBy(100)
        monitor.stopResource(resourceKey, resourceStatus, resourceSize, rumResourceKind)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(4)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Custom event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("resource")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasResourceUrl(resourceUrl)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveNetworkSettledTime()
                hasResourceCount(1)
            }
            .hasRumEvent(index = 3) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveNetworkSettledTime()
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M not provide TNS metric W custom identifier, not valid resource`() {
        // Given
        val fakeRumConfiguration = configurationBuilder()
            .setInitialResourceIdentifier(object : InitialResourceIdentifier {
                override fun validate(context: NetworkSettledResourceContext): Boolean {
                    return false
                }
            })
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        monitor.startView(viewKey, viewName)
        clock.advanceBy(25)
        monitor.startResource(resourceKey, rumResourceMethod, resourceUrl)
        clock.advanceBy(100)
        monitor.stopResource(resourceKey, resourceStatus, resourceSize, rumResourceKind)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(4)
            .hasRumEvent(index = 0) {
                // Initial view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasActionCount(0)
                doesNotHaveNetworkSettledTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Custom event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("resource")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasResourceUrl(resourceUrl)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveNetworkSettledTime()
                hasResourceCount(1)
            }
            .hasRumEvent(index = 3) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveNetworkSettledTime()
                hasViewName(viewName)
            }
    }

    // endregion

    // region Interaction to next view

    @ParameterizedTest
    @MethodSource("getValidLastInteractionTypes")
    fun `M provide the ITNV metric for current view W last action on previous view was sent { valid type }`(
        validActionType: RumActionType
    ) {
        // Given
        val fakeRumConfiguration = configurationBuilder().build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        val appExpectedItnvTime = runSuccessfulItnvTestScenario(monitor, validActionType)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Action event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("action")
                hasActionName(lastInteractionName)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
            }
            .hasRumEvent(index = 3) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasViewName(previousViewName)
                hasActionCount(1)
            }
            .hasRumEvent(index = 4) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasInteractionToNextViewTime(appExpectedItnvTime)
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasInteractionToNextViewTime(appExpectedItnvTime)
                hasViewName(viewName)
            }
    }

    @ParameterizedTest
    @MethodSource("getNonValidLastInteractionTypes")
    fun `M not provide the ITNV metric for current view W last action on previous view was sent { invalid type }`(
        invalidActionType: RumActionType
    ) {
        // Given
        val fakeRumConfiguration = configurationBuilder().build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        runSuccessfulItnvTestScenario(monitor, invalidActionType)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Action event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("action")
                hasActionName(lastInteractionName)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
            }
            .hasRumEvent(index = 3) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 4) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveInteractionToNextViewTime()
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveInteractionToNextViewTime()
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M not provide the ITNV metric for current view W last action on previous view was dropped`(
        forge: Forge
    ) {
        // Given
        val validActionType = forge.aValidLastInteractionActionType()
        val fakeRumConfiguration = configurationBuilder()
            .setActionEventMapper { null }
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        runSuccessfulItnvTestScenario(monitor, validActionType)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(4)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(0)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveInteractionToNextViewTime()
            }
            .hasRumEvent(index = 3) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveInteractionToNextViewTime()
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M provide the ITNV metric for current view W using custom identifier, action validated`(
        forge: Forge
    ) {
        // Given
        val validActionType = forge.aValidLastInteractionActionType()
        val fakeRumConfiguration = configurationBuilder()
            .setLastInteractionIdentifier(object : LastInteractionIdentifier {
                override fun validate(context: PreviousViewLastInteractionContext): Boolean {
                    return true
                }
            })
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        val appExpectedItnvTime = runSuccessfulItnvTestScenario(monitor, validActionType)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Action event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("action")
                hasActionName(lastInteractionName)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
            }
            .hasRumEvent(index = 3) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 4) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasInteractionToNextViewTime(appExpectedItnvTime)
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasInteractionToNextViewTime(appExpectedItnvTime)
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M not provide the ITNV metric for current view W using custom identifier, action not validated`(
        forge: Forge
    ) {
        // Given
        val validActionType = forge.aValidLastInteractionActionType()
        val fakeRumConfiguration = configurationBuilder()
            .setLastInteractionIdentifier(object : LastInteractionIdentifier {
                override fun validate(context: PreviousViewLastInteractionContext): Boolean {
                    return false
                }
            })
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        runUnsuccessfulItnvTestScenario(monitor, validActionType)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Action event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("action")
                hasActionName(lastInteractionName)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
            }
            .hasRumEvent(index = 3) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 4) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveInteractionToNextViewTime()
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveInteractionToNextViewTime()
                hasViewName(viewName)
            }
    }

    @RepeatedTest(10)
    fun `M provide the ITNV metric for current view W using time based identifier, threshold respected`(
        forge: Forge
    ) {
        // Given
        val validActionType = forge.aValidLastInteractionActionType()
        val fakeRumConfiguration = configurationBuilder()
            .setLastInteractionIdentifier(TimeBasedInteractionIdentifier())
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)
        val appExpectedItnvTime = runSuccessfulItnvTestScenario(monitor, validActionType)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Action event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("action")
                hasActionName(lastInteractionName)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
            }
            .hasRumEvent(index = 3) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 4) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                hasInteractionToNextViewTime(appExpectedItnvTime)
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasInteractionToNextViewTime(appExpectedItnvTime)
                hasViewName(viewName)
            }
    }

    @RepeatedTest(2)
    fun `M not provide the ITNV metric for current view W using time based identifier, threshold surpassed`(
        forge: Forge
    ) {
        // Given
        val validActionType = forge.aValidLastInteractionActionType()
        val fakeRumConfiguration = configurationBuilder()
            .setLastInteractionIdentifier(TimeBasedInteractionIdentifier())
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        monitor.startView(previousViewKey, previousViewName)
        monitor.startAction(validActionType, lastInteractionName)
        clock.advanceBy(100)
        monitor.stopAction(validActionType, lastInteractionName)
        monitor.stopView(previousViewKey)
        // Wait for more than the default threshold in the default identifier (3000ms)
        clock.advanceBy(3010)
        monitor.startView(viewKey, viewName)
        clock.advanceBy(100)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Action event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("action")
                hasActionName(lastInteractionName)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
            }
            .hasRumEvent(index = 3) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 4) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveInteractionToNextViewTime()
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveInteractionToNextViewTime()
                hasViewName(viewName)
            }
    }

    @RepeatedTest(2)
    fun `M not provide the ITNV metric for current view W using time based identifier {custom threshold, failed}`(
        forge: Forge
    ) {
        // Given
        val customThreshold = forge.aLong(min = 300, max = 4000)
        val validActionType = forge.aValidLastInteractionActionType()
        val fakeRumConfiguration = configurationBuilder()
            .setLastInteractionIdentifier(TimeBasedInteractionIdentifier(customThreshold))
            .build()
        Rum.enable(fakeRumConfiguration, stubSdkCore)
        val monitor = GlobalRumMonitor.get(stubSdkCore)

        // When
        monitor.startView(previousViewKey, previousViewName)
        monitor.startAction(validActionType, lastInteractionName)
        clock.advanceBy(100)
        monitor.stopAction(validActionType, lastInteractionName)
        monitor.stopView(previousViewKey)
        // Wait for more than the custom threshold
        clock.advanceBy(customThreshold + 10)
        monitor.startView(viewKey, viewName)
        clock.advanceBy(100)
        monitor.stopView(viewKey)

        // Then
        val eventsWritten = stubSdkCore.eventsWritten(Feature.RUM_FEATURE_NAME)
        assertThat(eventsWritten)
            .hasSize(6)
            .hasRumEvent(index = 0) {
                // Initial previous view
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                doesNotHaveField("feature_flag")
            }
            .hasRumEvent(index = 1) {
                // Action event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("action")
                hasActionName(lastInteractionName)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 2) {
                // View updated with event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                hasViewName(previousViewName)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
            }
            .hasRumEvent(index = 3) {
                // Previous view stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(previousViewKey)
                doesNotHaveInteractionToNextViewTime()
                hasActionCount(1)
                hasViewName(previousViewName)
            }
            .hasRumEvent(index = 4) {
                // New View Event
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                hasViewName(viewName)
                doesNotHaveInteractionToNextViewTime()
            }
            .hasRumEvent(index = 5) {
                // View stopped
                hasService(stubSdkCore.getDatadogContext().service)
                hasApplicationId(fakeApplicationId)
                hasSessionType("user")
                hasSource("android")
                hasType("view")
                hasViewUrl(viewKey)
                doesNotHaveInteractionToNextViewTime()
                hasViewName(viewName)
            }
    }

    // endregion

    // region internals

    private fun startInitialResource(monitor: RumMonitor, repetition: RepetitionInfo): Long {
        // Exercise starts from 0 to 99 ms, just inside the default 100 ms threshold.
        val startDelayMs = (repetition.currentRepetition - 1) * 11L
        val requestDurationMs = 100L
        monitor.startView(viewKey, viewName)
        clock.advanceBy(startDelayMs)
        monitor.startResource(resourceKey, rumResourceMethod, resourceUrl)
        clock.advanceBy(requestDurationMs)
        return TimeUnit.MILLISECONDS.toNanos(startDelayMs + requestDurationMs)
    }

    private fun Forge.aValidLastInteractionActionType(): RumActionType {
        return aValueFrom(RumActionType::class.java, exclude = listOf(RumActionType.CUSTOM, RumActionType.SCROLL))
    }

    private fun runSuccessfulItnvTestScenario(monitor: RumMonitor, rumActionType: RumActionType): Long {
        monitor.startView(previousViewKey, previousViewName)
        monitor.startAction(rumActionType, lastInteractionName)
        clock.advanceBy(100)
        monitor.stopAction(rumActionType, lastInteractionName)
        monitor.stopView(previousViewKey)
        clock.advanceBy(25)
        monitor.startView(viewKey, viewName)
        clock.advanceBy(100)
        monitor.stopView(viewKey)
        return TimeUnit.MILLISECONDS.toNanos(25)
    }

    private fun runUnsuccessfulItnvTestScenario(monitor: RumMonitor, rumActionType: RumActionType) {
        monitor.startView(previousViewKey, previousViewName)
        monitor.startAction(rumActionType, lastInteractionName)
        clock.advanceBy(100)
        monitor.stopAction(rumActionType, lastInteractionName)
        monitor.stopView(previousViewKey)
        clock.advanceBy(25)
        monitor.startView(viewKey, viewName)
        clock.advanceBy(100)
        monitor.stopView(viewKey)
    }

    private fun configurationBuilder() = RumConfiguration.Builder(fakeApplicationId)
        .trackNonFatalAnrs(false)

    // endregion

    companion object {
        private val mainLooper = MainLooperTestConfiguration()

        @TestConfigurationsProvider
        @JvmStatic
        fun getTestConfigurations(): List<TestConfiguration> {
            return listOf(mainLooper)
        }

        @JvmStatic
        fun getValidLastInteractionTypes(): List<RumActionType> {
            return listOf(
                RumActionType.TAP,
                RumActionType.SWIPE,
                RumActionType.CLICK,
                RumActionType.BACK
            )
        }

        @JvmStatic
        fun getNonValidLastInteractionTypes(): List<RumActionType> {
            return listOf(
                RumActionType.SCROLL,
                RumActionType.CUSTOM
            )
        }
    }
}
