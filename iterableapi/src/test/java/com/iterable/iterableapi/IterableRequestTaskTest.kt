package com.iterable.iterableapi

import com.iterable.iterableapi.unit.TestRunner
import java.net.MalformedURLException
import java.net.URL
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.times
import org.mockito.Mockito.`when`
import org.robolectric.util.ReflectionHelpers

@RunWith(TestRunner::class)
class IterableRequestTaskTest {
    private lateinit var requestDispatcher: IterableRequestDispatcher

    @Before
    fun setUp() {
        requestDispatcher = mock(IterableRequestDispatcher::class.java)
        `when`(requestDispatcher.elapsedRealtimeMillis()).thenReturn(1_000L)
    }

    @Test
    fun `server errors follow the legacy retry schedule`() {
        val expectedDelays = longArrayOf(0, 0, 0, 6000, 8000, 10000)

        for (code in intArrayOf(500, 503, 599)) {
            for (retryCount in expectedDelays.indices) {
                val success = mock(IterableHelper.SuccessHandler::class.java)
                val failure = mock(IterableHelper.FailureHandler::class.java)
                val request = request(success, failure)

                IterableRequestTask(request, retryCount, requestDispatcher).handleResponse(serverError(code))

                verify(requestDispatcher).retry(request, retryCount + 1, expectedDelays[retryCount])
                verifyNoInteractions(success, failure)
            }
        }
    }

    @Test
    fun `code 0 and client errors are not retried by the legacy loop`() {
        for (code in intArrayOf(0, 400, 401, 404, 429)) {
            val failure = mock(IterableHelper.FailureHandler::class.java)

            IterableRequestTask(request(onFailure = failure), 0, requestDispatcher).handleResponse(
                IterableApiResponse.failure(code, null, null, "error $code")
            )

            val delivered = failureOf(failure)
            assertEquals("error $code", delivered.reason)
            assertNull(delivered.responseJson)
        }
        verifyNoRetry()
    }

    @After
    fun tearDown() {
        IterableRequestTask.overrideUrl = null
    }

    @Test
    fun `policy retries server errors with fixed spacing until max attempts`() {
        for (retryCount in 0..3) {
            val request = policyRequest()

            IterableRequestTask(request, retryCount, requestDispatcher).handleResponse(serverError())

            verify(requestDispatcher).retry(request, retryCount + 1, 2000)
        }
        val failure = mock(IterableHelper.FailureHandler::class.java)

        IterableRequestTask(policyRequest(failure), 4, requestDispatcher).handleResponse(serverError())

        assertEquals("Server unavailable", failureOf(failure).reason)
    }

    @Test
    fun `policy stops retrying at the total deadline`() {
        // The default 60 s deadline, minus the 2 s delay and the start margin.
        val lastApproval = 60_000L - 2_000L - IterableNetworkRetryClassifier.RETRY_START_TOLERANCE_MILLIS
        val request = policyRequest()
        `when`(requestDispatcher.elapsedRealtimeMillis()).thenReturn(1_000L + lastApproval)
        IterableRequestTask(request, 1, requestDispatcher).handleResponse(serverError())
        verify(requestDispatcher).retry(request, 2, 2000)

        val failure = mock(IterableHelper.FailureHandler::class.java)
        `when`(requestDispatcher.elapsedRealtimeMillis()).thenReturn(1_000L + lastApproval + 1)
        IterableRequestTask(policyRequest(failure), 1, requestDispatcher).handleResponse(serverError())

        assertEquals("Server unavailable", failureOf(failure).reason)
        verify(requestDispatcher, times(1).description("only the first call retried"))
            .retry(any(IterableApiRequest::class.java), anyInt(), anyLong())
    }

    @Test
    fun `policy retries a network failure`() {
        val request = policyRequest()

        IterableRequestTask(request, 0, requestDispatcher).handleResponse(
            IterableApiResponse.networkFailure(null, "timeout")
        )

        verify(requestDispatcher).retry(request, 1, 2000)
    }

    @Test
    fun `policy treats client errors, other code 0 failures and failed 2xx as terminal`() {
        val terminal = listOf(
            IterableApiResponse.failure(429, null, null, "Too many requests"),
            IterableApiResponse.failure(400, null, null, "Invalid Request"),
            IterableApiResponse.failure(401, null, jwtError(), "JWT Authorization header error"),
            IterableApiResponse.failure(0, null, null, "SSL handshake failed"),
            IterableApiResponse.failure(200, "", null, "No data received"),
            IterableApiResponse.failure(200, null, null, "Read timed out"),
            IterableApiResponse.failure(204, "", null, "Received non-200 response: 204")
        )
        for (response in terminal) {
            val failure = mock(IterableHelper.FailureHandler::class.java)

            IterableRequestTask(policyRequest(failure), 0, requestDispatcher).handleResponse(response)

            assertEquals(response.errorMessage, failureOf(failure).reason)
        }
        verifyNoRetry()
    }

    @Test
    fun `legacy loop ignores the network failure marker`() {
        val failure = mock(IterableHelper.FailureHandler::class.java)

        IterableRequestTask(request(onFailure = failure), 0, requestDispatcher).handleResponse(
            IterableApiResponse.networkFailure(null, "timeout")
        )

        val delivered = failureOf(failure)
        assertEquals("timeout", delivered.reason)
        assertNull(delivered.responseJson)
        verifyNoRetry()
    }

    @Test
    fun `policy applies only when enabled locally and by remote autoRetry`() {
        for ((case, send) in onlineSends) {
            assertSame(case, enabledPolicy, activePolicyFor(enabledPolicy, autoRetry = true, send))
            assertNull(case, activePolicyFor(enabledPolicy, autoRetry = false, send))
            assertNull(case, activePolicyFor(IterableNetworkRetryPolicy.DEFAULT, autoRetry = true, send))
        }
    }

    @Test
    fun `auth retry keeps the policy, the attempt count and the deadline start`() {
        val request = policyRequest().apply { networkRetryAttempts = 3 }
        `when`(requestDispatcher.elapsedRealtimeMillis()).thenReturn(31_000L)

        IterableRequestTask.retryRequestWithNewAuthToken("fresh-token", request, requestDispatcher)

        val captor = ArgumentCaptor.forClass(IterableApiRequest::class.java)
        verify(requestDispatcher).executeRetry(captor.capture(), eq(2))
        assertSame(enabledPolicy, captor.value.networkRetryPolicy)
        assertEquals(1_000L, captor.value.networkRetryStartMillis)
    }

    @Test
    fun `deadline starts at the first attempt and is not restarted by retries`() {
        val clock = ManualClock().apply { now = 100_000L }
        val retries = PendingRetries()
        val failure = mock(IterableHelper.FailureHandler::class.java)
        val server = MockWebServer().apply {
            repeat(5) { enqueue(MockResponse().setResponseCode(500).setBody("{}")) }
            start()
        }
        IterableRequestTask.overrideUrl = server.url("/").toString()

        try {
            // 0 is the unset start of a fresh request, so the first attempt stamps it.
            dispatcher(clock, retries).execute(policyRequest(failure).apply { networkRetryStartMillis = 0L })
            assertEquals(1, retries.tasks.size)

            // Past the last approval (57_500) and before the deadline (60_000), so it is sent but not retried.
            clock.now = 100_000L + 58_500L
            retries.runNext()

            assertEquals(2, server.requestCount)
            assertTrue("not retried past the last approval", retries.tasks.isEmpty())
            assertEquals("Internal Server Error", failureOf(failure).reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `retry that starts after the total deadline is not sent and delivers the failure`() {
        val clock = ManualClock()
        val retries = PendingRetries()
        val failure = mock(IterableHelper.FailureHandler::class.java)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    clock.now += 57_000L
                    return MockResponse().setResponseCode(500).setBody("{}")
                }
            }
            start()
        }
        IterableRequestTask.overrideUrl = server.url("/").toString()

        try {
            dispatcher(clock, retries).execute(policyRequest(failure))
            assertEquals(1, retries.tasks.size)
            verifyNoInteractions(failure)

            clock.now = 600_000L
            retries.runNext()

            assertEquals(1, server.requestCount)
            assertTrue(retries.tasks.isEmpty())
            assertEquals("Internal Server Error", failureOf(failure).reason)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `retry approved at the last moment is sent when it starts within the tolerance`() {
        val clock = ManualClock()
        val retries = PendingRetries()
        val success = mock(IterableHelper.SuccessHandler::class.java)
        val failure = mock(IterableHelper.FailureHandler::class.java)
        val deadline = 60_000L
        val lastApproval = 57_500L
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (requestCount == 1) {
                        clock.now = lastApproval
                        return MockResponse().setResponseCode(500).setBody("{}")
                    }
                    return MockResponse().setResponseCode(200).setBody("{}")
                }
            }
            start()
        }
        IterableRequestTask.overrideUrl = server.url("/").toString()

        try {
            dispatcher(clock, retries).execute(policyRequest(failure).apply { successCallback = success })
            assertEquals(1, retries.tasks.size)

            clock.now = deadline
            retries.runNext()

            assertEquals(2, server.requestCount)
            verify(success).onSuccess(any())
            verifyNoInteractions(failure)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `JWT re-send is not counted and keeps the deadline of the same call`() {
        val previousApi = IterableApi.sharedInstance
        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests()
        ReflectionHelpers.setField(IterableApi.sharedInstance, "authManager",
            ImmediateRefreshAuthManager(IterableApi.sharedInstance))
        val rows = listOf(
            JwtResendRow(maxAttempts = 3, jwtOnAttempt = 1, refreshMillis = 0L, requests = 4),
            JwtResendRow(maxAttempts = 2, jwtOnAttempt = 1, refreshMillis = 0L, requests = 3),
            JwtResendRow(maxAttempts = 3, jwtOnAttempt = 3, refreshMillis = 0L, requests = 4),
            // The refresh ends past the last approval (57_500) of the first attempt's deadline.
            JwtResendRow(maxAttempts = 3, jwtOnAttempt = 1, refreshMillis = 58_000L, requests = 2),
            // The refresh ends past the deadline (60_000), and the re-send is still sent.
            JwtResendRow(maxAttempts = 3, jwtOnAttempt = 1, refreshMillis = 61_000L, requests = 2)
        )

        try {
            for (row in rows) {
                val clock = ManualClock().apply { now = 100_000L }
                val retries = PendingRetries()
                val server = MockWebServer().apply {
                    dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (requestCount == row.jwtOnAttempt) {
                                clock.now += row.refreshMillis
                                return MockResponse().setResponseCode(401).setBody(jwtError().toString())
                            }
                            return MockResponse().setResponseCode(500).setBody("{}")
                        }
                    }
                    start()
                }
                IterableRequestTask.overrideUrl = server.url("/").toString()
                val policy = IterableNetworkRetryPolicy.Builder().setRetryEnabled(true)
                    .setMaxAttempts(row.maxAttempts).build()

                try {
                    dispatcher(clock, retries).execute(request().apply { networkRetryPolicy = policy })
                    var guard = 0
                    while (retries.tasks.isNotEmpty() && guard++ < 10) {
                        retries.runNext()
                    }

                    assertEquals("requests sent for $row", row.requests, server.requestCount)
                } finally {
                    server.shutdown()
                }
            }
        } finally {
            IterableApi.sharedInstance = previousApi
        }
    }

    private data class JwtResendRow(val maxAttempts: Int, val jwtOnAttempt: Int, val refreshMillis: Long, val requests: Int)

    @Test
    fun `a 200 whose body breaks mid-read keeps its code and is not retried`() {
        val server = brokenSuccessBodyServer()

        try {
            for (type in listOf(IterableApiRequest.GET, IterableApiRequest.POST)) {
                val response = execute(server.url("/").toString(), type)

                assertEquals(type, 200, response.responseCode)
                assertFalse(type, response.success)
                assertFalse(type, response.networkFailure)
                assertNull(type, response.responseBody)

                val success = mock(IterableHelper.SuccessHandler::class.java)
                val failure = mock(IterableHelper.FailureHandler::class.java)
                IterableRequestTask(policyRequest(failure).apply { successCallback = success }, 0, requestDispatcher)
                    .handleResponse(response)

                failureOf(failure, "$type failure")
                verify(success, never().description("$type success")).onSuccess(any())
                verify(requestDispatcher, never().description("$type retried"))
                    .retry(any(IterableApiRequest::class.java), anyInt(), anyLong())
            }
            assertEquals("one request per type", 2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    private fun brokenSuccessBodyServer() = MockWebServer().apply {
        // A cut fixed-length body comes back without an error on the JVM, so only a chunked body fails the read.
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse()
                .setResponseCode(200)
                .setChunkedBody("{\"a\":\"" + "x".repeat(8_192) + "\"}", 1_024)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        start()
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
        fun runNext() = tasks.removeAt(0).run()
    }

    private fun dispatcher(clock: IterableRequestDispatcher.Clock, retries: PendingRetries) =
        IterableRequestDispatcher(Runnable::run, Runnable::run, Runnable::run, retries, clock)

    @Test
    fun `IO failures are retried only when they are network failures and a POST was not sent yet`() {
        val server = MockWebServer().apply { start() }
        val refused = server.url("/").toString()
        server.shutdown()
        val post = IterableApiRequest.POST
        val get = IterableApiRequest.GET
        val rows = listOf(
            IoFailureRow(post, refused, retried = true, IterableResponseObject.Category.NETWORK),
            IoFailureRow(get, refused, retried = true, IterableResponseObject.Category.NETWORK),
            IoFailureRow(post, "failing://connect-timeout/", retried = true, IterableResponseObject.Category.NETWORK),
            IoFailureRow(post, "failing://read-timeout/", retried = false, IterableResponseObject.Category.NETWORK),
            IoFailureRow(get, "failing://read-timeout/", retried = true, IterableResponseObject.Category.NETWORK),
            IoFailureRow(post, "failing://dropped/", retried = false, IterableResponseObject.Category.NETWORK),
            IoFailureRow(get, "failing://dropped/", retried = true, IterableResponseObject.Category.NETWORK),
            IoFailureRow(post, "notaprotocol://api.iterable.com/", retried = false, IterableResponseObject.Category.SDK)
        )
        val previous = System.getProperty("java.protocol.handler.pkgs")
        System.setProperty("java.protocol.handler.pkgs", com.iterable.iterableapi.testprotocol.failing.Handler.PACKAGES)
        try {
            for (row in rows) {
                val response = execute(row.url, row.type)
                assertEquals("$row code", 0, response.responseCode)
                assertEquals("$row marked", row.retried, response.networkFailure)
                assertEquals("$row network error", row.category == IterableResponseObject.Category.NETWORK, response.networkError)
                if (row.url.startsWith("notaprotocol")) {
                    val thrown = assertThrows(MalformedURLException::class.java) { URL(row.url) }
                    assertEquals("$row message", thrown.message, response.errorMessage)
                }

                val retries = PendingRetries()
                IterableRequestTask(policyRequest(type = row.type), 0, dispatcher(ManualClock().apply { now = 1_000L }, retries))
                    .handleResponse(response)
                assertEquals("$row retried", row.retried, retries.tasks.size == 1)
                assertEquals("$row category", row.category, IterableNetworkRetryClassifier.toFailure(response, false, false).category)
            }
        } finally {
            if (previous == null) {
                System.clearProperty("java.protocol.handler.pkgs")
            } else {
                System.setProperty("java.protocol.handler.pkgs", previous)
            }
        }
    }

    private data class IoFailureRow(val type: String, val url: String, val retried: Boolean, val category: IterableResponseObject.Category)

    @Test
    fun `server error after retry limit calls failure exactly once`() {
        val failure = mock(IterableHelper.FailureHandler::class.java)
        val request = request(onFailure = failure)
        val responseData = JSONObject()

        // A literal on purpose, so changing MAX_RETRY_COUNT fails this test.
        IterableRequestTask(request, 6, requestDispatcher).handleResponse(
            IterableApiResponse.failure(
                500,
                """{"msg":"Server unavailable"}""",
                responseData,
                "Server unavailable"
            )
        )

        verify(requestDispatcher, never()).retry(
            any(IterableApiRequest::class.java),
            anyInt(),
            anyLong()
        )
        val delivered = failureOf(failure)
        assertEquals("Server unavailable", delivered.reason)
        assertSame(responseData, delivered.responseJson)
        assertEquals(
            500,
            responseData.getInt(IterableConstants.HTTP_STATUS_CODE)
        )
    }

    @Test
    fun `auth retry keeps handlers only for opted-in online requests`() {
        val plain = mock(IterableHelper.SuccessHandler::class.java)
        val optedIn = IterableApiRequest.AuthRetrySuccessHandler { }
        val rows = listOf(
            Triple(IterableApiRequest.ProcessorType.ONLINE, plain, false),
            Triple(IterableApiRequest.ProcessorType.OFFLINE, plain, false),
            Triple(IterableApiRequest.ProcessorType.ONLINE, optedIn, true),
            Triple(IterableApiRequest.ProcessorType.OFFLINE, optedIn, false)
        )
        for ((processorType, success, kept) in rows) {
            val failure = mock(IterableHelper.FailureHandler::class.java)
            val request = request(success, failure).apply { setProcessorType(processorType) }
            val dispatcher = mock(IterableRequestDispatcher::class.java)

            IterableRequestTask.retryRequestWithNewAuthToken("fresh-token", request, dispatcher)

            val captor = ArgumentCaptor.forClass(IterableApiRequest::class.java)
            verify(dispatcher).executeRetry(captor.capture(), eq(0))
            val retried = captor.value
            val row = "$processorType ${if (success === optedIn) "opted in" else "plain"}"
            assertEquals(row, "fresh-token", retried.authToken)
            assertEquals(row, request.resourcePath, retried.resourcePath)
            assertSame(row, request.json, retried.json)
            assertEquals(row, IterableApiRequest.ProcessorType.ONLINE, retried.processorType)
            assertSame(row, if (kept) success else null, retried.successCallback)
            assertSame(row, if (kept) failure else null, retried.failureCallback)
        }
    }

    @Test
    fun `auth retry keeps the legacy callback and replaces token`() {
        val callback = mock(IterableHelper.IterableActionHandler::class.java)
        val request = IterableApiRequest(
            "api-key",
            "api/test",
            JSONObject(),
            IterableApiRequest.GET,
            "expired-token",
            callback
        )

        IterableRequestTask.retryRequestWithNewAuthToken(
            "fresh-token",
            request,
            requestDispatcher
        )

        val retriedRequest = captureDispatchedRequest()
        assertEquals("fresh-token", retriedRequest.authToken)
        assertSame(callback, retriedRequest.legacyCallback)
    }

    @Test
    fun `auth retry preserves a stale request guard`() {
        val request = request().apply {
            setRetryState { false }
        }

        IterableRequestTask.retryRequestWithNewAuthToken(
            "fresh-token",
            request,
            requestDispatcher
        )

        assertFalse(captureDispatchedRequest().canRetry())
    }

    private val enabledPolicy = IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).build()

    private fun policyRequest(
        onFailure: IterableHelper.FailureHandler? = null,
        type: String = IterableApiRequest.POST
    ): IterableApiRequest {
        return request(onFailure = onFailure, type = type).apply {
            networkRetryPolicy = enabledPolicy
            networkRetryStartMillis = 1_000L
        }
    }

    private val onlineSends = mapOf<String, OnlineRequestProcessor.() -> Unit>(
        "POST" to { processPostRequest("api-key", "api/test", JSONObject(), null, null, null) },
        "GET with success/failure" to { processGetRequest("api-key", "api/test", JSONObject(), null, null, null) },
        "GET with callback" to { processGetRequest("api-key", "api/test", JSONObject(), null, null) }
    )

    private fun activePolicyFor(
        localPolicy: IterableNetworkRetryPolicy,
        autoRetry: Boolean,
        send: OnlineRequestProcessor.() -> Unit
    ): IterableNetworkRetryPolicy? {
        val remote = IterableRemoteRetryConfig().apply { isAutoRetryEnabled = autoRetry }
        OnlineRequestProcessor(requestDispatcher, { localPolicy }, remote).send()
        val captor = ArgumentCaptor.forClass(IterableApiRequest::class.java)
        verify(requestDispatcher, org.mockito.Mockito.atLeastOnce()).execute(captor.capture())
        return captor.value.networkRetryPolicy
    }

    private fun execute(baseUrl: String, type: String = IterableApiRequest.POST): IterableApiResponse {
        IterableRequestTask.overrideUrl = baseUrl
        return IterableRequestTask.executeApiRequest(request(type = type), requestDispatcher)
    }

    private fun jwtError(): JSONObject {
        return JSONObject().put("code", IterableNetworkRetryClassifier.ERROR_CODE_INVALID_JWT_PAYLOAD)
    }

    private fun failureOf(handler: IterableHelper.FailureHandler, description: String = ""): IterableResponseObject.Failure {
        val captor = ArgumentCaptor.forClass(IterableResponseObject.Failure::class.java)
        verify(handler, times(1).description(description)).onFailureResult(captor.capture())
        return captor.value
    }

    private fun verifyNoRetry() {
        verify(requestDispatcher, never()).retry(
            any(IterableApiRequest::class.java),
            anyInt(),
            anyLong()
        )
    }

    private fun captureDispatchedRequest(): IterableApiRequest {
        val requestCaptor = ArgumentCaptor.forClass(IterableApiRequest::class.java)
        verify(requestDispatcher).executeRetry(requestCaptor.capture(), eq(0))
        return requestCaptor.value
    }

    private fun request(
        onSuccess: IterableHelper.SuccessHandler? = null,
        onFailure: IterableHelper.FailureHandler? = null,
        type: String = IterableApiRequest.POST
    ): IterableApiRequest {
        return IterableApiRequest(
            "api-key",
            "api/test",
            JSONObject(),
            type,
            "expired-token",
            onSuccess,
            onFailure
        )
    }

    private fun serverError(code: Int = 500): IterableApiResponse {
        return IterableApiResponse.failure(
            code,
            """{"msg":"Server unavailable"}""",
            JSONObject(),
            "Server unavailable"
        )
    }
}
