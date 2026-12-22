package com.iterable.iterableapi

import com.iterable.iterableapi.unit.TestRunner
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`

@RunWith(TestRunner::class)
class TaskSchedulerTest {
    private lateinit var taskStorage: IterableTaskStorage
    private lateinit var taskRunner: IterableTaskRunner
    private lateinit var requestDispatcher: IterableRequestDispatcher
    private lateinit var taskScheduler: TaskScheduler

    @Before
    fun setUp() {
        TaskScheduler.successCallbackMap.clear()
        TaskScheduler.failureCallbackMap.clear()
        taskStorage = mock(IterableTaskStorage::class.java)
        taskRunner = mock(IterableTaskRunner::class.java)
        requestDispatcher = mock(IterableRequestDispatcher::class.java)
        taskScheduler = TaskScheduler(
            taskStorage,
            taskRunner,
            requestDispatcher
        )
    }

    @Test
    fun `scheduling a request stores its serialized data`() {
        val request = request()

        taskScheduler.scheduleTask(request, null, null)

        verify(taskStorage).createTask(
            "api/test",
            IterableTaskType.API,
            request.toJSONObject().toString()
        )
    }

    @Test
    fun `storage failure dispatches the original request immediately`() {
        val success = mock(IterableHelper.SuccessHandler::class.java)
        val failure = mock(IterableHelper.FailureHandler::class.java)
        val request = request(success, failure)
        `when`(
            taskStorage.createTask(
                any(String::class.java),
                any(IterableTaskType::class.java),
                any(String::class.java)
            )
        ).thenReturn(null)

        taskScheduler.scheduleTask(request, success, failure)

        verify(requestDispatcher).execute(request)
    }

    @Test
    fun `successful stored request calls its client success callback`() {
        val success = mock(IterableHelper.SuccessHandler::class.java)
        val request = request(success, null)
        `when`(
            taskStorage.createTask(
                any(String::class.java),
                any(IterableTaskType::class.java),
                any(String::class.java)
            )
        ).thenReturn("task-id")
        taskScheduler.scheduleTask(request, success, null)

        val responseData = JSONObject()
        taskScheduler.onTaskCompleted(
            "task-id",
            IterableTaskRunner.TaskResult.SUCCESS,
            IterableApiResponse.success(200, "{}", responseData)
        )

        verify(success).onSuccess(responseData)
    }

    @Test
    fun `failed stored request calls its client failure callback`() {
        val failure = mock(IterableHelper.FailureHandler::class.java)
        val request = request(null, failure)
        `when`(
            taskStorage.createTask(
                any(String::class.java),
                any(IterableTaskType::class.java),
                any(String::class.java)
            )
        ).thenReturn("task-id")
        taskScheduler.scheduleTask(request, null, failure)

        val responseData = JSONObject()
        taskScheduler.onTaskCompleted(
            "task-id",
            IterableTaskRunner.TaskResult.FAILURE,
            IterableApiResponse.failure(
                400,
                """{"msg":"Bad request"}""",
                responseData,
                "Bad request"
            )
        )

        verify(failure).onFailure(eq("Bad request"), eq(responseData))
        verifyNoMoreInteractions(failure)
    }

    @Test
    fun `failed stored request gives a FailureResultHandler one typed failure`() {
        val failure = mock(IterableHelper.FailureResultHandler::class.java)
        TaskScheduler.failureCallbackMap["task-id"] = failure

        val responseData = JSONObject()
        taskScheduler.onTaskCompleted(
            "task-id",
            IterableTaskRunner.TaskResult.FAILURE,
            IterableApiResponse.failure(400, """{"msg":"Bad request"}""", responseData, "Bad request")
        )

        val captor = ArgumentCaptor.forClass(IterableResponseObject.Failure::class.java)
        verify(failure).onFailureResult(captor.capture())
        verify(failure, never()).onFailure(any(), any())
        assertTrue(captor.value is IterableResponseObject.TerminalFailure)
        assertEquals(IterableResponseObject.Category.CLIENT_ERROR, captor.value.category)
        assertEquals(400, captor.value.httpStatusCode)
        assertEquals("Bad request", captor.value.reason)
        assertSame(responseData, captor.value.responseJson)
    }

    @Test
    fun `a stored request that could not be processed gets the same legacy reason and no JSON`() {
        val calls = mutableListOf<Pair<String, JSONObject?>>()
        TaskScheduler.failureCallbackMap["task-id"] =
            IterableHelper.FailureHandler { reason, data -> calls.add(reason to data) }

        taskScheduler.onTaskCompleted("task-id", IterableTaskRunner.TaskResult.FAILURE, null)
        taskScheduler.onTaskCompleted("task-id", IterableTaskRunner.TaskResult.FAILURE, null)

        assertEquals(listOf<Pair<String, JSONObject?>>("Offline task could not be processed" to null), calls)
    }

    @Test
    fun `a stored request that could not be processed gives a FailureResultHandler one SDK failure`() {
        val failures = mutableListOf<IterableResponseObject.Failure>()
        TaskScheduler.failureCallbackMap["task-id"] = object : IterableHelper.FailureResultHandler {
            override fun onFailureResult(failure: IterableResponseObject.Failure) {
                failures.add(failure)
            }

            override fun onFailure(reason: String, data: JSONObject?) {
                throw AssertionError("onFailure called")
            }
        }

        taskScheduler.onTaskCompleted("task-id", IterableTaskRunner.TaskResult.FAILURE, null)
        taskScheduler.onTaskCompleted("task-id", IterableTaskRunner.TaskResult.FAILURE, null)

        assertEquals(1, failures.size)
        val failure = failures[0] as IterableResponseObject.TerminalFailure
        assertEquals(IterableResponseObject.Category.SDK, failure.category)
        assertEquals("Offline task could not be processed", failure.reason)
        assertNull(failure.httpStatusCode)
        assertNull(failure.responseJson)
        assertFalse(failure.isRetriesExhausted)
    }

    private fun request(
        success: IterableHelper.SuccessHandler? = null,
        failure: IterableHelper.FailureHandler? = null
    ): IterableApiRequest {
        return IterableApiRequest(
            "api-key",
            "api/test",
            JSONObject(),
            IterableApiRequest.POST,
            null,
            success,
            failure
        )
    }
}
