package com.iterable.iterableapi;

import android.content.Context;
import android.os.Message;
import android.os.MessageQueue;
import android.util.Log;

import androidx.test.core.app.ApplicationProvider;

import com.iterable.iterableapi.unit.TestRunner;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.util.ReflectionHelpers;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static android.os.Looper.getMainLooper;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

@RunWith(TestRunner.class)
public class IterableTaskRunnerTest extends BaseTest {
    private IterableTaskRunner taskRunner;
    private IterableTaskStorage mockTaskStorage;
    private IterableActivityMonitor mockActivityMonitor;
    private HealthMonitor mockHealthMonitor;
    private IterableNetworkConnectivityManager mockNetworkConnectivityManager;
    private IterableRequestDispatcher requestDispatcher;
    private final IterableRemoteRetryConfig remoteRetryConfig = new IterableRemoteRetryConfig();
    private MockWebServer server;

    @Before
    public void setUp() throws Exception {
        mockTaskStorage = mock(IterableTaskStorage.class);
        mockActivityMonitor = mock(IterableActivityMonitor.class);
        mockNetworkConnectivityManager = mock(IterableNetworkConnectivityManager.class);
        mockHealthMonitor = mock(HealthMonitor.class);
        requestDispatcher = new IterableRequestDispatcher(
                Runnable::run,
                Runnable::run,
                (runnable, delayMs) -> runnable.run()
        );
        when(mockTaskStorage.markTaskProcessingIfAvailable(anyString())).thenReturn(true);
        when(mockTaskStorage.updateIsProcessing(anyString(), anyBoolean())).thenReturn(true);
        taskRunner = new IterableTaskRunner(
                mockTaskStorage,
                mockActivityMonitor,
                mockNetworkConnectivityManager,
                mockHealthMonitor,
                new ApiEndpointClassification(),
                requestDispatcher,
                remoteRetryConfig,
                () -> IterableNetworkRetryPolicy.DEFAULT
        );
        server = new MockWebServer();
        IterableApi.overrideURLEndpointPath(server.url("").toString());
    }

    @After
    public void tearDown() throws Exception {
        taskRunner.dispose();
        server.shutdown();
        IterableTestUtils.resetIterableApi();
    }

    @Test
    public void testRunOnTaskCreatedMakesApiRequest() throws Exception {
        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        when(mockHealthMonitor.canSchedule()).thenReturn(true);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);
        assertEquals("/api/test", recordedRequest.getPath());

        verify(mockTaskStorage).deleteTask(any(String.class));
    }

    @Test
    public void testStartProcessesTaskPersistedBeforeRunnerWasCreated() throws Exception {
        IterableApiRequest request = new IterableApiRequest(
                "apiKey",
                "api/test",
                new JSONObject(),
                "POST",
                null,
                null,
                null
        );
        IterableTask task = new IterableTask(
                "testTask",
                IterableTaskType.API,
                request.toJSONObject().toString()
        );
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        taskRunner.start();
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);
        assertEquals("/api/test", recordedRequest.getPath());
        verify(mockTaskStorage).deleteTask(task.id);
    }

    @Test
    public void testRunOnTaskCreatedCallsCompletionListener() throws Exception {
        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        when(mockHealthMonitor.canSchedule()).thenReturn(true);
        IterableTaskRunner.TaskCompletedListener taskCompletedListener = mock(IterableTaskRunner.TaskCompletedListener.class);
        taskRunner.addTaskCompletedListener(taskCompletedListener);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);

        shadowOf(getMainLooper()).idle();
        verify(taskCompletedListener).onTaskCompleted(any(String.class), eq(IterableTaskRunner.TaskResult.SUCCESS), any(IterableApiResponse.class));
    }

    @Test
    public void testNoRequestsWhenOffline() throws Exception {
        clearInvocations(mockTaskStorage);
        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(false);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        when(mockHealthMonitor.canSchedule()).thenReturn(true);
        IterableTaskRunner.TaskCompletedListener taskCompletedListener = mock(IterableTaskRunner.TaskCompletedListener.class);
        taskRunner.addTaskCompletedListener(taskCompletedListener);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        taskRunner.onTaskCreated(mock(IterableTask.class));
        runHandlerTasks(taskRunner);

        verify(mockNetworkConnectivityManager, times(1)).isConnected();
        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNull(recordedRequest);

        shadowOf(getMainLooper()).idle();
        verifyNoInteractions(taskCompletedListener);
        verifyNoInteractions(mockTaskStorage);
    }

    @Test
    public void testNoRequestsWhenInBackground() throws Exception {
        clearInvocations(mockTaskStorage);
        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(false);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        IterableTaskRunner.TaskCompletedListener taskCompletedListener = mock(IterableTaskRunner.TaskCompletedListener.class);
        taskRunner.addTaskCompletedListener(taskCompletedListener);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        verify(mockActivityMonitor, times(1)).isInForeground();
        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNull(recordedRequest);

        shadowOf(getMainLooper()).idle();
        verifyNoInteractions(taskCompletedListener);
        verifyNoInteractions(mockTaskStorage);
    }

    @Test
    public void testIfNetworkCheckedBeforeProcessingTask() throws Exception {
        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        when(mockHealthMonitor.canSchedule()).thenReturn(true);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        shadowOf(getMainLooper()).idle();
        verify(mockNetworkConnectivityManager, times(2)).isConnected();
    }

    @Test
    public void testDisposeUnregistersEventListeners() throws Exception {
        taskRunner.dispose();
        runHandlerTasks(taskRunner);

        verify(mockTaskStorage).removeTaskCreatedListener(taskRunner);
        verify(mockNetworkConnectivityManager).removeNetworkListener(taskRunner);
        verify(mockActivityMonitor).removeCallback(taskRunner);
    }

    // region Stored task identity

    // Unless stubbed, the mocked storage reports a task as created in an earlier process.
    private IterableTask storedTask(String path, String data) throws Exception {
        IterableApiRequest request = new IterableApiRequest("apiKey", path, new JSONObject(data), "POST", null, null, null);
        return new IterableTask(data, IterableTaskType.API, request.toJSONObject().toString());
    }

    private void runStoredTasks(String field, String value, IterableTask... tasks) throws Exception {
        org.robolectric.util.ReflectionHelpers.setField(IterableApi.getInstance(), field, value);
        IterableTask[] rest = java.util.Arrays.copyOfRange(tasks, 1, tasks.length + 1);
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(tasks[0], rest);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        for (int i = 0; i < tasks.length; i++) {
            server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        }
        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);
    }

    private void assertSent(IterableTask... tasks) throws Exception {
        for (IterableTask task : tasks) {
            JSONObject body = new JSONObject(server.takeRequest(1, TimeUnit.SECONDS).getBody().readUtf8());
            body.remove(IterableConstants.KEY_CREATED_AT);
            assertEquals(new JSONObject(task.name).toString(), body.toString());
            verify(mockTaskStorage).deleteTask(task.id);
        }
        assertEquals(tasks.length, server.getRequestCount());
    }

    @Test
    public void testJwtApp_TasksQueuedForAnotherUserAreDeletedUnsent() throws Exception {
        initApiWithAutoRetry(true);
        IterableApi.getInstance().setDebugMode(true);
        org.robolectric.shadows.ShadowLog.clear();
        IterableTask otherTrack = storedTask(IterableConstants.ENDPOINT_TRACK, "{\"email\":\"a@x.com\"}");
        IterableTask otherPurchase = storedTask(IterableConstants.ENDPOINT_TRACK_PURCHASE, "{\"user\":{\"email\":\"a@x.com\"}}");
        IterableTask current = storedTask(IterableConstants.ENDPOINT_TRACK, "{\"email\":\" B@x.com\"}");

        runStoredTasks("_email", "b@x.com", otherTrack, otherPurchase, current);

        verify(mockTaskStorage).deleteTask(otherTrack.id);
        verify(mockTaskStorage).deleteTask(otherPurchase.id);
        assertSent(current);
        long warnings = org.robolectric.shadows.ShadowLog.getLogsForTag("IterableTaskRunner").stream()
                .filter(log -> log.type == Log.WARN && log.msg.contains("different user")).count();
        assertEquals(2, warnings);
    }

    @Test
    public void testJwtApp_StoredTaskIsDroppedOnlyWhenFromAnEarlierProcessAndItsUserIsKnownToDiffer() throws Exception {
        // name, autoRetry, _email, _userId, _userIdUnknown, row data, dropped, created in this process
        Object[][] cases = {
                {"no current user, userId row", true, null, null, null, "{\"userId\":\"k\"}", false},
                {"no current user, email row", true, null, null, null, "{\"email\":\"a@x.com\"}", false},
                {"email user, userId row", true, "b@x.com", null, null, "{\"userId\":\"k\"}", false},
                {"current email with spaces", true, " b@x.com ", null, null, "{\"email\":\"b@x.com\"}", false},
                {"userId user, other userId row", true, null, "k", null, "{\"userId\":\"j\"}", true},
                {"userId user, own row", true, null, "k", null, "{\"userId\":\"k\"}", false},
                {"userId user, row userId differs by case", true, null, "K", null, "{\"userId\":\"k\"}", true},
                {"unknown id only, known user row", true, null, null, "u", "{\"userId\":\"k\"}", false},
                {"autoRetry off, other email row", false, "b@x.com", null, null, "{\"email\":\"a@x.com\"}", true},
                {"this process, other email row", true, "b@x.com", null, null, "{\"email\":\"a@x.com\"}", false, true},
                {"this process, other userId row", true, null, "k", null, "{\"userId\":\"j\"}", false, true},
        };
        for (Object[] c : cases) {
            String name = (String) c[0];
            initApiWithAutoRetry((Boolean) c[1]);
            org.robolectric.util.ReflectionHelpers.setField(IterableApi.getInstance(), "_email", c[2]);
            org.robolectric.util.ReflectionHelpers.setField(IterableApi.getInstance(), "_userId", c[3]);
            IterableTask task = storedTask(IterableConstants.ENDPOINT_TRACK, (String) c[5]);
            clearInvocations(mockTaskStorage);
            when(mockTaskStorage.isCreatedInThisProcess(task.id)).thenReturn(c.length > 7 && (Boolean) c[7]);
            int requestsBefore = server.getRequestCount();

            runStoredTasks("_userIdUnknown", (String) c[4], task);

            verify(mockTaskStorage).deleteTask(task.id);
            assertEquals(name, (Boolean) c[6] ? 0 : 1, server.getRequestCount() - requestsBefore);
        }
    }

    @Test
    public void testJwtApp_MalformedTaskTakesTheExistingPath() throws Exception {
        initApiWithAutoRetry(true);
        IterableTask malformed = new IterableTask("malformed", IterableTaskType.API, "{\"resourcePath\":\"track\"}");
        IterableTaskRunner.TaskCompletedListener listener = mock(IterableTaskRunner.TaskCompletedListener.class);
        taskRunner.addTaskCompletedListener(listener);

        runStoredTasks("_email", "b@x.com", malformed);
        shadowOf(getMainLooper()).idle();

        verify(listener).onTaskCompleted(malformed.id, IterableTaskRunner.TaskResult.FAILURE, null);
        verify(mockTaskStorage).deleteTask(malformed.id);
    }

    @Test
    public void testJwtApp_SendsTasksWithoutIdentityOrOfAnotherKindAndDropsAnotherUserId() throws Exception {
        initApiWithAutoRetry(true);
        org.robolectric.util.ReflectionHelpers.setField(IterableApi.getInstance(), "_userIdUnknown", "unknown-1");
        IterableTask otherUser = storedTask(IterableConstants.ENDPOINT_TRACK, "{\"userId\":\"user-2\"}");
        IterableTask noIdentity = storedTask(IterableConstants.ENDPOINT_TRACK, "{\"eventName\":\"e\"}");
        IterableTask unknownUser = storedTask(IterableConstants.ENDPOINT_TRACK, "{\"userId\":\"unknown-1\"}");
        IterableTask byEmail = storedTask(IterableConstants.ENDPOINT_UPDATE_CART, "{\"user\":{\"email\":\"a@x.com\"}}");
        IterableTask current = storedTask(IterableConstants.ENDPOINT_TRACK, "{\"userId\":\"user-1\"}");

        runStoredTasks("_userId", "user-1", otherUser, noIdentity, unknownUser, byEmail, current);

        verify(mockTaskStorage).deleteTask(otherUser.id);
        assertSent(noIdentity, unknownUser, byEmail, current);
    }

    @Test
    public void testNonJwtApp_TaskQueuedForAnotherUserIsSent() throws Exception {
        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests();
        IterableApi.initialize(ApplicationProvider.getApplicationContext(), IterableTestUtils.apiKey,
                new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableTask other = storedTask(IterableConstants.ENDPOINT_TRACK, "{\"email\":\"a@x.com\"}");

        runStoredTasks("_email", "b@x.com", other);

        assertSent(other);
    }

    // endregion

    // region Auto-Retry on JWT Failure Tests

    private String createJwt401ResponseBody() throws Exception {
        JSONObject body = new JSONObject();
        body.put("code", "InvalidJwtPayload");
        body.put("msg", "jwt token is expired");
        return body.toString();
    }

    private IterableAuthHandler initApiWithAutoRetry(boolean autoRetryEnabled) {
        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests();
        final IterableAuthHandler mockAuthHandler = mock(IterableAuthHandler.class);
        doReturn(null).when(mockAuthHandler).onAuthTokenRequested();

        Context context = ApplicationProvider.getApplicationContext();
        context.getSharedPreferences(IterableConstants.SHARED_PREFS_SAVED_CONFIGURATION, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(IterableConstants.SHARED_PREFS_AUTO_RETRY_KEY, autoRetryEnabled)
                .apply();

        // Initialize directly without calling setEmail to avoid triggering an async
        // auth flow. The null token from the mock handler would race with the test,
        // and the resulting syncInApp() call would send unexpected requests to the
        // mock server, breaking assertions that check for no requests.
        IterableConfig config = new IterableConfig.Builder()
                .setAutoPushRegistration(false)
                .setAuthHandler(mockAuthHandler)
                .build();
        IterableApi.initialize(context, IterableTestUtils.apiKey, config);
        remoteRetryConfig.setAutoRetryEnabled(autoRetryEnabled);
        return mockAuthHandler;
    }

    @Test
    public void testAutoRetryEnabled_JwtFailure_TaskRetainedInDBAndNotResentInline() throws Exception {
        initApiWithAutoRetry(true);
        ImmediateRefreshAuthManager authManager = new ImmediateRefreshAuthManager(IterableApi.getInstance());
        ReflectionHelpers.setField(IterableApi.getInstance(), "authManager", authManager);

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", "expired_token", null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setBody(createJwt401ResponseBody()));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableTaskRunner.TaskCompletedListener taskCompletedListener = mock(IterableTaskRunner.TaskCompletedListener.class);
        taskRunner.addTaskCompletedListener(taskCompletedListener);

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);

        verify(mockTaskStorage, never()).deleteTask(any(String.class));

        shadowOf(getMainLooper()).idle();
        verify(taskCompletedListener).onTaskCompleted(any(String.class), eq(IterableTaskRunner.TaskResult.RETRY), any(IterableApiResponse.class));

        assertEquals(IterableAuthManager.AuthState.INVALID, IterableApi.getInstance().getAuthManager().getAuthState());
        assertEquals("The kept task is replayed later, so an inline re-send would duplicate it", 1, server.getRequestCount());
        assertEquals(Collections.singletonList(IterableAuthRefreshReason.JWT_401), authManager.refreshReasons);
    }

    @Test
    public void testAutoRetryEnabled_JwtFailureOnWipedTask_ForgetsTheTask() throws Exception {
        initApiWithAutoRetry(true);
        ReflectionHelpers.setField(IterableApi.getInstance(), "authManager", new ImmediateRefreshAuthManager(IterableApi.getInstance()));

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", "expired_token", null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockTaskStorage.updateIsProcessing(task.id, false)).thenReturn(false);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        server.enqueue(new MockResponse().setResponseCode(401).setBody(createJwt401ResponseBody()));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);
        assertNotNull(server.takeRequest(1, TimeUnit.SECONDS));
        shadowOf(getMainLooper()).idle();

        verify(mockTaskStorage).deleteTask(task.id);
    }

    @Test
    public void testAutoRetryDisabled_JwtFailure_TaskDeletedFromDBAndResentInline() throws Exception {
        initApiWithAutoRetry(false);
        ReflectionHelpers.setField(IterableApi.getInstance(), "authManager",
                new ImmediateRefreshAuthManager(IterableApi.getInstance()));

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", "expired_token", null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setBody(createJwt401ResponseBody()));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);

        shadowOf(getMainLooper()).idle();
        verify(mockTaskStorage).deleteTask(any(String.class));
        RecordedRequest resend = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull("With autoRetry off a JWT 401 is re-sent inline, as on master", resend);
        assertEquals(IterableConstants.HEADER_SDK_AUTH_FORMAT + ImmediateRefreshAuthManager.FRESH_TOKEN,
                resend.getHeader(IterableConstants.HEADER_SDK_AUTHORIZATION));
    }

    @Test
    public void testAutoRetryEnabled_ProcessingPausesWhenAuthInvalid() throws Exception {
        initApiWithAutoRetry(true);

        IterableApi.getInstance().getAuthManager().setAuthTokenInvalid();

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNull(recordedRequest);

        verify(mockTaskStorage, never()).deleteTask(any(String.class));
    }

    @Test
    public void testAutoRetryEnabled_ProcessingResumesOnAuthTokenReady() throws Exception {
        initApiWithAutoRetry(true);

        IterableApi.getInstance().getAuthManager().setAuthTokenInvalid();

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNull(recordedRequest);

        IterableApi.getInstance().getAuthManager().addAuthTokenReadyListener(taskRunner);

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);

        IterableApi.getInstance().getAuthManager().setIsLastAuthTokenValid(true);
        runHandlerTasks(taskRunner);

        recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);
        assertEquals("/api/test", recordedRequest.getPath());

        verify(mockTaskStorage).deleteTask(any(String.class));
    }

    @Test
    public void testAutoRetryEnabled_SuccessfulRequest_TaskDeleted() throws Exception {
        initApiWithAutoRetry(true);

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableTaskRunner.TaskCompletedListener taskCompletedListener = mock(IterableTaskRunner.TaskCompletedListener.class);
        taskRunner.addTaskCompletedListener(taskCompletedListener);

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);

        verify(mockTaskStorage).deleteTask(any(String.class));

        shadowOf(getMainLooper()).idle();
        verify(taskCompletedListener).onTaskCompleted(any(String.class), eq(IterableTaskRunner.TaskResult.SUCCESS), any(IterableApiResponse.class));
    }

    @Test
    public void testAutoRetryEnabled_Any401_TaskRetainedInDB() throws Exception {
        initApiWithAutoRetry(true);

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        JSONObject body401 = new JSONObject();
        body401.put("code", "InvalidApiKey");
        body401.put("msg", "Invalid API key");
        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setBody(body401.toString()));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);

        shadowOf(getMainLooper()).idle();
        verify(mockTaskStorage, never()).deleteTask(any(String.class));
    }

    @Test
    public void testAutoRetryEnabled_Non401Error_TaskDeletedNormally() throws Exception {
        initApiWithAutoRetry(true);

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        JSONObject body400 = new JSONObject();
        body400.put("msg", "Bad request");
        server.enqueue(new MockResponse()
                .setResponseCode(400)
                .setBody(body400.toString()));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);

        shadowOf(getMainLooper()).idle();
        verify(mockTaskStorage).deleteTask(any(String.class));
    }

    @Test
    public void testAuthManagerListenerRegistration() {
        initApiWithAutoRetry(true);
        IterableAuthManager authManager = IterableApi.getInstance().getAuthManager();

        authManager.addAuthTokenReadyListener(taskRunner);

        assertTrue(authManager.isAuthTokenReady());

        authManager.setAuthTokenInvalid();
        assertFalse(authManager.isAuthTokenReady());
        assertEquals(IterableAuthManager.AuthState.INVALID, authManager.getAuthState());

        authManager.setIsLastAuthTokenValid(true);
        assertTrue(authManager.isAuthTokenReady());
        assertEquals(IterableAuthManager.AuthState.VALID, authManager.getAuthState());
    }

    @Test
    public void testAutoRetryEnabled_UsesCurrentLiveAuthToken() throws Exception {
        initApiWithAutoRetry(true);

        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", "stale_token_from_db", null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        JSONObject taskJson = request.toJSONObject();
        IterableApiRequest deserializedRequest = IterableApiRequest.fromJSON(taskJson, "fresh_live_token", null, null);
        assertEquals("fromJSON should use authTokenOverride instead of stored token",
                "fresh_live_token", deserializedRequest.authToken);

        IterableApiRequest deserializedWithoutOverride = IterableApiRequest.fromJSON(taskJson, null, null, null);
        assertEquals("fromJSON without override should use stored token",
                "stale_token_from_db", deserializedWithoutOverride.authToken);
    }

    @Test
    public void testAutoRetryEnabled_MultipleTasksInQueue_PausesAfterFirstJwtFailure() throws Exception {
        initApiWithAutoRetry(true);

        IterableApiRequest request1 = new IterableApiRequest("apiKey", "api/test1", new JSONObject(), "POST", null, null, null);
        IterableApiRequest request2 = new IterableApiRequest("apiKey", "api/test2", new JSONObject(), "POST", null, null, null);
        IterableApiRequest request3 = new IterableApiRequest("apiKey", "api/test3", new JSONObject(), "POST", null, null, null);

        IterableTask task1 = new IterableTask("task1", IterableTaskType.API, request1.toJSONObject().toString());
        IterableTask task2 = new IterableTask("task2", IterableTaskType.API, request2.toJSONObject().toString());
        IterableTask task3 = new IterableTask("task3", IterableTaskType.API, request3.toJSONObject().toString());

        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task1).thenReturn(task2).thenReturn(task3).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setBody(createJwt401ResponseBody()));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);

        RecordedRequest recordedRequest1 = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest1);
        assertEquals("/api/test1", recordedRequest1.getPath());

        RecordedRequest recordedRequest2 = server.takeRequest(1, TimeUnit.SECONDS);
        assertNull("Processing should pause after first JWT failure", recordedRequest2);

        verify(mockTaskStorage, never()).deleteTask(any(String.class));

        assertEquals(IterableAuthManager.AuthState.INVALID, IterableApi.getInstance().getAuthManager().getAuthState());
    }

    @Test
    public void testAuthTokenReadyListener_NotifiedOnStateTransitionFromInvalid() {
        initApiWithAutoRetry(true);
        IterableAuthManager authManager = IterableApi.getInstance().getAuthManager();

        IterableAuthManager.AuthTokenReadyListener mockListener = mock(IterableAuthManager.AuthTokenReadyListener.class);
        authManager.addAuthTokenReadyListener(mockListener);

        authManager.setAuthTokenInvalid();
        verify(mockListener, never()).onAuthTokenReady();

        authManager.setIsLastAuthTokenValid(true);
        verify(mockListener, times(1)).onAuthTokenReady();

        authManager.setAuthTokenInvalid();
        verify(mockListener, times(1)).onAuthTokenReady();

        authManager.setAuthTokenInvalid();
        verify(mockListener, times(1)).onAuthTokenReady();

        authManager.setIsLastAuthTokenValid(true);
        verify(mockListener, times(2)).onAuthTokenReady();

        authManager.removeAuthTokenReadyListener(mockListener);
    }

    // endregion

    // region Unauthenticated API Bypass Tests

    @Test
    public void testUnauthenticatedTaskExecutesDuringAuthPause() throws Exception {
        ApiEndpointClassification classification = new ApiEndpointClassification();
        IterableTaskRunner runner = new IterableTaskRunner(
                mockTaskStorage,
                mockActivityMonitor,
                mockNetworkConnectivityManager,
                mockHealthMonitor,
                classification,
                requestDispatcher,
                remoteRetryConfig,
                () -> IterableNetworkRetryPolicy.DEFAULT
        );

        IterableApiRequest request = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_DISABLE_DEVICE, new JSONObject(), "POST", null, null, null);
        IterableTask unauthTask = new IterableTask(IterableConstants.ENDPOINT_DISABLE_DEVICE, IterableTaskType.API, request.toJSONObject().toString());

        when(mockTaskStorage.getNextScheduledTaskNotRequiringJwt(classification)).thenReturn(unauthTask).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        runner.setIsPausedForAuth(true);
        runner.onTaskCreated(null);
        runHandlerTasks(runner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_DISABLE_DEVICE, recordedRequest.getPath());
        verify(mockTaskStorage).deleteTask(unauthTask.id);
    }

    @Test
    public void testAuthRequiredTaskStaysBlockedDuringAuthPause() throws Exception {
        ApiEndpointClassification classification = new ApiEndpointClassification();
        IterableTaskRunner runner = new IterableTaskRunner(
                mockTaskStorage,
                mockActivityMonitor,
                mockNetworkConnectivityManager,
                mockHealthMonitor,
                classification,
                requestDispatcher,
                remoteRetryConfig,
                () -> IterableNetworkRetryPolicy.DEFAULT
        );

        when(mockTaskStorage.getNextScheduledTaskNotRequiringJwt(classification)).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        runner.setIsPausedForAuth(true);
        runner.onTaskCreated(null);
        runHandlerTasks(runner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNull(recordedRequest);
        verify(mockTaskStorage, never()).deleteTask(any(String.class));
    }

    @Test
    public void testQueueIntegrityAfterAuthPausedProcessing() throws Exception {
        ApiEndpointClassification classification = new ApiEndpointClassification();
        IterableTaskRunner runner = new IterableTaskRunner(
                mockTaskStorage,
                mockActivityMonitor,
                mockNetworkConnectivityManager,
                mockHealthMonitor,
                classification,
                requestDispatcher,
                remoteRetryConfig,
                () -> IterableNetworkRetryPolicy.DEFAULT
        );

        IterableApiRequest trackRequestA = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_TRACK, new JSONObject("{\"eventName\":\"A\"}"), "POST", null, null, null);
        IterableTask trackTaskA = new IterableTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, trackRequestA.toJSONObject().toString());

        IterableApiRequest disableRequest = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_DISABLE_DEVICE, new JSONObject(), "POST", null, null, null);
        IterableTask disableTask = new IterableTask(IterableConstants.ENDPOINT_DISABLE_DEVICE, IterableTaskType.API, disableRequest.toJSONObject().toString());

        IterableApiRequest trackRequestB = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_TRACK, new JSONObject("{\"eventName\":\"B\"}"), "POST", null, null, null);
        IterableTask trackTaskB = new IterableTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, trackRequestB.toJSONObject().toString());

        IterableApiRequest trackRequestC = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_TRACK, new JSONObject("{\"eventName\":\"C\"}"), "POST", null, null, null);
        IterableTask trackTaskC = new IterableTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, trackRequestC.toJSONObject().toString());

        when(mockTaskStorage.getNextScheduledTaskNotRequiringJwt(classification)).thenReturn(disableTask).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        runner.setIsPausedForAuth(true);
        runner.onTaskCreated(null);
        runHandlerTasks(runner);

        verify(mockTaskStorage).deleteTask(disableTask.id);
        verify(mockTaskStorage, never()).deleteTask(trackTaskA.id);
        verify(mockTaskStorage, never()).deleteTask(trackTaskB.id);
        verify(mockTaskStorage, never()).deleteTask(trackTaskC.id);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_DISABLE_DEVICE, recordedRequest.getPath());

        RecordedRequest secondRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNull(secondRequest);
    }

    @Test
    public void testAuthRequiredTasksResumeAfterAuthReady() throws Exception {
        ApiEndpointClassification classification = new ApiEndpointClassification();
        IterableTaskRunner runner = new IterableTaskRunner(
                mockTaskStorage,
                mockActivityMonitor,
                mockNetworkConnectivityManager,
                mockHealthMonitor,
                classification,
                requestDispatcher,
                remoteRetryConfig,
                () -> IterableNetworkRetryPolicy.DEFAULT
        );

        IterableApiRequest trackRequest = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_TRACK, new JSONObject(), "POST", null, null, null);
        IterableTask trackTask = new IterableTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, trackRequest.toJSONObject().toString());

        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);

        // Phase 1: Auth paused, no unauthenticated tasks available
        when(mockTaskStorage.getNextScheduledTaskNotRequiringJwt(classification)).thenReturn(null);
        runner.setIsPausedForAuth(true);
        runner.onTaskCreated(null);
        runHandlerTasks(runner);

        verify(mockTaskStorage, never()).deleteTask(any(String.class));

        // Phase 2: Auth ready, track task should now process
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(trackTask).thenReturn(null);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        runner.setIsPausedForAuth(false);
        runner.onTaskCreated(null);
        runHandlerTasks(runner);

        RecordedRequest recordedRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(recordedRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK, recordedRequest.getPath());
        verify(mockTaskStorage).deleteTask(trackTask.id);
    }

    // endregion

    @Test
    public void testSchedulingRetryReplacesPendingRetry() throws Exception {
        IterableApiRequest request = new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST", null, null, null);
        IterableTask task = new IterableTask("testTask", IterableTaskType.API, request.toJSONObject().toString());
        when(mockTaskStorage.getNextScheduledTask()).thenReturn(task).thenReturn(null);
        when(mockActivityMonitor.isInForeground()).thenReturn(true);
        when(mockNetworkConnectivityManager.isConnected()).thenReturn(true);
        when(mockHealthMonitor.canProcess()).thenReturn(true);
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{}"));

        taskRunner.onTaskCreated(null);
        runHandlerTasks(taskRunner);
        assertNotNull(server.takeRequest(1, TimeUnit.SECONDS));
        verify(mockTaskStorage).updateIsProcessing(task.id, false);
        assertEquals(1, countPendingProcessMessages(taskRunner));

        ReflectionHelpers.callInstanceMethod(taskRunner, "scheduleRetry", ReflectionHelpers.ClassParameter.from(long.class, 2_000L));
        ReflectionHelpers.callInstanceMethod(taskRunner, "scheduleRetry", ReflectionHelpers.ClassParameter.from(long.class, 60_000L));

        assertEquals(1, countPendingProcessMessages(taskRunner));
    }

    private int countPendingProcessMessages(IterableTaskRunner taskRunner) {
        int what = ReflectionHelpers.getStaticField(IterableTaskRunner.class, "OPERATION_PROCESS_TASKS");
        MessageQueue queue = taskRunner.handler.getLooper().getQueue();
        int count = 0;
        Message message = ReflectionHelpers.getField(queue, "mMessages");
        while (message != null) {
            if (message.getTarget() == taskRunner.handler && message.what == what) {
                count++;
            }
            message = ReflectionHelpers.getField(message, "next");
        }
        return count;
    }

    private void runHandlerTasks(IterableTaskRunner taskRunner) throws InterruptedException {
        shadowOf(taskRunner.handler.getLooper()).idle();
    }

}
