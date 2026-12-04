package com.iterable.iterableapi

import org.junit.Assert.assertEquals
import org.junit.Test

class FailureHandlerReferenceTest {
    @Test
    fun `unbound Kotlin reference to onFailure resolves to the two-argument method`() {
        val calls = mutableListOf<String>()
        val handler = IterableHelper.FailureHandler { reason, _ -> calls += reason }
        val f = handler::onFailure

        f("reason", null)

        assertEquals(listOf("reason"), calls)
    }
}
