/*
 * Unless explicitly stated otherwise all files in this repository are licensed under the Apache License Version 2.0.
 * This product includes software developed at Datadog (https://www.datadoghq.com/).
 * Copyright 2016-Present Datadog, Inc.
 */

package com.datadog.android.rum.internal.crash

import com.datadog.android.api.InternalLogger
import com.datadog.android.api.context.DatadogContext
import com.datadog.android.api.feature.Feature
import com.datadog.android.privacy.TrackingConsent
import com.datadog.android.rum.internal.domain.RumContext
import com.datadog.android.rum.internal.domain.scope.RumSessionScope
import com.datadog.android.rum.utils.forge.Configurator
import fr.xgouchet.elmyr.annotation.Forgery
import fr.xgouchet.elmyr.junit5.ForgeConfiguration
import fr.xgouchet.elmyr.junit5.ForgeExtension
import okhttp3.Call
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Timeout
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.Extensions
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.quality.Strictness
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Extensions(
    ExtendWith(MockitoExtension::class),
    ExtendWith(ForgeExtension::class)
)
@MockitoSettings(strictness = Strictness.LENIENT)
@ForgeConfiguration(Configurator::class)
internal class CrashBeaconTest {

    @Mock
    lateinit var mockCallFactory: Call.Factory

    @Mock
    lateinit var mockCall: Call

    @Mock
    lateinit var mockInternalLogger: InternalLogger

    @Forgery
    lateinit var fakeDatadogContext: DatadogContext

    private lateinit var executor: ExecutorService

    private val configuration = CrashBeacon.Configuration()
    private var inForeground = true

    private val fakeRumContext = RumContext(
        applicationId = "app-id",
        sessionId = "8f2c6b1e-6d55-4f5e-9a51-0c1b8a1e2f3d",
        viewId = "0b6e3c4a-1d2e-4f5a-8b9c-0d1e2f3a4b5c",
        viewName = "CheckoutActivity",
        viewUrl = "com.example.CheckoutActivity",
        sessionState = RumSessionScope.State.TRACKED,
        isSessionActive = true,
        viewTimestampOffset = 120_000L
    )

    private lateinit var testedBeacon: CrashBeacon

    @BeforeEach
    fun `set up`() {
        executor = Executors.newSingleThreadExecutor()
        whenever(mockCallFactory.newCall(any())) doReturn mockCall
        whenever(mockCall.timeout()) doReturn Timeout()
        fakeDatadogContext = fakeDatadogContext.copy(
            trackingConsent = TrackingConsent.GRANTED,
            featuresContext = mapOf(Feature.RUM_FEATURE_NAME to fakeRumContext.toMap())
        )
        testedBeacon = CrashBeacon(
            url = CrashBeacon.buildUrl("https://rum.example.com/api/v2/rum", "token123"),
            applicationId = "app-id",
            callFactory = mockCallFactory,
            executor = executor,
            internalLogger = mockInternalLogger,
            configuration = configuration,
            isInForeground = { inForeground }
        )
    }

    @AfterEach
    fun `tear down`() {
        executor.shutdownNow()
    }

    @Test
    fun `M use persisted date and reserve one crash W Java writes before send`() {
        whenever(mockCall.execute()) doReturn response(202)
        val reservation = checkNotNull(testedBeacon.reserve())
        assertThat(testedBeacon.reserve()).isNull()
        // A concurrent native crash cannot take the JVM crash's id while its report is writing.
        assertThat(testedBeacon.send({ fakeDatadogContext }, "SIGABRT", "native", 9999, 500)).isNull()
        val result = testedBeacon.send(
            { fakeDatadogContext },
            "java.lang.IllegalStateException",
            "boom",
            9999,
            500,
            reservation = reservation,
            persistedDate = 86400010
        )
        assertThat(result?.crashDate).isEqualTo(86400010)
        argumentCaptor<Request> {
            verify(mockCallFactory).newCall(capture())
            val body = JSONObject(Buffer().also { firstValue.body!!.writeTo(it) }.readUtf8())
            assertThat(body.getLong("date")).isEqualTo(86400010)
            assertThat(body.getLong("launch_time")).isEqualTo(86399510)
        }
        assertThat(
            testedBeacon.send(
                { fakeDatadogContext },
                "java.lang.IllegalStateException",
                "second",
                9999,
                500,
                reservation = reservation
            )
        ).isNull()
    }

    @Test
    fun `M post the beacon next to the intake and report it sent W send() { intake accepts it }`() {
        whenever(mockCall.execute()) doReturn response(202)

        val result = send()

        assertThat(result.status).isEqualTo(CrashBeacon.STATUS_SENT)
        argumentCaptor<Request> {
            verify(mockCallFactory).newCall(capture())
            assertThat(firstValue.url.toString())
                .isEqualTo("https://rum.example.com/api/v2/rum/crash?client_token=token123")
            assertThat(firstValue.method).isEqualTo("POST")
        }
    }

    @Test
    fun `M send the crash id and the launch the late report will carry W send()`() {
        whenever(mockCall.execute()) doReturn response(202)
        val offset = fakeRumContext.viewTimestampOffset

        send(crashTimeMs = 1_000_000L, timeSinceAppStartMs = 4_000L)

        val body = argumentCaptor<Request>().run {
            verify(mockCallFactory).newCall(capture())
            JSONObject(Buffer().also { firstValue.body!!.writeTo(it) }.readUtf8())
        }
        assertThat(body.getString("crash_id")).isEqualTo(testedBeacon.crashId)
        assertThat(body.getLong("date")).isEqualTo(1_000_000L + offset)
        assertThat(body.getLong("launch_time")).isEqualTo(1_000_000L + offset - 4_000L)
        assertThat(body.getString("crash_type")).isEqualTo(IllegalStateException::class.java.canonicalName)
        assertThat(body.getString("crash_message")).isEqualTo("boom")
        assertThat(body.getString("application_id")).isEqualTo("app-id")
        assertThat(body.getString("session_id")).isEqualTo(fakeRumContext.sessionId)
        assertThat(body.getString("view_id")).isEqualTo(fakeRumContext.viewId)
        assertThat(body.getString("view_name")).isEqualTo(fakeRumContext.viewName)
        assertThat(body.getString("version")).isEqualTo(fakeDatadogContext.version)
        assertThat(body.get("build_version")).isEqualTo(fakeDatadogContext.versionCode.toString())
        assertThat(body.getString("service")).isEqualTo(fakeDatadogContext.service)
        assertThat(body.getString("sdk_version")).isEqualTo(fakeDatadogContext.sdkVersion)
        assertThat(body.getString("source")).isEqualTo(fakeDatadogContext.source)
        assertThat(body.getString("source_type")).isEqualTo("android")
        assertThat(body.getString("arch")).isEqualTo(fakeDatadogContext.deviceInfo.architecture)
        assertThat(body.has(CrashBeacon.CRASH_STACK)).isFalse()
    }

    @Test
    fun `M preserve symbolication identifiers W send() { native crash }`() {
        whenever(mockCall.execute()) doReturn response(202)
        fakeDatadogContext = fakeDatadogContext.copy(appBuildId = "build-a", versionCode = 100)

        testedBeacon.send(
            { fakeDatadogContext },
            "SIGSEGV",
            "native crash",
            1_000_000L,
            4_000L,
            stack = "0  pc 0000abcd  /data/app/libapp.so",
            sourceType = "ndk",
            binaryImages = """[{"is_system":true},{"name":"libapp.so","uuid":"00112233445566778899aabbccddeeff"}]"""
        )

        val body = sentBody()
        val images = body.getJSONArray("crash_binary_images")
        assertThat(images.length()).isEqualTo(1)
        assertThat(images.getJSONObject(0).getString("uuid")).isEqualTo("00112233445566778899aabbccddeeff")
        assertThat(body.getString("source_type")).isEqualTo("ndk")
        assertThat(body.getString("build_id")).isEqualTo("build-a")
        assertThat(body.get("build_version")).isEqualTo("100")
        assertThat(body.getString("arch")).isEqualTo(fakeDatadogContext.deviceInfo.architecture)
    }

    @Test
    fun `M keep bounded stack W payload() { malformed or oversized image list }`() {
        for (raw in listOf("[invalid", """[{"name":"${"a".repeat(3000)}"}]""")) {
            val body = testedBeacon.payload(
                fakeDatadogContext,
                fakeRumContext,
                "SIGSEGV",
                "native crash",
                1_000_000L,
                4_000L,
                stack = "0  pc 0000abcd  /data/app/libapp.so\n".repeat(500),
                sourceType = "ndk",
                binaryImages = raw
            )
            assertThat(body.toByteArray().size).isLessThanOrEqualTo(CrashBeacon.MAX_BEACON_BYTES)
            assertThat(JSONObject(body).has("crash_binary_images")).isFalse()
            assertThat(JSONObject(body).getString("crash_stack")).contains("libapp.so")
        }
    }

    @Test
    fun `M preserve the JVM build id and omit an unavailable id W payload()`() {
        for (buildId in listOf("build-java", null)) {
            val body = JSONObject(
                testedBeacon.payload(
                    fakeDatadogContext.copy(appBuildId = buildId),
                    fakeRumContext,
                    "java.lang.IllegalStateException",
                    "boom",
                    1_000_000L,
                    4_000L
                )
            )
            assertThat(body.getString("source_type")).isEqualTo("android")
            if (buildId == null) {
                assertThat(body.has("build_id")).isFalse()
            } else {
                assertThat(body.getString("build_id")).isEqualTo(buildId)
            }
        }
    }

    @Test
    fun `M send the crash stack W send() { stack }`() {
        whenever(mockCall.execute()) doReturn response(202)
        val stack = "java.lang.IllegalStateException: boom\n\tat com.example.Main.crash(Main.kt:10)"

        checkNotNull(
            testedBeacon.send(
                { fakeDatadogContext },
                "java.lang.IllegalStateException",
                "boom",
                1_000_000L,
                4_000L,
                stack = stack
            )
        )

        assertThat(sentBody().getString(CrashBeacon.CRASH_STACK)).isEqualTo(stack)
    }

    @Test
    fun `M shorten the stack to the intake limit W send() { stack longer than the beacon }`() {
        whenever(mockCall.execute()) doReturn response(202)
        val frame = "\tat com.example.Main.crash(Main.kt:10)\n"
        val stack = "java.lang.StackOverflowError\n" + frame.repeat(4_000)

        checkNotNull(
            testedBeacon.send(
                { fakeDatadogContext },
                "java.lang.StackOverflowError",
                "stack overflow",
                1_000_000L,
                4_000L,
                stack = stack
            )
        )

        val raw = argumentCaptor<Request>().run {
            verify(mockCallFactory).newCall(capture())
            Buffer().also { firstValue.body!!.writeTo(it) }.readUtf8()
        }
        assertThat(raw.toByteArray(Charsets.UTF_8).size).isLessThanOrEqualTo(CrashBeacon.MAX_BEACON_BYTES)
        val sentStack = JSONObject(raw).getString(CrashBeacon.CRASH_STACK)
        assertThat(sentStack).startsWith("java.lang.StackOverflowError")
        assertThat(sentStack).endsWith("stack truncated")
        assertThat(sentStack.length).isLessThan(stack.length)
    }

    @Test
    fun `M keep the top frames and the root cause W clipStack() { long chained stack }`() {
        val frame = "\tat com.example.Main.crash(Main.kt:10)\n"
        val stack = "java.lang.RuntimeException: wrapper\n" + frame.repeat(500) +
            "Caused by: java.io.IOException: root\n\tat com.example.Io.read(Io.kt:5)"

        val clipped = CrashBeacon.clipStack(stack, 2_000)

        assertThat(clipped.length).isLessThanOrEqualTo(2_000)
        assertThat(clipped).startsWith("java.lang.RuntimeException: wrapper\n")
        assertThat(clipped).contains(CrashBeacon.STACK_TRUNCATED_MARK)
        assertThat(clipped).endsWith("Caused by: java.io.IOException: root\n\tat com.example.Io.read(Io.kt:5)")
    }

    @Test
    fun `M keep the stack whole W clipStack() { stack within the room }`() {
        val stack = "java.lang.IllegalStateException: boom\n\tat com.example.Main.crash(Main.kt:10)"

        assertThat(CrashBeacon.clipStack(stack, stack.length)).isEqualTo(stack)
    }

    @Test
    fun `M give unused wrapper room to the cause W clipStack() { short wrapper long cause }`() {
        val wrapper = "java.lang.RuntimeException: wrapper\n" +
            (0..2).joinToString("\n") { "\tat com.example.Wrapper.f$it(Wrapper.kt:1)" }
        val cause = "Caused by: java.io.IOException: root\n" +
            (0..299).joinToString("\n") { "\tat com.example.Root.f$it(Root.kt:1)" }

        val clipped = CrashBeacon.clipStack("$wrapper\n$cause", 8_192)

        assertThat(clipped).startsWith("$wrapper\nCaused by: java.io.IOException: root\n")
        assertThat(clipped).endsWith(CrashBeacon.STACK_TRUNCATED_MARK)
        assertThat(clipped.split(CrashBeacon.STACK_TRUNCATED_MARK)).hasSize(2)
        assertThat(clipped.length).isBetween(8_100, 8_192)
    }

    @Test
    fun `M mark both gaps W clipStack() { long wrapper and cause }`() {
        val frame = "\tat com.example.Main.crash(Main.kt:10)\n"
        val stack = "java.lang.RuntimeException: wrapper\n" + frame.repeat(500) +
            "Caused by: java.io.IOException: root\n" + frame.repeat(500)

        val clipped = CrashBeacon.clipStack(stack, 2_000)

        assertThat(clipped.split(CrashBeacon.STACK_TRUNCATED_MARK)).hasSize(3)
        assertThat(clipped).contains(CrashBeacon.STACK_TRUNCATED_MARK + "\nCaused by:")
        assertThat(clipped).endsWith(CrashBeacon.STACK_TRUNCATED_MARK)
        assertThat(clipped.length).isLessThanOrEqualTo(2_000)
    }

    @Test
    fun `M respect small budgets and escaped UTF8 payload size W clipStack and payload()`() {
        val stack = "java.lang.RuntimeException: 中文\\\"错误\n" +
            "\tat com.example.Main.crash(Main.kt:10)\n".repeat(3) +
            "Caused by: java.io.IOException: 中文根因\n" +
            "\tat com.example.Root.read(读取文件.kt:20)\n".repeat(500)
        for (budget in 0..256) {
            assertThat(CrashBeacon.clipStack(stack, budget).length).isLessThanOrEqualTo(budget)
        }
        val raw = testedBeacon.payload(
            fakeDatadogContext.copy(appBuildId = "build-utf8"),
            fakeRumContext,
            "java.lang.RuntimeException",
            "中文错误",
            1_000_000L,
            4_000L,
            stack
        )

        assertThat(raw.toByteArray(Charsets.UTF_8).size).isLessThanOrEqualTo(CrashBeacon.MAX_BEACON_BYTES)
        assertThat(JSONObject(raw).getString("crash_stack"))
            .contains("Caused by: java.io.IOException: 中文根因")
            .endsWith(CrashBeacon.STACK_TRUNCATED_MARK)
    }

    @Test
    fun `M never build a body from the whole stack W stackWithinBeacon() { huge stack }`() {
        val stack = "x\n".repeat(32_000)
        var longest = 0

        val kept = CrashBeacon.stackWithinBeacon(stack) { candidate ->
            longest = maxOf(longest, candidate.length)
            """{"crash_stack":"$candidate"}"""
        }

        assertThat(longest).isLessThanOrEqualTo(CrashBeacon.MAX_BEACON_BYTES)
        assertThat(kept).isNotEmpty()
    }

    @Test
    fun `M leave the stack out W stackWithinBeacon() { no clip fits }`() {
        val kept = CrashBeacon.stackWithinBeacon("frame\n".repeat(100)) { "x".repeat(CrashBeacon.MAX_BEACON_BYTES + 1) }

        assertThat(kept).isEmpty()
    }

    @Test
    fun `M report it failed W send() { intake refuses it }`() {
        whenever(mockCall.execute()) doReturn response(500)

        assertThat(send().status).isEqualTo(CrashBeacon.STATUS_FAILED)
    }

    @Test
    fun `M report it failed W send() { request fails }`() {
        whenever(mockCall.execute()) doThrow IOException("unreachable")

        assertThat(send().status).isEqualTo(CrashBeacon.STATUS_FAILED)
    }

    @Test
    fun `M stop waiting at the timeout W send() { intake does not answer }`() {
        val release = CountDownLatch(1)
        whenever(mockCall.execute()) doAnswer {
            release.await(5, TimeUnit.SECONDS)
            response(202)
        }
        configuration.timeoutMs = 500

        val start = System.nanoTime()
        val result = send()
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        release.countDown()

        assertThat(result.status).isEqualTo(CrashBeacon.STATUS_TIMEOUT)
        assertThat(waitedMs).isLessThan(1_000L)
    }

    @Test
    fun `M skip at once without the beacon thread W send() { background, context read would block }`() {
        inForeground = false
        val start = System.nanoTime()

        val result = checkNotNull(
            testedBeacon.send(
                datadogContext = {
                    Thread.sleep(60_000)
                    fakeDatadogContext
                },
                crashType = "java.lang.IllegalStateException",
                message = "boom",
                crashTimeMs = 1_000_000L,
                timeSinceAppStartMs = 4_000L
            )
        )

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_SKIPPED)
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(200L)
    }

    @Test
    fun `M skip a persisted background crash W app returned to foreground before sending`() {
        val result = testedBeacon.send(
            { fakeDatadogContext },
            "IllegalStateException",
            "boom",
            9999L,
            500L,
            persistedForeground = false
        )

        assertThat(result?.beacon?.status).isEqualTo(CrashBeacon.STATUS_SKIPPED)
        verify(mockCallFactory, never()).newCall(any())
    }

    @Test
    fun `M count front and visible apps only W isUserVisible()`() {
        assertThat(CrashBeacon.isUserVisible(100)).isTrue // IMPORTANCE_FOREGROUND
        assertThat(CrashBeacon.isUserVisible(200)).isTrue // IMPORTANCE_VISIBLE (split screen, PiP)
        assertThat(CrashBeacon.isUserVisible(125)).isFalse // IMPORTANCE_FOREGROUND_SERVICE
        assertThat(CrashBeacon.isUserVisible(400)).isFalse // IMPORTANCE_CACHED
    }

    @Test
    fun `M skip it W send() { app in the background }`() {
        inForeground = false

        assertSkipped()
    }

    @Test
    fun `M skip it W send() { console turned beacons off }`() {
        configuration.enabled = false

        assertSkipped()
    }

    @Test
    fun `M skip it W send() { tracking consent not granted }`() {
        fakeDatadogContext = fakeDatadogContext.copy(trackingConsent = TrackingConsent.PENDING)

        assertSkipped()
    }

    @Test
    fun `M skip it W send() { session not tracked }`() {
        fakeDatadogContext = fakeDatadogContext.copy(
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to
                    fakeRumContext.copy(sessionState = RumSessionScope.State.NOT_TRACKED).toMap()
            )
        )

        assertSkipped()
    }

    @Test
    fun `M send no second beacon W send() { a second crash in the same process }`() {
        whenever(mockCall.execute()) doReturn response(202)
        send()

        val second = testedBeacon.send(
            datadogContext = { fakeDatadogContext },
            crashType = "java.lang.IllegalStateException",
            message = "again",
            crashTimeMs = 2_000_000L,
            timeSinceAppStartMs = 5_000L
        )

        assertThat(second).isNull()
        verify(mockCallFactory).newCall(any())
    }

    @Test
    fun `M report it failed without throwing W send() { reading the context throws }`() {
        val result = send(readContext = { throw OutOfMemoryError("no room left") })

        assertThat(result.status).isEqualTo(CrashBeacon.STATUS_FAILED)
        verify(mockCallFactory, never()).newCall(any())
    }

    @Test
    fun `M report it failed W send() { no SDK context }`() {
        assertThat(send(readContext = { null }).status).isEqualTo(CrashBeacon.STATUS_FAILED)
    }

    @Test
    fun `M stop waiting at the timeout W send() { reading the context blocks }`() {
        val release = CountDownLatch(1)
        configuration.timeoutMs = 500

        val start = System.nanoTime()
        val result = send(readContext = {
            release.await(5, TimeUnit.SECONDS)
            fakeDatadogContext
        })
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        release.countDown()

        assertThat(result.status).isEqualTo(CrashBeacon.STATUS_TIMEOUT)
        assertThat(waitedMs).isLessThan(1_000L)
    }

    @Test
    fun `M hand out the beacon's date before the request leaves W send() { onDispatch }`() {
        val dispatched = mutableListOf<Long>()
        whenever(mockCall.execute()) doAnswer {
            assertThat(dispatched).hasSize(1)
            response(202)
        }

        val result = checkNotNull(
            testedBeacon.send(
                datadogContext = { fakeDatadogContext },
                crashType = "SIGSEGV",
                message = "NDK crash detected with signal: SIGSEGV",
                crashTimeMs = 1_000_000L,
                timeSinceAppStartMs = 4_000L,
                onDispatch = { dispatched += it }
            )
        )

        assertThat(dispatched).containsExactly(result.crashDate)
    }

    @Test
    fun `M hand out the crash id before sending W send() { onCrashId }`() {
        val seen = mutableListOf<String>()
        whenever(mockCall.execute()) doAnswer {
            assertThat(seen).containsExactly(testedBeacon.crashId)
            response(202)
        }

        val result = checkNotNull(
            testedBeacon.send(
                datadogContext = { fakeDatadogContext },
                crashType = "SIGSEGV",
                message = "NDK crash detected with signal: SIGSEGV",
                crashTimeMs = 1_000_000L,
                timeSinceAppStartMs = 4_000L,
                onCrashId = { seen += it }
            )
        )

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_SENT)
        assertThat(seen).containsExactly(testedBeacon.crashId)
    }

    @Test
    fun `M send nothing W send() { the crash id cannot be recorded }`() {
        val result = checkNotNull(
            testedBeacon.send(
                datadogContext = { fakeDatadogContext },
                crashType = "SIGSEGV",
                message = "NDK crash detected with signal: SIGSEGV",
                crashTimeMs = 1_000_000L,
                timeSinceAppStartMs = 4_000L,
                onCrashId = { throw java.io.IOException("disk full") }
            )
        )

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_FAILED)
        verify(mockCallFactory, never()).newCall(any())
    }

    @Test
    fun `M arm with the console's switch and wait W armState()`() {
        assertThat(testedBeacon.armState()).isEqualTo(true to CrashBeacon.DEFAULT_TIMEOUT_MS)

        configuration.enabled = false
        configuration.timeoutMs = 1500

        assertThat(testedBeacon.armState()).isEqualTo(false to 1500)
    }

    @Test
    fun `M draw one crash id per process W crashId`() {
        assertThat(testedBeacon.crashId).isEqualTo(testedBeacon.crashId)
        assertThat(testedBeacon.crashId).matches("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$")
    }

    @Test
    fun `M send the first crash of a withheld session W send()`() {
        fakeDatadogContext = fakeDatadogContext.copy(
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to fakeRumContext.copy(sessionState = RumSessionScope.State.WITHHELD).toMap()
            )
        )
        whenever(mockCall.execute()) doReturn response(202)

        assertThat(send().status).isEqualTo(CrashBeacon.STATUS_SENT)
        verify(mockCallFactory).newCall(any())
    }

    @Test
    fun `M flag the session as sampled for error W send() { withheld session }`() {
        fakeDatadogContext = fakeDatadogContext.copy(
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to fakeRumContext.copy(
                    sessionState = RumSessionScope.State.WITHHELD,
                    sampledForError = true
                ).toMap()
            )
        )
        whenever(mockCall.execute()) doReturn response(202)

        send()

        val body = sentBody()
        assertThat(body.getBoolean("session_sampled_for_error")).isTrue()
        assertThat(body.getBoolean("session_sampled")).isFalse()
        assertThat(body.getBoolean("in_foreground")).isTrue()
    }

    @Test
    fun `M flag the session as sampled for error W send() { session released by an earlier error }`() {
        // Released by its first error, the session is collected again, but still not part of the
        // sample: its views keep `session.sampled_for_error`, and so does its crash.
        fakeDatadogContext = fakeDatadogContext.copy(
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to fakeRumContext.copy(
                    sessionState = RumSessionScope.State.TRACKED,
                    sampledForError = true
                ).toMap()
            )
        )
        whenever(mockCall.execute()) doReturn response(202)

        send()

        val body = sentBody()
        assertThat(body.getBoolean("session_sampled_for_error")).isTrue()
        assertThat(body.getBoolean("session_sampled")).isFalse()
        assertThat(body.getBoolean("in_foreground")).isTrue()
    }

    @Test
    fun `M omit the sampled for error flag W send() { sampled session }`() {
        whenever(mockCall.execute()) doReturn response(202)

        send()

        val body = sentBody()
        assertThat(body.has("session_sampled_for_error")).isFalse()
        assertThat(body.getBoolean("session_sampled")).isTrue()
        assertThat(body.getBoolean("in_foreground")).isTrue()
    }

    @Test
    fun `M not keep the flag of the previous session W send() { feature context merged }`() {
        // The RUM feature context is merged key by key: the next session must overwrite the flag.
        val merged = fakeRumContext.copy(sampledForError = true).toMap() +
            fakeRumContext.copy(sessionId = "1f2c6b1e-6d55-4f5e-9a51-0c1b8a1e2f3d").toMap()
        fakeDatadogContext = fakeDatadogContext.copy(
            featuresContext = mapOf(Feature.RUM_FEATURE_NAME to merged)
        )
        whenever(mockCall.execute()) doReturn response(202)

        send()

        assertThat(sentBody().has("session_sampled_for_error")).isFalse()
    }

    @Test
    fun `M skip an expired session W send()`() {
        fakeDatadogContext = fakeDatadogContext.copy(
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to fakeRumContext.copy(sessionState = RumSessionScope.State.EXPIRED).toMap()
            )
        )

        assertSkipped()
    }

    @Test
    fun `M skip a stopped withheld session W send()`() {
        fakeDatadogContext = fakeDatadogContext.copy(
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to fakeRumContext.copy(
                    sessionState = RumSessionScope.State.WITHHELD,
                    isSessionActive = false
                ).toMap()
            )
        )

        assertSkipped()
    }

    @Test
    fun `M never read or send unfiltered context W send() { custom error mapper }`() {
        testedBeacon = CrashBeacon(
            url = "https://rum.example.com/api/v2/rum/crash",
            applicationId = "app-id",
            callFactory = mockCallFactory,
            executor = executor,
            internalLogger = mockInternalLogger,
            configuration = configuration,
            isInForeground = { true },
            hasCustomErrorEventMapper = true
        )

        val result = send(readContext = { error("Must not read unfiltered context") })

        assertThat(result.status).isEqualTo(CrashBeacon.STATUS_SKIPPED)
        assertThat(result.duration).isZero()
        verify(mockCallFactory, never()).newCall(any())
    }

    @Test
    fun `M keep the launch day after clock sync W send() { view offset differs from current offset }`() {
        // Device crash at 2026-11-04 00:01 UTC; the process started two minutes earlier.
        val crashTimeMs = 1_793_750_460_000L
        val timeSinceAppStartMs = 120_000L
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = 120_000L),
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to fakeRumContext.copy(viewTimestampOffset = 0L).toMap()
            )
        )
        whenever(mockCall.execute()) doReturn response(202)

        val result = checkNotNull(
            testedBeacon.send(
                { fakeDatadogContext },
                "java.lang.IllegalStateException",
                "boom",
                crashTimeMs,
                timeSinceAppStartMs
            )
        )

        val body = argumentCaptor<Request>().run {
            verify(mockCallFactory).newCall(capture())
            JSONObject(Buffer().also { firstValue.body!!.writeTo(it) }.readUtf8())
        }
        assertThat(result.crashDate).isEqualTo(crashTimeMs)
        assertThat(body.getLong("date")).isEqualTo(result.crashDate)
        assertThat(body.getLong("launch_time")).isEqualTo(crashTimeMs - timeSinceAppStartMs)
    }

    @Test
    fun `M freeze the fallback date W send() { no active view }`() {
        fakeDatadogContext = fakeDatadogContext.copy(
            time = fakeDatadogContext.time.copy(serverTimeOffsetMs = 120_000L),
            featuresContext = mapOf(
                Feature.RUM_FEATURE_NAME to fakeRumContext.copy(viewId = null).toMap()
            )
        )
        whenever(mockCall.execute()) doReturn response(202)

        val result = checkNotNull(
            testedBeacon.send({ fakeDatadogContext }, "java.lang.IllegalStateException", "boom", 1_000_000L, 4_000L)
        )

        assertThat(result.crashDate).isEqualTo(1_120_000L)
    }

    @Test
    fun `M keep the dispatched date W send() { request times out }`() {
        val release = CountDownLatch(1)
        configuration.timeoutMs = 500
        whenever(mockCall.execute()) doAnswer {
            release.await(5, TimeUnit.SECONDS)
            response(202)
        }

        val result = try {
            checkNotNull(
                testedBeacon.send(
                    { fakeDatadogContext },
                    "java.lang.IllegalStateException",
                    "boom",
                    1_000_000L,
                    4_000L
                )
            )
        } finally {
            release.countDown()
        }

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_TIMEOUT)
        assertThat(result.crashDate).isEqualTo(1_000_000L + fakeRumContext.viewTimestampOffset)
        verify(mockCallFactory).newCall(any())
    }

    @Test
    fun `M send nothing after the wait expires W send() { context ignores interruption }`() {
        val release = CountDownLatch(1)
        configuration.timeoutMs = 500
        val result = send(readContext = {
            while (release.count > 0) {
                try {
                    release.await()
                } catch (_: InterruptedException) {
                    // Simulate an SDK context read which cannot be cancelled.
                }
            }
            fakeDatadogContext
        })
        release.countDown()
        executor.shutdown()
        assertThat(executor.awaitTermination(2, TimeUnit.SECONDS)).isTrue

        assertThat(result.status).isEqualTo(CrashBeacon.STATUS_TIMEOUT)
        verify(mockCallFactory, never()).newCall(any())
    }

    // region Internal

    @Test
    fun `M stop before HTTP W send() { dispatch date cannot be persisted }`() {
        val result = checkNotNull(
            testedBeacon.send(
                { fakeDatadogContext },
                "SIGSEGV",
                "native crash",
                5_000L,
                4_000L,
                onDispatch = { throw IOException("disk full") }
            )
        )

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_FAILED)
        assertThat(result.crashDate).isNull()
        verify(mockCallFactory, never()).newCall(any())
    }

    @Test
    fun `M stop before HTTP W send() { dispatch persistence outlives native wait }`() {
        val release = CountDownLatch(1)
        val result = try {
            checkNotNull(
                testedBeacon.send(
                    { fakeDatadogContext },
                    "SIGSEGV",
                    "native crash",
                    5_000L,
                    4_000L,
                    onDispatch = {
                        while (release.count > 0) {
                            try {
                                release.await()
                            } catch (_: InterruptedException) {
                                // Disk IO may outlive interruption.
                            }
                        }
                    },
                    waitTimeoutMs = 100L
                )
            )
        } finally {
            release.countDown()
        }
        executor.shutdown()
        assertThat(executor.awaitTermination(2, TimeUnit.SECONDS)).isTrue

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_TIMEOUT)
        assertThat(result.crashDate).isNull()
        verify(mockCallFactory, never()).newCall(any())
    }

    @Test
    fun `M use the frozen native budget W send() { remote timeout changed }`() {
        configuration.timeoutMs = 2_000
        whenever(mockCall.execute()) doReturn response(202)

        val result = checkNotNull(
            testedBeacon.send(
                { fakeDatadogContext },
                "SIGSEGV",
                "native crash",
                5_000L,
                4_000L,
                waitMarginMs = 250L,
                waitTimeoutMs = 500L
            )
        )

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_SENT)
        assertThat(mockCall.timeout().timeoutNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(150L))
    }

    @Test
    fun `M send nothing W send() { native wait already exhausted }`() {
        val result = checkNotNull(
            testedBeacon.send(
                { fakeDatadogContext },
                "SIGSEGV",
                "native crash",
                5_000L,
                4_000L,
                waitMarginMs = 250L,
                waitTimeoutMs = 200L
            )
        )

        assertThat(result.beacon.status).isEqualTo(CrashBeacon.STATUS_TIMEOUT)
        verify(mockCallFactory, never()).newCall(any())
    }

    private fun send(
        crashTimeMs: Long = 1_000_000L,
        timeSinceAppStartMs: Long = 4_000L,
        readContext: () -> DatadogContext? = { fakeDatadogContext }
    ) = checkNotNull(
        testedBeacon.send(
            datadogContext = readContext,
            crashType = IllegalStateException::class.java.canonicalName!!,
            message = "boom",
            crashTimeMs = crashTimeMs,
            timeSinceAppStartMs = timeSinceAppStartMs
        )
    ).beacon

    private fun sentBody(): JSONObject = argumentCaptor<Request>().run {
        verify(mockCallFactory).newCall(capture())
        JSONObject(Buffer().also { firstValue.body!!.writeTo(it) }.readUtf8())
    }

    private fun assertSkipped() {
        val result = send()

        assertThat(result.status).isEqualTo(CrashBeacon.STATUS_SKIPPED)
        verify(mockCallFactory, never()).newCall(any())
    }

    private fun response(code: Int): Response = Response.Builder()
        .request(Request.Builder().url("https://rum.example.com/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("")
        .body("".toResponseBody())
        .build()

    // endregion
}
