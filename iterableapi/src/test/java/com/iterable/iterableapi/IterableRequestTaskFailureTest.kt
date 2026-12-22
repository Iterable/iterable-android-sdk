package com.iterable.iterableapi

import android.os.Looper
import com.iterable.iterableapi.IterableResponseObject.Category
import com.iterable.iterableapi.unit.TestRunner
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(TestRunner::class)
class IterableRequestTaskFailureTest {
    private var previousApi: IterableApi? = null
    private var previousHandlers: String? = null

    @Before
    fun setUp() {
        previousApi = IterableApi.sharedInstance
        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests()
        ReflectionHelpers.setField(IterableApi.sharedInstance, "authManager",
            ImmediateRefreshAuthManager(IterableApi.sharedInstance))
        previousHandlers = System.getProperty(HANDLERS)
        System.setProperty(HANDLERS, com.iterable.iterableapi.testprotocol.failing.Handler.PACKAGES)
    }

    @After
    fun tearDown() {
        IterableApi.sharedInstance = previousApi
        IterableRequestTask.overrideUrl = null
        if (previousHandlers == null) System.clearProperty(HANDLERS) else System.setProperty(HANDLERS, previousHandlers!!)
    }

    @Test
    fun `typed handler gets one failure with the right type on every online path`() {
        for (path in paths) {
            val handler = TypedHandler()
            val requests = send(path, handler)

            assertEquals("$path requests", path.requests, requests)
            assertEquals("$path legacy calls", 0, handler.legacyCalls)
            assertEquals("$path typed calls", 1, handler.failures.size)
            val failure = handler.failures[0]
            if (path.retriable) {
                assertTrue("$path retriable, was $failure", failure is IterableResponseObject.RetriableFailure)
            } else {
                assertTrue("$path terminal, was $failure", failure is IterableResponseObject.TerminalFailure)
                assertEquals("$path exhausted", path.exhausted,
                    (failure as IterableResponseObject.TerminalFailure).isRetriesExhausted)
            }
            assertEquals("$path category", path.category, failure.category)
            assertEquals("$path status", path.status, failure.httpStatusCode)
            assertEquals("$path iterableCode", path.iterableCode, failure.iterableCode)
            assertEquals("$path reason", path.reason, failure.reason)
            assertEquals("$path json", path.json, failure.responseJson?.toString())
        }
    }

    @Test
    fun `legacy handler gets one call with the same reason and JSON on every online path`() {
        for (path in paths) {
            val handler = LegacyHandler()
            send(path, handler)

            assertEquals("$path legacy calls", listOf(path.reason to path.json), handler.calls)
        }
    }

    @Test
    fun `typed failure is delivered on the main thread when the request runs on a background thread`() {
        val background = Executors.newSingleThreadExecutor()
        try {
            for (path in paths.filter { it.name == "400" || it.name == "5xx until the deadline" }) {
                val handler = TypedHandler()
                send(path, handler, background, IterableExecutors.main()) {
                    background.submit {}.get(5, TimeUnit.SECONDS)
                    shadowOf(Looper.getMainLooper()).idle()
                }

                assertEquals("$path typed calls", 1, handler.failures.size)
                assertSame("$path thread", Looper.getMainLooper().thread, handler.threads.single())
            }
        } finally {
            background.shutdownNow()
        }
    }

    private fun send(
        path: OnlinePath,
        handler: IterableHelper.FailureHandler,
        requestExecutor: Executor = Executor(Runnable::run),
        callbackExecutor: Executor = Executor(Runnable::run),
        drain: () -> Unit = {}
    ): Int {
        val clock = ManualClock().apply { now = 1_000L }
        val retries = PendingRetries()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    clock.now += path.millisPerRequest
                    return path.responses.getOrElse(requestCount - 1) { path.responses.last() }()
                }
            }
            start()
        }
        IterableRequestTask.overrideUrl = path.url ?: server.url("/").toString()
        val request = IterableApiRequest("api-key", "api/test", JSONObject(), path.type, "token", null, handler)
            .apply { networkRetryPolicy = path.policy }
        try {
            IterableRequestDispatcher(requestExecutor, requestExecutor, callbackExecutor, retries, clock).execute(request)
            drain()
            var retried = 0
            while (retries.tasks.isNotEmpty() && retried < 10) {
                if (path.expireBeforeRetry) clock.now = 600_000L
                retries.tasks.removeAt(0).run()
                drain()
                retried++
            }
            return if (path.url == null) server.requestCount else 1 + retried
        } finally {
            server.shutdown()
        }
    }

    private data class OnlinePath(
        val name: String,
        val policy: IterableNetworkRetryPolicy?,
        val retriable: Boolean,
        val exhausted: Boolean,
        val category: Category,
        val status: Int?,
        val reason: String,
        val json: String?,
        val requests: Int,
        val iterableCode: String? = null,
        val type: String = IterableApiRequest.POST,
        val url: String? = null,
        val responses: List<() -> MockResponse> = listOf { MockResponse().setResponseCode(500).setBody("{}") },
        val millisPerRequest: Long = 0L,
        val expireBeforeRetry: Boolean = false
    ) {
        override fun toString() = "$name policy=${policy != null}"
    }

    private val policy = IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).setMaxAttempts(3).build()
    private val serverError = """{"httpStatusCode":500}"""
    private val badParams = { MockResponse().setResponseCode(400).setBody("""{"msg":"Bad params","code":"BadParams"}""") }
    private val rateLimited = { MockResponse().setResponseCode(429).setBody("{}") }
    private val jwt401 = { MockResponse().setResponseCode(401).setBody("""{"code":"InvalidJwtPayload"}""") }
    private val ok = { MockResponse().setResponseCode(200).setBody("{}") }
    private val redirect = { MockResponse().setResponseCode(302).setBody("{}") }
    private val status600 = { MockResponse().setResponseCode(600).setBody("{}") }
    private val emptyOk = { MockResponse().setResponseCode(200) }

    private val paths = listOf(
        OnlinePath("5xx until max attempts", policy, false, true, Category.SERVER_ERROR, 500,
            "Internal Server Error", serverError, requests = 3),
        OnlinePath("5xx until the deadline", policy, false, true, Category.SERVER_ERROR, 500,
            "Internal Server Error", serverError, requests = 1, millisPerRequest = 57_000L, expireBeforeRetry = true),
        OnlinePath("5xx after the legacy retries", null, false, true, Category.SERVER_ERROR, 500,
            "Internal Server Error", serverError, requests = 7),
        OnlinePath("connect timeout until max attempts", policy, false, true, Category.NETWORK, null,
            "connect timed out", null, requests = 3, url = "failing://connect-timeout/"),
        OnlinePath("connect timeout", null, false, false, Category.NETWORK, null,
            "connect timed out", null, requests = 1, url = "failing://connect-timeout/"),
        OnlinePath("POST read timeout after send", policy, false, false, Category.NETWORK, null,
            "Read timed out", null, requests = 1, url = "failing://read-timeout/"),
        OnlinePath("POST read timeout after send", null, false, false, Category.NETWORK, null,
            "Read timed out", null, requests = 1, url = "failing://read-timeout/"),
        OnlinePath("400", policy, false, false, Category.CLIENT_ERROR, 400, "Bad params",
            """{"msg":"Bad params","code":"BadParams","httpStatusCode":400}""", requests = 1,
            iterableCode = "BadParams", responses = listOf(badParams)),
        OnlinePath("400", null, false, false, Category.CLIENT_ERROR, 400, "Bad params",
            """{"msg":"Bad params","code":"BadParams","httpStatusCode":400}""", requests = 1,
            iterableCode = "BadParams", responses = listOf(badParams)),
        OnlinePath("429", policy, false, false, Category.RATE_LIMITED, 429, "Invalid Request",
            """{"httpStatusCode":429}""", requests = 1, responses = listOf(rateLimited)),
        OnlinePath("429", null, false, false, Category.RATE_LIMITED, 429, "Invalid Request",
            """{"httpStatusCode":429}""", requests = 1, responses = listOf(rateLimited)),
        OnlinePath("302", policy, false, false, Category.SERVER_ERROR, 302, "Received non-200 response: 302",
            """{"httpStatusCode":302}""", requests = 1, responses = listOf(redirect)),
        OnlinePath("302", null, false, false, Category.SERVER_ERROR, 302, "Received non-200 response: 302",
            """{"httpStatusCode":302}""", requests = 1, responses = listOf(redirect)),
        OnlinePath("600", policy, false, false, Category.SERVER_ERROR, 600, "Internal Server Error",
            """{"httpStatusCode":600}""", requests = 1, responses = listOf(status600)),
        OnlinePath("600 after the legacy retries", null, false, true, Category.SERVER_ERROR, 600,
            "Internal Server Error", """{"httpStatusCode":600}""", requests = 7, responses = listOf(status600)),
        OnlinePath("200 without a body", policy, false, false, Category.SDK, 200, "No data received", null,
            requests = 1, responses = listOf(emptyOk)),
        OnlinePath("200 without a body", null, false, false, Category.SDK, 200, "No data received", null,
            requests = 1, responses = listOf(emptyOk)),
        OnlinePath("JWT 401 with a token refresh", policy, true, false, Category.AUTH, 401,
            "JWT Authorization header error", """{"code":"InvalidJwtPayload","httpStatusCode":401}""",
            requests = 2, iterableCode = "InvalidJwtPayload", responses = listOf(jwt401, ok)),
        OnlinePath("JWT 401 with a token refresh", null, true, false, Category.AUTH, 401,
            "JWT Authorization header error", """{"code":"InvalidJwtPayload","httpStatusCode":401}""",
            requests = 2, iterableCode = "InvalidJwtPayload", responses = listOf(jwt401, ok))
    )

    private class TypedHandler : IterableHelper.FailureResultHandler {
        val failures = mutableListOf<IterableResponseObject.Failure>()
        val threads = mutableListOf<Thread>()
        var legacyCalls = 0

        override fun onFailure(reason: String, data: JSONObject?) {
            legacyCalls++
        }

        override fun onFailureResult(failure: IterableResponseObject.Failure) {
            failures += failure
            threads += Thread.currentThread()
        }
    }

    private class LegacyHandler : IterableHelper.FailureHandler {
        val calls = mutableListOf<Pair<String, String?>>()

        override fun onFailure(reason: String, data: JSONObject?) {
            calls += reason to data?.toString()
        }
    }

    private class ManualClock : IterableRequestDispatcher.Clock {
        @Volatile var now = 0L
        override fun elapsedRealtimeMillis() = now
    }

    private class PendingRetries : IterableRequestDispatcher.RetryScheduler {
        val tasks = mutableListOf<Runnable>()
        override fun schedule(runnable: Runnable, delayMs: Long) {
            tasks += runnable
        }
    }

    private companion object {
        const val HANDLERS = "java.protocol.handler.pkgs"
    }
}
