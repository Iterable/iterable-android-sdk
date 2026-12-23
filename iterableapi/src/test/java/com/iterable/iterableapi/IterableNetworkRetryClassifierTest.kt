package com.iterable.iterableapi

import com.iterable.iterableapi.IterableNetworkRetryClassifier.OfflineAction
import com.iterable.iterableapi.IterableNetworkRetryClassifier.Outcome
import com.iterable.iterableapi.IterableResponseObject.Category
import com.iterable.iterableapi.IterableResponseObject.RetriableFailure
import com.iterable.iterableapi.IterableResponseObject.TerminalFailure
import com.iterable.iterableapi.unit.TestRunner
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

@RunWith(TestRunner::class)
class IterableNetworkRetryClassifierTest {

    private val start = 1_000_000L

    private fun enabledPolicy(deadlineSeconds: Double = 60.0) = IterableNetworkRetryPolicy.Builder()
        .setRetryEnabled(true)
        .setTotalDeadline(deadlineSeconds)
        .build()

    private fun jwtError(code: String) = JSONObject().put("code", code)

    @Test
    fun statusCodesAreClassified() {
        // (codes, outcome for the code, outcome for a failed response with that code)
        val rows = listOf(
            Triple(listOf(200, 299), Outcome.SUCCESS, Outcome.TERMINAL),
            Triple(listOf(0), Outcome.RETRIABLE, Outcome.TERMINAL),
            Triple(listOf(500, 502, 503, 504, 599), Outcome.RETRIABLE, Outcome.RETRIABLE),
            Triple(listOf(-1, 199, 300, 399, 400, 403, 404, 409, 422, 429, 499, 600, 999), Outcome.TERMINAL, Outcome.TERMINAL)
        )
        for ((codes, forCode, forFailedResponse) in rows) {
            for (code in codes) {
                assertEquals("code $code", forCode, IterableNetworkRetryClassifier.classify(code, null))
                val response = IterableApiResponse.failure(code, null, null, "error $code")
                assertEquals("failed response $code", forFailedResponse, IterableNetworkRetryClassifier.classify(response))
            }
        }
    }

    @Test
    fun offlineResponsesAreClassified() {
        val rows = listOf(
            listOf(200, 204, 299, 400, 403, 404, 422, 499) to OfflineAction.DELETE,
            listOf(500, 503, 599) to OfflineAction.KEEP_BURST,
            listOf(-1, 0, 100, 199, 300, 302, 399, 429, 600, 999) to OfflineAction.KEEP_NO_BURST,
            listOf(401) to OfflineAction.PAUSE
        )
        for ((codes, action) in rows) {
            for (code in codes) {
                val response = IterableApiResponse.failure(code, null, null, "error $code")
                assertEquals("code $code", action, IterableNetworkRetryClassifier.classifyOffline(response))
            }
        }
        assertEquals(OfflineAction.KEEP_BURST,
            IterableNetworkRetryClassifier.classifyOffline(IterableApiResponse.networkFailure(null, "refused")))
        assertEquals(OfflineAction.PAUSE, IterableNetworkRetryClassifier.classifyOffline(
            IterableApiResponse.failure(401, null, jwtError(IterableNetworkRetryClassifier.ERROR_CODE_INVALID_JWT_PAYLOAD), "jwt")))
        assertEquals(OfflineAction.SUCCESS,
            IterableNetworkRetryClassifier.classifyOffline(IterableApiResponse.success(200, "{}", JSONObject())))
    }

    @Test
    fun jwtBodiesReachTheAuthPathOnlyOn401() {
        for (code in listOf(
            IterableNetworkRetryClassifier.ERROR_CODE_INVALID_JWT_PAYLOAD,
            IterableNetworkRetryClassifier.ERROR_CODE_MISSING_JWT_PAYLOAD,
            IterableNetworkRetryClassifier.ERROR_CODE_JWT_USER_IDENTIFIERS_MISMATCHED
        )) {
            assertEquals(code, Outcome.AUTH, IterableNetworkRetryClassifier.classify(401, jwtError(code)))
        }
        val jwtBody = jwtError(IterableNetworkRetryClassifier.ERROR_CODE_INVALID_JWT_PAYLOAD)
        for ((code, body) in listOf(403 to jwtBody, 400 to jwtBody, 401 to null, 401 to jwtError("BadApiKey"))) {
            assertEquals("$code $body", Outcome.TERMINAL, IterableNetworkRetryClassifier.classify(code, body))
        }
    }

    @Test
    fun timeoutsDnsFailuresAndDroppedConnectionsAreNetworkFailures() {
        val networkFailures = listOf(
            SocketTimeoutException("Read timed out"),
            UnknownHostException("api.iterable.com"),
            ConnectException("Connection refused"),
            SocketException("Connection reset"),
            EOFException(),
            IOException("unexpected end of stream on http://api.iterable.com/...", EOFException("\\n not found")),
            IOException("unexpected end of stream", SocketException("Connection reset")),
            IOException("outer", IOException("inner", EOFException())),
            IOException("wrapped", SocketTimeoutException("Read timed out")),
            IOException("wrapped", UnknownHostException("api.iterable.com")),
            SSLException("Read error", SocketException("Connection reset")),
            SSLHandshakeException("Remote host terminated the handshake").apply {
                initCause(EOFException("SSL peer shut down incorrectly"))
            }
        )
        for (e in networkFailures) {
            assertTrue(causeChain(e), IterableNetworkRetryClassifier.isNetworkFailure(e))
        }
    }

    @Test
    fun otherIoFailuresAreNotNetworkFailures() {
        val otherFailures = listOf(
            IOException("stream closed"),
            IOException("wrapped", IllegalStateException("not network")),
            SSLHandshakeException("handshake failed"),
            SSLException("Unrecognized SSL message, plaintext connection?"),
            MalformedURLException("no protocol"),
            SSLHandshakeException("handshake failed").apply {
                initCause(CertificateException("Could not parse certificate", EOFException()))
            },
            SSLHandshakeException("handshake failed").apply {
                initCause(CertPathValidatorException("path validation failed", EOFException()))
            }
        )
        for (e in otherFailures) {
            assertFalse(causeChain(e), IterableNetworkRetryClassifier.isNetworkFailure(e))
        }
    }

    private fun causeChain(e: Throwable) = generateSequence(e) { it.cause }.joinToString(" <- ")

    @Test
    fun defaultPolicyNeverRetries() {
        val classifier = IterableNetworkRetryClassifier(IterableNetworkRetryPolicy.DEFAULT)
        assertFalse(classifier.shouldRetry(Outcome.RETRIABLE, 1, start, start))
    }

    @Test
    fun onlyRetriableOutcomesAreRetried() {
        val classifier = IterableNetworkRetryClassifier(enabledPolicy())
        for (outcome in Outcome.values()) {
            assertEquals(outcome.name, outcome == Outcome.RETRIABLE, classifier.shouldRetry(outcome, 1, start, start))
        }
    }

    @Test
    fun retriesStopAfterMaxAttempts() {
        fun retries(maxAttempts: Int, failedAttempt: Int) = IterableNetworkRetryClassifier(
            IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).setMaxAttempts(maxAttempts).build()
        ).shouldRetry(Outcome.RETRIABLE, failedAttempt, start, start)

        for ((maxAttempts, attempt) in listOf(5 to 1, 5 to 2, 5 to 3, 5 to 4, 3 to 2)) {
            assertTrue("max $maxAttempts, attempt $attempt", retries(maxAttempts, attempt))
        }
        for ((maxAttempts, attempt) in listOf(5 to 5, 3 to 3, 1 to 1, 5 to 0, 5 to -1)) {
            assertFalse("max $maxAttempts, attempt $attempt", retries(maxAttempts, attempt))
        }
    }

    @Test
    fun retriesStopWhenTheNextDelayWouldPassTheDeadline() {
        fun classifierWith(intervalSeconds: Double, deadlineSeconds: Double) = IterableNetworkRetryClassifier(
            IterableNetworkRetryPolicy.Builder()
                .setRetryEnabled(true)
                .setBackoffPolicy(IterableNetworkRetryPolicy.BackoffPolicy.fixed(intervalSeconds))
                .setTotalDeadline(deadlineSeconds)
                .build()
        )

        val deadline = 10_000L
        for (delay in listOf(2_000L, 500L)) {
            val classifier = classifierWith(delay / 1000.0, deadline / 1000.0)
            // The documented 500 ms start margin, a literal so changing RETRY_START_TOLERANCE_MILLIS fails here.
            val lastRetry = deadline - delay - 500L
            assertEquals(delay, classifier.delayMillis())
            assertTrue("delay $delay, retried at the last approval", classifier.shouldRetry(Outcome.RETRIABLE, 1, start, start + lastRetry))
            assertFalse("delay $delay, not retried 1 ms after the last approval", classifier.shouldRetry(Outcome.RETRIABLE, 1, start, start + lastRetry + 1))
        }
        val delayLongerThanTheDeadline = classifierWith(Double.MAX_VALUE, 60.0)
        assertFalse("MAX delay at 0 ms", delayLongerThanTheDeadline.shouldRetry(Outcome.RETRIABLE, 1, start, start))
        assertFalse("MAX delay at 1 ms", delayLongerThanTheDeadline.shouldRetry(Outcome.RETRIABLE, 1, start, start + 1L))
    }

    @Test
    fun backwardsOrWrappedClockStopsRetrying() {
        val classifier = IterableNetworkRetryClassifier(enabledPolicy())
        // The last two rows wrap the subtraction, to 1 and to -1.
        for ((first, now) in listOf(start to start - 1L, Long.MAX_VALUE to Long.MIN_VALUE, Long.MIN_VALUE to Long.MAX_VALUE)) {
            assertFalse("$first to $now", classifier.shouldRetry(Outcome.RETRIABLE, 1, first, now))
        }
    }

    @Test
    fun zeroDeadlineIsUnbounded() {
        val classifier = IterableNetworkRetryClassifier(enabledPolicy(deadlineSeconds = 0.0))
        assertTrue("approved after an hour", classifier.shouldRetry(Outcome.RETRIABLE, 1, start, start + 3_600_000L))
        assertFalse("started after an hour", classifier.isPastDeadline(start, start + 3_600_000L))
    }

    @Test
    fun retryStartIsPastTheDeadlineOnlyAfterIt() {
        val classifier = IterableNetworkRetryClassifier(enabledPolicy(deadlineSeconds = 10.0))
        assertFalse(classifier.isPastDeadline(start, start + 10_000L))
        assertTrue(classifier.isPastDeadline(start, start + 10_001L))
    }

    private data class Expected(val retriable: Boolean, val category: Category, val status: Int?, val exhausted: Boolean = false)

    private fun assertFailure(label: String, response: IterableApiResponse, willRetry: Boolean, retriesExhausted: Boolean, expected: Expected) {
        val failure = IterableNetworkRetryClassifier.toFailure(response, willRetry, retriesExhausted)
        if (expected.retriable) {
            assertTrue("$label is retriable, was $failure", failure is RetriableFailure)
        } else {
            assertTrue("$label is terminal, was $failure", failure is TerminalFailure)
            assertEquals("$label retriesExhausted", expected.exhausted, (failure as TerminalFailure).isRetriesExhausted)
        }
        assertEquals("$label category", expected.category, failure.category)
        assertEquals("$label status", expected.status, failure.httpStatusCode)
        assertSame("$label reason", response.errorMessage, failure.reason)
        assertSame("$label json", response.responseJson, failure.responseJson)
    }

    @Test
    fun failedResponsesMapToFailureCategories() {
        val rows = listOf(
            IterableApiResponse.networkFailure(null, "timeout") to Expected(false, Category.NETWORK, null),
            IterableApiResponse.networkErrorAfterSend(null, "Read timed out") to Expected(false, Category.NETWORK, null),
            IterableApiResponse.failure(0, null, null, "rejected") to Expected(false, Category.SDK, null),
            IterableApiResponse.failure(-1, null, null, "no status") to Expected(false, Category.SDK, null),
            IterableApiResponse.failure(200, "", null, "No data received") to Expected(false, Category.SDK, 200),
            IterableApiResponse.failure(204, "", null, "No data received") to Expected(false, Category.SDK, 204),
            IterableApiResponse.failure(500, null, JSONObject(), "Internal Server Error") to Expected(false, Category.SERVER_ERROR, 500),
            IterableApiResponse.failure(503, null, null, "Internal Server Error") to Expected(false, Category.SERVER_ERROR, 503),
            IterableApiResponse.failure(599, null, null, "Internal Server Error") to Expected(false, Category.SERVER_ERROR, 599),
            IterableApiResponse.failure(302, null, null, "Received non-200 response: 302") to Expected(false, Category.SERVER_ERROR, 302),
            IterableApiResponse.failure(600, null, null, "Invalid Request") to Expected(false, Category.SERVER_ERROR, 600),
            IterableApiResponse.failure(429, null, JSONObject().put("msg", "slow down"), "slow down") to Expected(false, Category.RATE_LIMITED, 429),
            IterableApiResponse.failure(400, null, JSONObject().put("code", "BadParams"), "Invalid Request") to Expected(false, Category.CLIENT_ERROR, 400),
            IterableApiResponse.failure(404, null, null, "Invalid Request") to Expected(false, Category.CLIENT_ERROR, 404),
            IterableApiResponse.failure(401, null, JSONObject().put("code", "BadApiKey"), "Invalid API Key") to Expected(false, Category.CLIENT_ERROR, 401),
            IterableApiResponse.failure(401, null, null, "Invalid API Key") to Expected(false, Category.CLIENT_ERROR, 401)
        )
        for ((response, expected) in rows) {
            val label = "${response.responseCode} ${response.errorMessage}"
            assertFailure("$label terminal", response, false, false, expected)
            assertFailure("$label exhausted", response, false, true, expected.copy(exhausted = true))
            assertFailure("$label will retry", response, true, false, expected.copy(retriable = true))
            assertFailure("$label will retry ignores exhausted", response, true, true, expected.copy(retriable = true))
        }
    }

    @Test
    fun networkErrorAfterSendIsNetworkButNotRetriedByThePolicy() {
        val response = IterableApiResponse.networkErrorAfterSend(null, "Read timed out")
        assertTrue(response.networkError)
        assertFalse(response.networkFailure)
        assertEquals(Outcome.TERMINAL, IterableNetworkRetryClassifier.classify(response))
        assertTrue(IterableApiResponse.networkFailure(null, "timeout").networkError)
        assertFalse(IterableApiResponse.failure(0, null, null, "rejected").networkError)
    }

    @Test
    fun jwt401IsARetriableAuthFailureEvenWhenTheCallerDoesNotRetry() {
        for (code in listOf(
            IterableNetworkRetryClassifier.ERROR_CODE_INVALID_JWT_PAYLOAD,
            IterableNetworkRetryClassifier.ERROR_CODE_MISSING_JWT_PAYLOAD,
            IterableNetworkRetryClassifier.ERROR_CODE_JWT_USER_IDENTIFIERS_MISMATCHED
        )) {
            val response = IterableApiResponse.failure(401, null, jwtError(code), "JWT Authorization header error")
            for ((willRetry, exhausted) in listOf(false to false, false to true, true to false)) {
                assertFailure("$code $willRetry $exhausted", response, willRetry, exhausted, Expected(true, Category.AUTH, 401))
            }
            assertEquals(code, IterableNetworkRetryClassifier.toFailure(response, false, false).iterableCode)
        }
        val jwtCodeOn403 = IterableApiResponse.failure(403, null, jwtError(IterableNetworkRetryClassifier.ERROR_CODE_INVALID_JWT_PAYLOAD), "Invalid Request")
        assertFailure("JWT code on 403", jwtCodeOn403, false, false, Expected(false, Category.CLIENT_ERROR, 403))
    }

    @Test
    fun toStringNamesTheTypeCategoryStatusAndReason() {
        assertEquals(
            "TerminalFailure{category=SERVER_ERROR, httpStatusCode=503, reason=Internal Server Error}",
            IterableNetworkRetryClassifier.toFailure(IterableApiResponse.failure(503, null, null, "Internal Server Error"), false, true).toString()
        )
        assertEquals(
            "RetriableFailure{category=NETWORK, httpStatusCode=null, reason=null}",
            IterableNetworkRetryClassifier.toFailure(IterableApiResponse.networkFailure(null, null), true, false).toString()
        )
    }

    @Test
    fun iterableCodeIsTheBodyCodeStringOnly() {
        fun codeOf(json: JSONObject?) =
            IterableNetworkRetryClassifier.toFailure(IterableApiResponse.failure(400, null, json, "Invalid Request"), false, false).iterableCode
        assertEquals("BadParams", codeOf(JSONObject().put("code", "BadParams")))
        assertNull(codeOf(null))
        assertNull(codeOf(JSONObject().put("msg", "no code")))
        assertNull(codeOf(JSONObject().put("code", 42)))
        assertNull(codeOf(JSONObject().put("code", JSONObject.NULL)))
    }
}
