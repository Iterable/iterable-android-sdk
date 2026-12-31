package com.iterable.iterableapi;

import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.iterable.iterableapi.unit.TestRunner;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static android.os.Looper.getMainLooper;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

@RunWith(TestRunner.class)
public class OfflineRetryGateTest extends BaseTest {
    private static final String PROTOCOL_HANDLERS = "java.protocol.handler.pkgs";
    private IterableTaskStorage storage;
    private IterableRemoteRetryConfig remoteRetryConfig;
    private IterableTaskRunner runner;
    private MockWebServer server;
    private IterableTask task;
    private IterableNetworkRetryPolicy localPolicy = IterableNetworkRetryPolicy.DEFAULT;
    private final AtomicBoolean deleted = new AtomicBoolean();
    private Runnable beforeSend = () -> { };
    private long clockSkewMillis;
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

        task = newTask();
        storage = mock(IterableTaskStorage.class);
        when(storage.markTaskProcessingIfAvailable(anyString())).thenReturn(true);
        when(storage.updateIsProcessing(anyString(), anyBoolean())).thenReturn(true);
        when(storage.getNextScheduledTask()).thenAnswer(invocation -> deleted.get() ? null : task);
        doAnswer(invocation -> {
            deleted.set(true);
            return null;
        }).when(storage).deleteTask(anyString());
        remoteRetryConfig = new IterableRemoteRetryConfig();
        TaskScheduler.successCallbackMap.clear();
        TaskScheduler.failureCallbackMap.clear();
        runner = newRunner();
        new TaskScheduler(storage, runner, mock(IterableRequestDispatcher.class));
    }

    IterableTaskRunner newRunner() {
        IterableActivityMonitor activityMonitor = mock(IterableActivityMonitor.class);
        IterableNetworkConnectivityManager network = mock(IterableNetworkConnectivityManager.class);
        HealthMonitor healthMonitor = mock(HealthMonitor.class);
        when(activityMonitor.isInForeground()).thenReturn(true);
        when(network.isConnected()).thenReturn(true);
        when(healthMonitor.canProcess()).thenReturn(true);
        IterableRequestDispatcher dispatcher = new IterableRequestDispatcher(
                runnable -> {
                    beforeSend.run();
                    runnable.run();
                },
                Runnable::run,
                Runnable::run,
                (runnable, delayMs) -> runnable.run(),
                () -> SystemClock.elapsedRealtime() + clockSkewMillis
        );
        IterableTaskRunner newRunner = new IterableTaskRunner(storage, activityMonitor, network, healthMonitor,
                new ApiEndpointClassification(), dispatcher, remoteRetryConfig, () -> localPolicy);
        newRunner.addTaskCompletedListener((taskId, result, response) -> responses.add(response));
        return newRunner;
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
        assertPreSendFailureKept();
    }

    void assertPreSendFailureKept() throws Exception {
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
        assertPostSendDropKept();
        assertFalse(responses.get(0).networkFailure);
    }

    // A MockWebServer disconnect costs about 6 s of real read timeouts, so the drop comes from the failing:// handler.
    void assertPostSendDropKept() throws Exception {
        String previous = System.getProperty(PROTOCOL_HANDLERS);
        System.setProperty(PROTOCOL_HANDLERS, com.iterable.iterableapi.testprotocol.failing.Handler.PACKAGES);
        try {
            IterableApi.overrideURLEndpointPath("failing://dropped/");
            send();
        } finally {
            if (previous == null) {
                System.clearProperty(PROTOCOL_HANDLERS);
            } else {
                System.setProperty(PROTOCOL_HANDLERS, previous);
            }
            IterableApi.overrideURLEndpointPath(server.url("").toString());
        }

        assertEquals(0, lastResponse().responseCode);
        assertTrue("drop not reported as after the send", lastResponse().networkError);
        assertKeptOn60SecondCadence();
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

    @Test
    public void gateOnlyLocal_failed2xx_isKept() throws Exception {
        localPolicy = enabledPolicy();
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(200), 200);
    }

    @Test
    public void gateOnlyRemote_failed2xx_isKept() throws Exception {
        remoteRetryConfig.setAutoRetryEnabled(true);
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(200), 200);
    }

    @Test
    public void gateOff_noBurstKeep_logsNoWarning() throws Exception {
        assertKeptOn60SecondCadence(minus1Response(), -1);
        assertEquals(0, warnings().size());
    }

    @Test
    public void gateOn_emptyAndUnparsable200And204_areDeletedAndNotResent() throws Exception {
        enableGate();
        assertDeleted(new MockResponse().setResponseCode(200), 200);
        deleted.set(false);
        assertDeleted(new MockResponse().setResponseCode(200).setBody("not json"), 200);
        deleted.set(false);
        assertDeleted(new MockResponse().setResponseCode(204), 204);
    }

    @Test
    public void gateOn_other4xx_areDeleted() throws Exception {
        enableGate();
        for (int code : new int[] {400, 403, 404, 422, 499}) {
            deleted.set(false);
            server.enqueue(new MockResponse().setResponseCode(code));
            send();
            assertEquals(code, lastResponse().responseCode);
            assertTrue("deleted " + code, deleted.get());
        }
        assertEquals(5, server.getRequestCount());
    }

    @Test
    public void gateOn_401_pausesUntilAuthTokenReady() throws Exception {
        enableGate();
        assertPausedAndResumed();
    }

    @Test
    public void gateOn_429_isKeptWithoutWarning() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(429));
        send();
        assertEquals(429, lastResponse().responseCode);
        assertEquals(0, warnings().size());
        assertKeptOn60SecondCadence();
    }

    @Test
    public void gateOn_noBurstKeeps_areKeptAndWarnOncePerTask() throws Exception {
        enableGate();
        assertKeptOn60SecondCadence(minus1Response(), -1);
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(302), 302);
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(600), 600);
        assertPostSendDropKept();

        List<ShadowLog.LogItem> warnings = warnings();
        assertEquals(1, warnings.size());
        String message = warnings.get(0).msg;
        assertTrue(message, message.contains(task.id));
        assertTrue(message, message.contains(IterableConstants.ENDPOINT_TRACK));
        assertTrue(message, message.endsWith("response code -1"));
    }

    @Test
    public void gateOn_warningIsPerTaskAndRearmedAfterDelete() throws Exception {
        enableGate();
        IterableTask first = task;
        IterableTask second = newTask();
        sendTo(first, new MockResponse().setResponseCode(302));
        sendTo(second, new MockResponse().setResponseCode(302));
        sendTo(first, new MockResponse().setResponseCode(302));
        sendTo(first, new MockResponse().setResponseCode(400));
        assertTrue(deleted.get());
        sendTo(first, new MockResponse().setResponseCode(302));

        List<ShadowLog.LogItem> warnings = warnings();
        assertEquals(3, warnings.size());
        assertTrue(warnings.get(0).msg.contains(first.id));
        assertTrue(warnings.get(1).msg.contains(second.id));
        assertTrue(warnings.get(2).msg.contains(first.id));
    }

    @Test
    public void gateIsReadOncePerPass() throws Exception {
        remoteRetryConfig.setAutoRetryEnabled(true);
        beforeSend = () -> localPolicy = enabledPolicy();
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(200), 200);
    }

    @Test
    public void gateOn_noBurstKeep_warningLeavesOutBodyAndToken() throws Exception {
        enableGate();
        task = newTask(new JSONObject().put("field", "secret-request-data"));
        ReflectionHelpers.setField(IterableApi.getInstance(), "_authToken", "secret-auth-token");
        assertKeptOn60SecondCadence(new MockResponse().setResponseCode(302).setBody("secret-body"), 302);

        RecordedRequest sent = server.takeRequest();
        assertTrue("request sent without the token", sent.getHeader(IterableConstants.HEADER_SDK_AUTHORIZATION).contains("secret-auth-token"));
        assertTrue("request sent without the data", sent.getBody().readUtf8().contains("secret-request-data"));
        List<ShadowLog.LogItem> warnings = warnings();
        assertEquals(1, warnings.size());
        String message = warnings.get(0).msg;
        assertFalse("warning has the request data: " + message, message.contains("secret-request-data"));
        assertFalse("warning has the auth token: " + message, message.contains("secret-auth-token"));
        assertFalse("warning has the response body: " + message, message.contains("secret-body"));
        assertFalse("warning has the response message: " + message, message.contains("Received non-200"));
    }

    @Test
    public void gateOn_5xx_burstsUpToMaxAttemptsThenWarnsOnceAndStaysOnThe60SecondCadence() throws Exception {
        enableGate();
        enqueue(503, 8);
        send();
        assertBurstSends(4);
        assertNextSendAfter(60_000);
        assertNextSendAfter(60_000);
        verify(storage, never()).deleteTask(anyString());
        List<ShadowLog.LogItem> warnings = warnings();
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).msg, warnings.get(0).msg.contains(task.id));
        assertTrue(warnings.get(0).msg, warnings.get(0).msg.endsWith("response code 503"));
    }

    @Test
    public void gateOn_preSendNetworkFailure_bursts() throws Exception {
        enableGate();
        MockWebServer closed = new MockWebServer();
        closed.start();
        IterableApi.overrideURLEndpointPath(closed.url("").toString());
        closed.shutdown();
        send();
        assertTrue(lastResponse().networkFailure);
        assertBurstSends(4);
        assertNextSendAfter(60_000);
        assertEquals(1, warnings().size());
    }

    @Test
    public void gateOn_burstStopsWhenTheNextStartWouldMissTheDeadlineMargin() throws Exception {
        enableGate();
        assertSecondSendAtElapsedMillisBurstsAgain(57_500, true);
        task = newTask();
        assertSecondSendAtElapsedMillisBurstsAgain(57_501, false);
    }

    void assertSecondSendAtElapsedMillisBurstsAgain(long elapsedMillis, boolean burstsAgain) throws Exception {
        AtomicInteger sendCount = new AtomicInteger();
        beforeSend = () -> {
            if (sendCount.incrementAndGet() == 2) {
                clockSkewMillis += elapsedMillis - 2_000;
            }
        };
        enqueue(503, 3);
        send();
        assertNextSendAfter(2_000);
        if (burstsAgain) {
            assertNextSendAfter(2_000);
        } else {
            assertNextSendAfter(60_000);
        }
    }

    @Test
    public void gateOn_burstRetryFiringPastTheDeadlineIsSentOnceThenMovesToThe60SecondCadence() throws Exception {
        enableGate();
        assertBurstRetryFiringAtElapsedMillis(60_000, true);
        task = newTask();
        assertBurstRetryFiringAtElapsedMillis(60_001, false);
        verify(storage, never()).deleteTask(anyString());
    }

    // The handler delay runs on uptime, which stops in deep sleep, so the burst clock jumps ahead before it fires.
    void assertBurstRetryFiringAtElapsedMillis(long elapsedMillis, boolean withinDeadline) throws Exception {
        enqueue(503, 4);
        send();
        int sentBefore = server.getRequestCount();
        clockSkewMillis += elapsedMillis - 2_000;
        advance(2_000);
        assertEquals("sent when the retry fires", sentBefore + 1, server.getRequestCount());
        if (withinDeadline) {
            return;
        }
        assertNextSendAfter(60_000);
        assertNextSendAfter(60_000);
        assertExhaustedWarningOnce(503);
    }

    @Test
    public void gateOn_burstRetryFiringPastTheDeadlineThatSucceeds_logsNoWarning() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        send();
        clockSkewMillis += 60_001 - 2_000;
        advance(2_000);
        assertEquals(2, server.getRequestCount());
        assertTrue(deleted.get());
        assertEquals(0, warnings().size());
    }

    @Test
    public void gateOn_runNowPastTheBurstDeadlineIsSentOnceThenMovesToThe60SecondCadence() throws Exception {
        enableGate();
        enqueue(503, 4);
        send();
        advance(1_000);
        clockSkewMillis += 60_000;
        send();
        assertEquals("sent right away", 2, server.getRequestCount());
        assertNextSendAfter(60_000);
        assertNextSendAfter(60_000);
        assertExhaustedWarningOnce(503);
        verify(storage, never()).deleteTask(anyString());
    }

    @Test
    public void gateOn_429HoldEndingPastTheBurstDeadlineIsSentWhenTheHoldEnds() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(429));
        enqueue(503, 2);
        send();
        assertNextSendAfter(2_000);
        assertEquals(429, lastResponse().responseCode);
        assertNextSendAfter(60_000);
        assertNextSendAfter(60_000);
        assertExhaustedWarningOnce(503);
    }

    @Test
    public void gateOn_401PauseEndingPastTheBurstDeadlineIsSentWhenTheTokenArrives() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(401));
        enqueue(503, 2);
        send();
        assertNextSendAfter(2_000);
        assertEquals(401, lastResponse().responseCode);
        advance(300_000);
        runner.onAuthTokenReady();
        idle();
        assertEquals("sent when the token arrives", 3, server.getRequestCount());
        assertNextSendAfter(60_000);
        assertExhaustedWarningOnce(503);
    }

    @Test
    public void gateOn_429HoldEndingPastTheBurstDeadline_doesNotHoldTheQueueAnExtra60Seconds() throws Exception {
        enableGate();
        IterableTask head = task;
        IterableTask second = newTask();
        List<String> sentIds = useQueue(head, second);
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        send();
        assertNextSendAfter(2_000);
        advance(59_999);
        assertEquals(2, server.getRequestCount());
        advance(1);
        assertEquals(4, server.getRequestCount());
        assertEquals(Arrays.asList(head.id, head.id, head.id, second.id), sentIds);
    }

    void assertExhaustedWarningOnce(int responseCode) {
        List<String> warnings = new ArrayList<>();
        for (ShadowLog.LogItem item : warnings()) {
            if (item.msg.contains(task.id)) {
                warnings.add(item.msg);
            }
        }
        assertEquals(warnings.toString(), 1, warnings.size());
        String message = warnings.get(0);
        assertTrue(message, message.contains(IterableConstants.ENDPOINT_TRACK));
        assertTrue(message, message.contains("retry burst exhausted, retrying every 60 s"));
        assertTrue(message, message.endsWith("response code " + responseCode));
    }

    @Test
    public void gateOn_429_refundsTheAttemptAndKeepsTheBurstGoing() throws Exception {
        enableGate(3);
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(429));
        enqueue(503, 4);
        send();
        assertNextSendAfter(2_000);
        assertNextSendAfter(60_000);
        assertBurstSends(1);
        assertNextSendAfter(60_000);
    }

    @Test
    public void gateOn_401_refundsTheAttemptAndKeepsTheBurstGoing() throws Exception {
        enableGate(3);
        server.enqueue(new MockResponse().setResponseCode(503));
        server.enqueue(new MockResponse().setResponseCode(401));
        enqueue(503, 4);
        send();
        assertNextSendAfter(2_000);
        assertEquals(401, lastResponse().responseCode);
        runner.onAuthTokenReady();
        idle();
        assertEquals(3, responses.size());
        assertBurstSends(1);
        assertNextSendAfter(60_000);
    }

    @Test
    public void gateOn_runNowDuringABurstSendsOnceAndCountsTheSend() throws Exception {
        enableGate();
        enqueue(503, 7);
        send();
        advance(1_000);
        send();
        assertEquals(2, server.getRequestCount());
        advance(1_000);
        assertEquals("no extra send from the replaced burst retry", 2, server.getRequestCount());
        advance(1_000);
        assertEquals(3, server.getRequestCount());
        assertBurstSends(2);
        assertNextSendAfter(60_000);
    }

    @Test
    public void gateOn_deletingATaskClearsItsBurst() throws Exception {
        enableGate();
        exhaustBurst();
        sendTo(task, new MockResponse().setResponseCode(400));
        assertTrue(deleted.get());
        deleted.set(false);
        enqueue(503, 2);
        send();
        assertBurstSends(1);
    }

    @Test
    public void gateOn_clearRetryStateGivesAFreshBurst() throws Exception {
        enableGate();
        exhaustBurst();
        runner.clearRetryState();
        enqueue(503, 2);
        send();
        assertBurstSends(1);
    }

    @Test
    public void gateOn_newRunnerGivesAFreshBurst() throws Exception {
        enableGate();
        exhaustBurst();
        runner.dispose();
        idle();
        runner = newRunner();
        enqueue(503, 2);
        send();
        assertBurstSends(1);
    }

    @Test
    public void gateOn_tasksHaveIndependentBursts() throws Exception {
        enableGate();
        IterableTask first = task;
        exhaustBurst();
        task = newTask();
        enqueue(503, 5);
        send();
        assertBurstSends(4);
        task = first;
        enqueue(503, 2);
        send();
        assertNextSendAfter(60_000);
        assertEquals(2, warnings().size());
    }

    @Test
    public void gateOn_429First_thenA5xxStillGetsAFullBurst() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(429));
        enqueue(503, 6);
        send();
        assertNextSendAfter(60_000);
        assertBurstSends(4);
        assertNextSendAfter(60_000);
    }

    @Test
    public void gateOn_401PauseFirst_thenA5xxStillGetsAFullBurst() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(401));
        enqueue(503, 6);
        send();
        advance(60_000);
        runner.onAuthTokenReady();
        idle();
        assertEquals(503, lastResponse().responseCode);
        assertBurstSends(4);
        assertNextSendAfter(60_000);
    }

    @Test
    public void gateOn_noBurstKeepFirst_thenA5xxStillGetsAFullBurst() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(302));
        enqueue(503, 6);
        send();
        assertNextSendAfter(60_000);
        assertBurstSends(4);
        assertNextSendAfter(60_000);
        assertEquals("one warning per task across the 302 keep and the burst exhaustion", 1, warnings().size());
    }

    @Test
    public void gateOn_noBurstSendsBeforeTheFirst5xx_dontUseUpTheBurstsAttempts() throws Exception {
        enableGate();
        server.enqueue(minus1Response());
        send();
        for (int i = 0; i < 3; i++) {
            server.enqueue(minus1Response());
            assertNextSendAfter(60_000);
        }
        enqueue(503, 6);
        assertNextSendAfter(60_000);
        assertBurstSends(4);
        assertNextSendAfter(60_000);
    }

    @Test
    public void gateOn_deadlineIsMeasuredFromTheFirst5xxNotTheFirstSend() throws Exception {
        enableGate();
        assertBurstAfter429AtElapsedMillis(57_500, true);
        task = newTask();
        assertBurstAfter429AtElapsedMillis(57_501, false);
    }

    void assertBurstAfter429AtElapsedMillis(long elapsedMillis, boolean burstsAgain) {
        AtomicInteger sendCount = new AtomicInteger();
        beforeSend = () -> {
            if (sendCount.incrementAndGet() == 3) {
                clockSkewMillis += elapsedMillis - 2_000;
            }
        };
        server.enqueue(new MockResponse().setResponseCode(429));
        enqueue(503, 3);
        send();
        assertNextSendAfter(60_000);
        assertNextSendAfter(2_000);
        assertNextSendAfter(burstsAgain ? 2_000 : 60_000);
    }

    @Test
    public void gateOn_burstExhaustion_logsItsOwnWarningOnce() throws Exception {
        enableGate();
        enqueue(503, 8);
        send();
        assertBurstSends(4);
        assertNextSendAfter(60_000);
        assertNextSendAfter(60_000);
        List<ShadowLog.LogItem> warnings = warnings();
        assertEquals(1, warnings.size());
        String message = warnings.get(0).msg;
        assertTrue(message, message.contains("retry burst exhausted, retrying every 60 s"));
        assertFalse(message, message.contains("without a retry burst"));
    }

    @Test
    public void gateOn_429_holdsTheTaskUntilItsWaitEndsWhateverTriggersRunNow() throws Exception {
        enableGate();
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        send();
        Runnable[] triggers = {
                () -> runner.onTaskCreated(null), runner::onSwitchToForeground, runner::onNetworkConnected,
                runner::onAuthTokenReady, () -> runner.onTaskCreated(null)
        };
        for (Runnable trigger : triggers) {
            advance(10_000);
            trigger.run();
            idle();
        }
        assertEquals(1, server.getRequestCount());
        advance(9_999);
        assertEquals(1, server.getRequestCount());
        advance(1);
        assertEquals(2, server.getRequestCount());
        assertTrue(deleted.get());
    }

    @Test
    public void gateOn_429_secondTaskIsNotSentAheadOfTheHeldHead() throws Exception {
        enableGate();
        IterableTask head = task;
        IterableTask second = newTask();
        List<String> sentIds = useQueue(head, second);
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        send();
        for (int i = 0; i < 5; i++) {
            advance(10_000);
            runner.onTaskCreated(null);
            idle();
        }
        advance(9_999);
        assertEquals(1, server.getRequestCount());
        advance(1);
        assertEquals(3, server.getRequestCount());
        assertEquals(Arrays.asList(head.id, head.id, second.id), sentIds);
    }

    @Test
    public void gateOn_clearRetryStateDuringA429Send_keepsTheTaskOnThe60SecondCadence() throws Exception {
        enableGate();
        beforeSend = runner::clearRetryState;
        server.enqueue(new MockResponse().setResponseCode(429));
        send();
        beforeSend = () -> { };
        assertEquals(429, lastResponse().responseCode);
        assertKeptOn60SecondCadence();
    }

    @Test
    public void gateOff_429_runNowStillResendsRightAway() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(429));
        send();
        advance(10_000);
        send();
        assertEquals(2, server.getRequestCount());
    }

    @Test
    public void gateOff_5xx_neverBursts() throws Exception {
        enqueue(503, 2);
        send();
        assertNextSendAfter(60_000);
        assertEquals(0, warnings().size());
    }

    @Test
    public void storedFailure_burstThen60SecondKeeps_deliverOneRetriableFailure() throws Exception {
        enableGate();
        List<IterableResponseObject.Failure> failures = recordStoredFailures();
        enqueue(503, 8);
        send();
        assertBurstSends(4);
        assertNextSendAfter(60_000);
        assertOne(failures, IterableResponseObject.RetriableFailure.class, IterableResponseObject.Category.SERVER_ERROR, 503);
    }

    @Test
    public void storedFailure_429HoldThenSuccess_deliversOneRetriableFailure() throws Exception {
        enableGate();
        List<IterableResponseObject.Failure> failures = recordStoredFailures();
        server.enqueue(new MockResponse().setResponseCode(429));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        send();
        advance(60_000);
        assertTrue(deleted.get());
        assertOne(failures, IterableResponseObject.RetriableFailure.class, IterableResponseObject.Category.RATE_LIMITED, 429);
    }

    @Test
    public void storedFailure_401Pause_isRetriableWithTheClassifierCategory() throws Exception {
        for (boolean gate : new boolean[] {false, true}) {
            assertPausedFailure(gate, new MockResponse().setResponseCode(401),
                    IterableResponseObject.Category.CLIENT_ERROR);
            assertPausedFailure(gate, jwt401(), IterableResponseObject.Category.AUTH);
        }
    }

    @Test
    public void storedFailure_jwt401DeletedWithoutAutoRetry_isRetriableAuth() throws Exception {
        assertStoredFailure(jwt401(), IterableResponseObject.RetriableFailure.class,
                IterableResponseObject.Category.AUTH, 401);
        assertTrue(deleted.get());
    }

    void assertPausedFailure(boolean gate, MockResponse unauthorized, IterableResponseObject.Category category)
            throws Exception {
        deleted.set(false);
        task = newTask();
        remoteRetryConfig.setAutoRetryEnabled(true);
        localPolicy = gate ? enabledPolicy() : IterableNetworkRetryPolicy.DEFAULT;
        List<IterableResponseObject.Failure> failures = recordStoredFailures();
        server.enqueue(unauthorized);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        send();
        assertFalse(deleted.get());
        runner.onAuthTokenReady();
        idle();
        assertTrue(deleted.get());
        assertOne(failures, IterableResponseObject.RetriableFailure.class, category, 401);
    }

    static MockResponse jwt401() {
        return new MockResponse().setResponseCode(401).setBody("{\"code\":\"InvalidJwtPayload\"}");
    }

    @Test
    public void storedFailure_keptByTheRunner_isRetriableWithTheGateOnAndOff() throws Exception {
        assertStoredFailure(new MockResponse().setResponseCode(503), IterableResponseObject.RetriableFailure.class,
                IterableResponseObject.Category.SERVER_ERROR, 503);
        assertStoredFailure(new MockResponse().setResponseCode(200), IterableResponseObject.RetriableFailure.class,
                IterableResponseObject.Category.SDK, 200);
        enableGate();
        assertStoredFailure(minus1Response(), IterableResponseObject.RetriableFailure.class,
                IterableResponseObject.Category.SDK, null);
    }

    @Test
    public void storedFailure_deletedByTheRunner_isTerminalWithTheGateOnAndOff() throws Exception {
        assertStoredFailure(new MockResponse().setResponseCode(400), IterableResponseObject.TerminalFailure.class,
                IterableResponseObject.Category.CLIENT_ERROR, 400);
        assertStoredFailure(new MockResponse().setResponseCode(401), IterableResponseObject.TerminalFailure.class,
                IterableResponseObject.Category.CLIENT_ERROR, 401);
        enableGate();
        assertStoredFailure(new MockResponse().setResponseCode(200), IterableResponseObject.TerminalFailure.class,
                IterableResponseObject.Category.SDK, 200);
        assertStoredFailure(new MockResponse().setResponseCode(404), IterableResponseObject.TerminalFailure.class,
                IterableResponseObject.Category.CLIENT_ERROR, 404);
    }

    @Test
    public void storedFailure_keptThenDeleted_deliversOnlyTheFirstFailure() throws Exception {
        List<IterableResponseObject.Failure> failures = recordStoredFailures();
        server.enqueue(new MockResponse().setResponseCode(503));
        send();
        server.enqueue(new MockResponse().setResponseCode(400));
        advance(60_000);
        assertTrue(deleted.get());
        assertOne(failures, IterableResponseObject.RetriableFailure.class, IterableResponseObject.Category.SERVER_ERROR, 503);
    }

    @Test
    public void storedFailure_legacyHandlerGetsTheResponseReasonAndJsonOnTheMainThread() throws Exception {
        for (boolean gate : new boolean[] {false, true}) {
            if (gate) {
                enableGate();
            }
            for (MockResponse response : new MockResponse[] {
                    new MockResponse().setResponseCode(400).setBody("{\"msg\":\"Bad params\",\"code\":\"BadParams\"}"),
                    new MockResponse().setResponseCode(503)}) {
                deleted.set(false);
                task = newTask();
                List<Object[]> calls = new ArrayList<>();
                TaskScheduler.failureCallbackMap.put(task.id, (reason, data) -> calls.add(
                        new Object[] {reason, data, Looper.myLooper() == getMainLooper()}));
                server.enqueue(response);
                send();
                assertEquals(1, calls.size());
                assertEquals(lastResponse().errorMessage, calls.get(0)[0]);
                assertTrue(lastResponse().responseJson == calls.get(0)[1]);
                assertEquals(true, calls.get(0)[2]);
            }
        }
        assertEquals("Bad params", responses.get(0).errorMessage);
        assertEquals("{\"msg\":\"Bad params\",\"code\":\"BadParams\"}", responses.get(0).responseJson.toString());
        assertEquals("Internal Server Error", responses.get(1).errorMessage);
    }

    void assertStoredFailure(MockResponse response, Class<?> type, IterableResponseObject.Category category,
                             Integer status) throws Exception {
        deleted.set(false);
        task = newTask();
        List<IterableResponseObject.Failure> failures = recordStoredFailures();
        server.enqueue(response);
        send();
        assertOne(failures, type, category, status);
    }

    List<IterableResponseObject.Failure> recordStoredFailures() {
        List<IterableResponseObject.Failure> failures = new ArrayList<>();
        TaskScheduler.failureCallbackMap.put(task.id, new IterableHelper.FailureResultHandler() {
            @Override
            public void onFailure(String reason, JSONObject data) {
                throw new AssertionError("legacy method called for " + reason);
            }

            @Override
            public void onFailureResult(IterableResponseObject.Failure failure) {
                failures.add(failure);
            }
        });
        TaskScheduler.successCallbackMap.put(task.id, data -> {
            throw new AssertionError("success after a failure");
        });
        return failures;
    }

    void assertOne(List<IterableResponseObject.Failure> failures, Class<?> type,
                   IterableResponseObject.Category category, Integer status) {
        assertEquals(failures.toString(), 1, failures.size());
        IterableResponseObject.Failure failure = failures.get(0);
        assertEquals(type, failure.getClass());
        assertEquals(category, failure.getCategory());
        assertEquals(status, failure.getHttpStatusCode());
        if (failure instanceof IterableResponseObject.TerminalFailure) {
            assertFalse(((IterableResponseObject.TerminalFailure) failure).isRetriesExhausted());
        }
    }

    List<String> useQueue(IterableTask... tasks) {
        List<IterableTask> queue = new ArrayList<>(Arrays.asList(tasks));
        Set<String> processing = new HashSet<>();
        when(storage.getNextScheduledTask()).thenAnswer(invocation -> {
            for (IterableTask queued : queue) {
                if (!processing.contains(queued.id)) {
                    return queued;
                }
            }
            return null;
        });
        when(storage.markTaskProcessingIfAvailable(anyString()))
                .thenAnswer(invocation -> processing.add(invocation.getArgument(0)));
        doAnswer(invocation -> {
            if (!(Boolean) invocation.getArgument(1)) {
                processing.remove(invocation.<String>getArgument(0));
            }
            return true;
        }).when(storage).updateIsProcessing(anyString(), anyBoolean());
        doAnswer(invocation -> {
            String id = invocation.getArgument(0);
            queue.removeIf(queued -> queued.id.equals(id));
            processing.remove(id);
            return null;
        }).when(storage).deleteTask(anyString());
        List<String> sentIds = new ArrayList<>();
        runner.addTaskCompletedListener((taskId, result, response) -> sentIds.add(taskId));
        return sentIds;
    }

    void exhaustBurst() {
        enqueue(503, 6);
        send();
        assertBurstSends(4);
        assertNextSendAfter(60_000);
    }

    void enqueue(int code, int count) {
        for (int i = 0; i < count; i++) {
            server.enqueue(new MockResponse().setResponseCode(code));
        }
    }

    void assertBurstSends(int count) {
        for (int i = 0; i < count; i++) {
            assertNextSendAfter(2_000);
        }
    }

    void assertNextSendAfter(long millis) {
        int sent = responses.size();
        advance(millis - 1);
        assertEquals("no send before " + millis + " ms", sent, responses.size());
        advance(1);
        assertEquals("send at " + millis + " ms", sent + 1, responses.size());
    }

    void advance(long millis) {
        looper().idleFor(Duration.ofMillis(millis));
        idle();
    }

    void enableGate(int maxAttempts) {
        remoteRetryConfig.setAutoRetryEnabled(true);
        localPolicy = new IterableNetworkRetryPolicy.Builder().setRetryEnabled(true)
                .setMaxAttempts(maxAttempts).setTotalDeadline(600).build();
    }

    void enableGate() {
        localPolicy = enabledPolicy();
        remoteRetryConfig.setAutoRetryEnabled(true);
    }

    static IterableNetworkRetryPolicy enabledPolicy() {
        return new IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).build();
    }

    List<ShadowLog.LogItem> warnings() {
        List<ShadowLog.LogItem> warnings = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag("IterableTaskRunner")) {
            if (item.type == Log.WARN) {
                warnings.add(item);
            }
        }
        return warnings;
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
        assertTrue("deleted", deleted.get());
        int sent = server.getRequestCount();
        looper().idleFor(Duration.ofMinutes(5));
        assertEquals("not re-sent", sent, server.getRequestCount());
    }

    static MockResponse minus1Response() {
        return new MockResponse().setStatus("HTTP/1.1 abc Unknown");
    }

    void sendTo(IterableTask next, MockResponse response) {
        task = next;
        deleted.set(false);
        server.enqueue(response);
        send();
    }

    static IterableTask newTask() throws Exception {
        return newTask(new JSONObject());
    }

    static IterableTask newTask(JSONObject data) throws Exception {
        IterableApiRequest request = new IterableApiRequest("apiKey", IterableConstants.ENDPOINT_TRACK,
                data, IterableApiRequest.POST, null, null, null);
        return new IterableTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, request.toJSONObject().toString());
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
