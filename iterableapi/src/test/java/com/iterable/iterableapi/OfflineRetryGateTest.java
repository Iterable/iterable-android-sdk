package com.iterable.iterableapi;

import android.util.Log;

import com.iterable.iterableapi.unit.TestRunner;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;

import static android.os.Looper.getMainLooper;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

@RunWith(TestRunner.class)
public class OfflineRetryGateTest extends BaseTest {
    private IterableTaskStorage storage;
    private IterableRemoteRetryConfig remoteRetryConfig;
    private IterableTaskRunner runner;
    private MockWebServer server;
    private IterableTask task;
    private final AtomicBoolean deleted = new AtomicBoolean();
    private final List<IterableApiResponse> responses = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        IterableApi.initialize(getContext(), IterableTestUtils.apiKey, new IterableConfig.Builder()
                .setAutoPushRegistration(false)
                .setLogLevel(Log.VERBOSE)
                .build());
        server = new MockWebServer();
        server.start();
        IterableApi.overrideURLEndpointPath(server.url("").toString());

        IterableApiRequest request = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_TRACK,
                new JSONObject(), IterableApiRequest.POST, null, null, null);
        task = new IterableTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, request.toJSONObject().toString());
        storage = mock(IterableTaskStorage.class);
        when(storage.markTaskProcessingIfAvailable(anyString())).thenReturn(true);
        when(storage.getNextScheduledTask()).thenAnswer(invocation -> deleted.get() ? null : task);
        doAnswer(invocation -> {
            deleted.set(true);
            return null;
        }).when(storage).deleteTask(task.id);

        IterableActivityMonitor activityMonitor = mock(IterableActivityMonitor.class);
        IterableNetworkConnectivityManager network = mock(IterableNetworkConnectivityManager.class);
        HealthMonitor healthMonitor = mock(HealthMonitor.class);
        when(activityMonitor.isInForeground()).thenReturn(true);
        when(network.isConnected()).thenReturn(true);
        when(healthMonitor.canProcess()).thenReturn(true);
        IterableRequestDispatcher dispatcher = new IterableRequestDispatcher(
                Runnable::run,
                Runnable::run,
                (runnable, delayMs) -> runnable.run()
        );
        remoteRetryConfig = new IterableRemoteRetryConfig();
        runner = new IterableTaskRunner(storage, activityMonitor, network, healthMonitor,
                new ApiEndpointClassification(), dispatcher, remoteRetryConfig);
        runner.addTaskCompletedListener((taskId, result, response) -> responses.add(response));
    }

    @After
    public void tearDown() throws Exception {
        runner.dispose();
        server.shutdown();
        IterableTestUtils.resetIterableApi();
    }

    @Test
    public void gateOff_429_isKeptOnThe60SecondCadence() throws Exception {
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(429), 429);
    }

    @Test
    public void gateOff_429WithAutoRetry_isKeptOnThe60SecondCadence() throws Exception {
        remoteRetryConfig.setAutoRetryEnabled(true);
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(429), 429);
    }

    @Test
    public void gateOff_preSendNetworkFailure_isKept() throws Exception {
        MockWebServer closed = new MockWebServer();
        closed.start();
        String closedUrl = closed.url("").toString();
        closed.shutdown();
        IterableApi.overrideURLEndpointPath(closedUrl);

        send();
        IterableApi.overrideURLEndpointPath(server.url("").toString());

        IterableApiResponse response = lastResponse();
        assertEquals(0, response.responseCode);
        assertTrue(response.networkFailure);
        assertKeptOn60SecondCadence();
    }

    @Test
    public void gateOff_postSendCode0_isKept() throws Exception {
        assertKeptOn60SecondCadence(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST), 0);
        assertFalse(responses.get(0).networkFailure);
    }

    @Test
    public void gateOff_minus1_isKept() throws Exception {
        assertKeptOn60SecondCadence(minus1Response(), -1);
    }

    @Test
    public void gateOff_5xx_isKept() throws Exception {
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(503), 503);
    }

    @Test
    public void gateOff_3xx_isKept() throws Exception {
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(302), 302);
    }

    @Test
    public void gateOff_600_isKept() throws Exception {
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(600), 600);
    }

    @Test
    public void gateOff_emptyAndUnparsable200And204_areKept() throws Exception {
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(200), 200);
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(200).setBody("not json"), 200);
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(204), 204);
    }

    @Test
    public void gateOff_400_isDeletedAndNotResent() throws Exception {
        assertDeleted(new MockResponse().setResponseCode(400), 400);
    }

    @Test
    public void gateOff_401WithoutAutoRetry_isDeleted() throws Exception {
        assertDeleted(new MockResponse().setResponseCode(401), 401);
    }

    @Test
    public void gateOff_401WithAutoRetry_pausesUntilAuthTokenReady() throws Exception {
        remoteRetryConfig.setAutoRetryEnabled(true);
        assertPausedAndResumed();
    }

    void assertPausedAndResumed() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(401));
        send();

        assertEquals(401, lastResponse().responseCode);
        verify(storage, never()).deleteTask(anyString());
        verify(storage).updateIsProcessing(task.id, false);
        assertTrue((Boolean) ReflectionHelpers.getField(runner, "isPausedForAuth"));
        looper().idleFor(Duration.ofMinutes(5));
        assertEquals(1, server.getRequestCount());

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        runner.onAuthTokenReady();
        idle();
        assertEquals(2, server.getRequestCount());
        verify(storage).deleteTask(task.id);
    }

    void assertKeptOn60SecondCadence(MockResponse failure, int expectedCode) throws Exception {
        server.enqueue(failure);
        send();
        assertEquals(expectedCode, lastResponse().responseCode);
        assertKeptOn60SecondCadence();
    }

    void assertKeptOn60SecondCadence() throws Exception {
        verify(storage, never()).deleteTask(anyString());
        int sent = server.getRequestCount();
        looper().idleFor(Duration.ofSeconds(59));
        assertEquals("no re-send before 60 s", sent, server.getRequestCount());
        server.enqueue(new MockResponse().setResponseCode(503));
        looper().idleFor(Duration.ofSeconds(1));
        idle();
        assertEquals("re-sent at 60 s", sent + 1, server.getRequestCount());
        verify(storage, never()).deleteTask(anyString());
    }

    void assertDeleted(MockResponse failure, int expectedCode) throws Exception {
        server.enqueue(failure);
        send();
        assertEquals(expectedCode, lastResponse().responseCode);
        verify(storage).deleteTask(task.id);
        looper().idleFor(Duration.ofMinutes(5));
        assertEquals(1, server.getRequestCount());
    }

    static MockResponse minus1Response() {
        return new MockResponse().setStatus("HTTP/1.1 abc Unknown");
    }

    void send() {
        runner.onTaskCreated(null);
        idle();
    }

    void idle() {
        looper().idle();
        shadowOf(getMainLooper()).idle();
    }

    IterableApiResponse lastResponse() {
        assertFalse("no response delivered", responses.isEmpty());
        return responses.get(responses.size() - 1);
    }

    ShadowLooper looper() {
        return shadowOf(runner.handler.getLooper());
    }
}
