package com.iterable.iterableapi

import com.iterable.iterableapi.unit.TestRunner
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(TestRunner::class)
class FailureHandlerReferenceTest {
    private val seen = mutableListOf<Any>()

    private fun legacy(reason: String, @Suppress("UNUSED_PARAMETER") data: JSONObject?) {
        seen += reason
    }

    private fun typed(failure: IterableResponseObject.Failure) {
        seen += failure
    }

    private fun deliver(handler: IterableHelper.FailureHandler) {
        IterableFailureDelivery.deliver(handler, IterableNetworkRetryClassifier.toFailure(
            IterableApiResponse.failure(400, null, JSONObject(), "Bad params"), false, false))
    }

    @Test
    fun `unbound Kotlin reference to onFailure resolves to the two-argument method`() {
        val calls = mutableListOf<String>()
        val handler = IterableHelper.FailureHandler { reason, _ -> calls += reason }
        val f = handler::onFailure

        f("reason", null)

        assertEquals(listOf("reason"), calls)
    }

    @Test
    fun `Kotlin lambdas and method references reach exactly one callback`() {
        deliver { reason, _ -> seen += reason }
        deliver(IterableHelper.FailureResultHandler { f -> seen += f })
        deliver(object : IterableHelper.FailureHandler {
            override fun onFailure(reason: String, data: JSONObject?) {
                seen += reason
            }
        })
        deliver(object : IterableHelper.FailureResultHandler {
            override fun onFailureResult(failure: IterableResponseObject.Failure) {
                seen += failure
            }
        })
        deliver(this::legacy)
        deliver(IterableHelper.FailureResultHandler(this::typed))
        deliver(IterableHelper.FailureResultHandler(::typed))
        val typedHandler = IterableHelper.FailureResultHandler(::typed)
        deliver(typedHandler::onFailure)

        val terminal = IterableResponseObject.TerminalFailure::class
        assertEquals(
            listOf(String::class, terminal, String::class, terminal, String::class, terminal, terminal, terminal),
            seen.map { it::class }
        )
    }
}
