package com.iterable.iterableapi;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Looper;

import com.iterable.iterableapi.unit.TestRunner;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

@RunWith(TestRunner.class)
public class CorruptOfflineRowTest extends BaseTest {
    private IterableTaskStorage storage;
    private SQLiteDatabase database;
    private HealthMonitor healthMonitor;
    private IterableTaskRunner runner;
    private TaskScheduler scheduler;
    private MockWebServer server;
    private final IterableRemoteRetryConfig remoteRetryConfig = new IterableRemoteRetryConfig();
    private IterableNetworkRetryPolicy policy = IterableNetworkRetryPolicy.DEFAULT;
    private final List<String> networkThreadErrors = new ArrayList<>();
    private final List<String> mainThreadErrors = new ArrayList<>();
    private static final int MAX_LOOPER_STEPS = 200;

    @Before
    public void setUp() throws Exception {
        ReflectionHelpers.setStaticField(IterableTaskStorage.class, "sharedInstance", null);
        storage = IterableTaskStorage.sharedInstance(getContext());
        storage.deleteAllTasks();
        database = ReflectionHelpers.getField(storage, "database");
        server = new MockWebServer();
        server.start();
        IterableApi.overrideURLEndpointPath(server.url("").toString());

        IterableActivityMonitor activityMonitor = mock(IterableActivityMonitor.class);
        IterableNetworkConnectivityManager network = mock(IterableNetworkConnectivityManager.class);
        when(activityMonitor.isInForeground()).thenReturn(true);
        when(network.isConnected()).thenReturn(true);
        IterableRequestDispatcher dispatcher = new IterableRequestDispatcher(
                Runnable::run,
                Runnable::run,
                (runnable, delayMs) -> runnable.run()
        );
        healthMonitor = new HealthMonitor(storage);
        runner = new IterableTaskRunner(storage, activityMonitor, network, healthMonitor,
                new ApiEndpointClassification(), dispatcher, remoteRetryConfig, () -> policy);
        scheduler = new TaskScheduler(storage, runner, dispatcher);
    }

    @After
    public void tearDown() throws Exception {
        if (runner.handler.getLooper().getThread().isAlive()) {
            runner.dispose();
        }
        server.shutdown();
        storage.deleteAllTasks();
        ReflectionHelpers.setStaticField(IterableTaskStorage.class, "sharedInstance", null);
        IterableTestUtils.resetIterableApi();
    }

    @Test
    public void testMalformedJsonRowIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent("{not json", "API");
    }

    @Test
    public void testNullDataRowIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent(null, "API");
    }

    @Test
    public void testRowMissingDataFieldIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent(
                "{\"apiKey\":\"k\",\"resourcePath\":\"api/test\",\"requestType\":\"POST\"}", "API");
    }

    @Test
    public void testRowMissingApiKeyFieldIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent(
                "{\"resourcePath\":\"api/test\",\"requestType\":\"POST\",\"data\":{}}", "API");
    }

    @Test
    public void testUnreadableRowContentsAreNotLogged() throws Exception {
        ShadowLog.clear();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(err, true));
        try {
            assertCorruptRowDroppedAndValidTaskSent(
                    "{\"apiKey\":\"secret-api-key\",\"authToken\":\"secret-jwt\",\"data\":{", "API");
        } finally {
            System.setErr(originalErr);
        }
        StringBuilder logs = new StringBuilder(err.toString());
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            logs.append(item.msg).append(item.throwable);
        }
        assertFalse("stored row contents were logged: " + logs, logs.toString().contains("secret"));
    }

    @Test
    public void testNumericRequestTypeRowIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent(
                "{\"apiKey\":\"k\",\"resourcePath\":\"api/test\",\"requestType\":5,\"data\":{}}", "API");
    }

    @Test
    public void testUnknownRequestTypeRowIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent(
                "{\"apiKey\":\"k\",\"resourcePath\":\"api/test\",\"requestType\":\"PUT\",\"data\":{}}", "API");
    }

    @Test
    public void testUnknownTaskTypeRowIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent(validRequestData(), "PUSH");
    }

    @Test
    public void testNullTaskTypeRowIsDropped() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent(validRequestData(), null);
    }

    @Test
    public void testNullIdUnknownTypeRowIsDropped() throws Exception {
        assertNullIdRowDroppedAndValidTaskSent("PUSH");
    }

    @Test
    public void testNullIdNullTypeRowIsDropped() throws Exception {
        assertNullIdRowDroppedAndValidTaskSent(null);
    }

    @Test
    public void testNullIdApiTypeRowIsDropped() throws Exception {
        assertNullIdRowDroppedAndValidTaskSent("API");
    }

    @Test
    public void testValidRowIsSent() throws Exception {
        insertRow("first", 1000L, validRequestData(), "API");
        insertRow("second", 2000L, validRequestData(), "API");
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        runner.start();
        drainLoopers();

        assertNoThreadErrors();
        assertFalse(rowExists("first"));
        assertFalse(rowExists("second"));
        assertEquals(2, server.getRequestCount());
        assertEquals("/api/test", server.takeRequest().getPath());
        assertTrue(healthMonitor.canProcess());
    }

    @Test
    public void testRequestQueuedAfterDroppedRowIsSent() throws Exception {
        assertCorruptRowDroppedAndValidTaskSent("{not json", "API");
        int requestsBefore = server.getRequestCount();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        scheduler.scheduleTask(new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST",
                null, null, null), null, null);
        drainLoopers();

        assertNoThreadErrors();
        assertEquals(requestsBefore + 1, server.getRequestCount());
        assertEquals(0, storage.getAllTaskIds().size());
    }

    @Test
    public void testNullApiKeyRequestQueuedBySdkFailsWithoutCrash() throws Exception {
        assertNullApiKeyRequestFailsWithoutCrash();
    }

    @Test
    public void testNullApiKeyRequestFailsWithoutCrashWithRetryGateOn() throws Exception {
        policy = new IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).build();
        remoteRetryConfig.setAutoRetryEnabled(true);
        assertNullApiKeyRequestFailsWithoutCrash();
    }

    private void assertNullApiKeyRequestFailsWithoutCrash() throws Exception {
        List<IterableResponseObject.Failure> failures = new ArrayList<>();
        List<JSONObject> successes = new ArrayList<>();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        scheduler.scheduleTask(new IterableApiRequest(null, IterableConstants.ENDPOINT_TRACK_PUSH_OPEN,
                new JSONObject(), "POST", null, null, null), successes::add, new IterableHelper.FailureResultHandler() {
                    @Override
                    public void onFailure(String reason, JSONObject data) {
                        throw new AssertionError("legacy method called");
                    }

                    @Override
                    public void onFailureResult(IterableResponseObject.Failure failure) {
                        failures.add(failure);
                    }
                });
        scheduler.scheduleTask(new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST",
                null, null, null), null, null);
        drainLoopers();

        assertNoThreadErrors();
        assertEquals(1, failures.size());
        IterableResponseObject.TerminalFailure failure = (IterableResponseObject.TerminalFailure) failures.get(0);
        assertEquals(IterableResponseObject.Category.SDK, failure.getCategory());
        assertEquals("Offline task could not be processed", failure.getReason());
        assertNull(failure.getHttpStatusCode());
        assertNull(failure.getResponseJson());
        assertFalse(failure.isRetriesExhausted());
        assertTrue("dropped request reported success", successes.isEmpty());
        assertEquals(1, server.getRequestCount());
        assertEquals("/api/test", server.takeRequest().getPath());
        assertEquals(0, storage.getAllTaskIds().size());
        assertTrue(healthMonitor.canProcess());
    }

    @Test
    public void testDroppedRowGivesPlainHandlerTheSameFailureArguments() throws Exception {
        IterableHelper.FailureHandler handler = mock(IterableHelper.FailureHandler.class);
        assertCorruptRowDroppedAndValidTaskSent(validRequestData(), "PUSH", handler);
        verify(handler).onFailure("Offline task could not be processed", null);
        verifyNoMoreInteractions(handler);
    }

    @Test
    public void testDroppedRowGivesFailureResultHandlerOneSdkTerminalFailure() throws Exception {
        IterableHelper.FailureResultHandler handler = mock(IterableHelper.FailureResultHandler.class);
        assertCorruptRowDroppedAndValidTaskSent(validRequestData(), "PUSH", handler);
        ArgumentCaptor<IterableResponseObject.Failure> captor = ArgumentCaptor.forClass(IterableResponseObject.Failure.class);
        verify(handler).onFailureResult(captor.capture());
        verifyNoMoreInteractions(handler);
        IterableResponseObject.TerminalFailure failure = (IterableResponseObject.TerminalFailure) captor.getValue();
        assertEquals(IterableResponseObject.Category.SDK, failure.getCategory());
        assertEquals("Offline task could not be processed", failure.getReason());
        assertNull(failure.getHttpStatusCode());
        assertNull(failure.getResponseJson());
        assertNull(failure.getIterableCode());
        assertFalse(failure.isRetriesExhausted());
    }

    private void assertCorruptRowDroppedAndValidTaskSent(String corruptData, String corruptType) throws Exception {
        List<String> failures = new ArrayList<>();
        assertCorruptRowDroppedAndValidTaskSent(corruptData, corruptType, (reason, data) -> failures.add(reason));
        assertEquals("failure callback of dropped row (type=" + corruptType + ") not called", 1, failures.size());
    }

    private void assertCorruptRowDroppedAndValidTaskSent(String corruptData, String corruptType,
                                                         IterableHelper.FailureHandler failureHandler) throws Exception {
        List<JSONObject> successes = new ArrayList<>();
        insertRow("corrupt", 1000L, corruptData, corruptType);
        insertRow("valid", 2000L, validRequestData(), "API");
        TaskScheduler.successCallbackMap.put("corrupt", successes::add);
        TaskScheduler.failureCallbackMap.put("corrupt", failureHandler);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        runner.start();
        drainLoopers();

        assertNoThreadErrors();
        assertTrue("dropped row (type=" + corruptType + ") reported success", successes.isEmpty());
        assertFalse("failure callback of dropped row still registered",
                TaskScheduler.failureCallbackMap.containsKey("corrupt"));
        assertFalse("success callback of dropped row still registered",
                TaskScheduler.successCallbackMap.containsKey("corrupt"));
        assertFalse("corrupt row left at head of queue", rowExists("corrupt"));
        assertFalse("valid task not processed", rowExists("valid"));
        assertEquals("valid task behind corrupt row not sent", 1, server.getRequestCount());
        assertTrue("runner disabled for rest of process", healthMonitor.canProcess());
        assertTrue("network thread died", runner.handler.getLooper().getThread().isAlive());
    }

    private void assertNullIdRowDroppedAndValidTaskSent(String corruptType) throws Exception {
        insertRow(null, 500L, validRequestData(), corruptType);
        insertRow("valid", 1000L, validRequestData(), "API");
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        runner.start();
        drainLoopers();

        assertNoThreadErrors();
        assertFalse("null-id row left at head of queue", nullIdRowExists());
        assertFalse("valid task not processed", rowExists("valid"));
        assertEquals("valid task behind null-id row not sent", 1, server.getRequestCount());
        assertTrue("network thread died", runner.handler.getLooper().getThread().isAlive());
    }

    private String validRequestData() throws Exception {
        return new IterableApiRequest("apiKey", "api/test", new JSONObject(), "POST",
                null, null, null).toJSONObject().toString();
    }

    private void drainLoopers() {
        ShadowLooper network = shadowOf(runner.handler.getLooper());
        ShadowLooper main = shadowOf(Looper.getMainLooper());
        for (int i = 0; i < MAX_LOOPER_STEPS; i++) {
            if (network.isIdle() && main.isIdle()) {
                return;
            }
            if (!network.isIdle()) {
                try {
                    network.runOneTask();
                } catch (Throwable t) {
                    networkThreadErrors.add(describe(t));
                }
            }
            if (!main.isIdle()) {
                try {
                    main.runOneTask();
                } catch (Throwable t) {
                    mainThreadErrors.add(describe(t));
                }
            }
        }
        throw new AssertionError("loopers still busy after " + MAX_LOOPER_STEPS + " steps");
    }

    private void assertNoThreadErrors() {
        assertTrue("network thread errors: " + networkThreadErrors, networkThreadErrors.isEmpty());
        assertTrue("main thread errors: " + mainThreadErrors, mainThreadErrors.isEmpty());
    }

    private void insertRow(String id, long scheduled, String data, String type) {
        ContentValues values = new ContentValues();
        if (id != null) {
            values.put(IterableTaskStorage.TASK_ID, id);
        } else {
            values.putNull(IterableTaskStorage.TASK_ID);
        }
        values.put(IterableTaskStorage.NAME, "api/test");
        values.put(IterableTaskStorage.VERSION, 1);
        values.put(IterableTaskStorage.CREATED_AT, 1000L);
        values.put(IterableTaskStorage.SCHEDULED_AT, scheduled);
        values.put(IterableTaskStorage.ATTEMPTS, 0);
        if (data != null) {
            values.put(IterableTaskStorage.DATA, data);
        } else {
            values.putNull(IterableTaskStorage.DATA);
        }
        if (type != null) {
            values.put(IterableTaskStorage.TYPE, type);
        } else {
            values.putNull(IterableTaskStorage.TYPE);
        }
        database.insertOrThrow(IterableTaskStorage.ITERABLE_TASK_TABLE_NAME, null, values);
    }

    private boolean rowExists(String id) {
        Cursor cursor = database.rawQuery("select 1 from OfflineTask where task_id = ?", new String[]{id});
        boolean exists = cursor.moveToFirst();
        cursor.close();
        return exists;
    }

    private boolean nullIdRowExists() {
        Cursor cursor = database.rawQuery("select 1 from OfflineTask where task_id is null", null);
        boolean exists = cursor.moveToFirst();
        cursor.close();
        return exists;
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName() + ": " + t.getMessage());
        StackTraceElement[] frames = t.getStackTrace();
        for (int i = 0; i < Math.min(4, frames.length); i++) {
            sb.append(" | at ").append(frames[i]);
        }
        if (t.getCause() != null && t.getCause() != t) {
            sb.append(" | caused by ").append(describe(t.getCause()));
        }
        return sb.toString();
    }
}
