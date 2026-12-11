package com.iterable.iterableapi;

import static android.os.Looper.getMainLooper;
import static junit.framework.Assert.assertEquals;
import static junit.framework.Assert.assertFalse;
import static junit.framework.Assert.assertNull;
import static junit.framework.Assert.assertTrue;
import static org.junit.Assert.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import androidx.activity.ComponentActivity;

import com.iterable.iterableapi.unit.PathBasedQueueDispatcher;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowDialog;

import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

public class IterableInAppManagerExpiryTest extends BaseTest {
    private static final String MESSAGE_ID = "7kx2MmoGdCpuZao9fDueuQoXVAZuDaVV";
    private static final long EXPIRES_AT = 1949157312395L; // expiresAt in inapp_payload_single.json

    private MockWebServer server;
    private PathBasedQueueDispatcher dispatcher;
    private ActivityController<ComponentActivity> controller;
    private IterableInAppManager inAppManager;
    private IterableInAppHandler inAppHandler;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        dispatcher = new PathBasedQueueDispatcher();
        server.setDispatcher(dispatcher);
        inAppHandler = mock(IterableInAppHandler.class);
        when(inAppHandler.onNewInApp(any(IterableInAppMessage.class))).thenReturn(IterableInAppHandler.InAppResponse.SKIP);
        IterableApi.overrideURLEndpointPath(server.url("").toString());
        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests();
        IterableTestUtils.createIterableApiNew(builder -> builder.setInAppHandler(inAppHandler));
        while (server.takeRequest(200, TimeUnit.MILLISECONDS) != null) { }
        shadowOf(getMainLooper()).idle();
        controller = Robolectric.buildActivity(ComponentActivity.class).create().start().resume();
        shadowOf(getMainLooper()).idle();
        inAppManager = IterableApi.getInstance().getInAppManager();
    }

    @After
    public void tearDown() throws Exception {
        if (ShadowDialog.getLatestDialog() != null) {
            ShadowDialog.getLatestDialog().dismiss();
        }
        controller.pause().stop().destroy();
        server.shutdown();
        IterableActivityMonitor.getInstance().unregisterLifecycleCallbacks(getContext());
        IterableActivityMonitor.instance = new IterableActivityMonitor();
        IterableTestUtils.resetIterableApi();
    }

    @Test
    public void showMessage_expiredWithConsume_isNotShownOrChanged() throws Exception {
        IterableInAppMessage message = syncMessageAndSetTime(EXPIRES_AT + 60_000L);
        IterableHelper.IterableUrlCallback callback = mock(IterableHelper.IterableUrlCallback.class);

        inAppManager.showMessage(message, true, callback);
        shadowOf(getMainLooper()).idle();

        assertNotShownOrChanged(message);
        verify(callback, never()).execute(any());
    }

    @Test
    public void showMessage_expiredWithoutConsume_isNotShownOrChanged() throws Exception {
        IterableInAppMessage message = syncMessageAndSetTime(EXPIRES_AT + 60_000L);

        inAppManager.showMessage(message, false, null);
        shadowOf(getMainLooper()).idle();

        assertNotShownOrChanged(message);
    }

    @Test
    public void showMessage_expiresBeforeMainThreadRuns_isNotShownOrChanged() throws Exception {
        IterableInAppMessage message = syncMessageAndSetTime(EXPIRES_AT - 1_000L);

        // Still valid when called; expires before the posted display runs on main.
        LooperTestUtils.runOnBackgroundLooperAndWait(() -> inAppManager.showMessage(message));
        doReturn(EXPIRES_AT + 60_000L).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        shadowOf(getMainLooper()).idle();

        assertNotShownOrChanged(message);
    }

    @Test
    public void showMessage_notYetExpired_isShown() throws Exception {
        IterableInAppMessage message = syncMessageAndSetTime(EXPIRES_AT - 1_000L);

        inAppManager.showMessage(message, true, null);
        shadowOf(getMainLooper()).idle();

        assertNotNull(IterableInAppDialogNotification.getInstance());
        assertTrue(message.isRead());
        assertTrue(message.isMarkedForDeletion());
    }

    @Test
    public void processMessages_messageExpiresDuringOnNewInApp_showsNextMessage() throws Exception {
        final long now = EXPIRES_AT - 60_000L;
        doReturn(now).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        JSONObject payload = expiringAndNextPayload(now);

        // Like the React Native handler, which can block for up to 2 seconds before answering.
        when(inAppHandler.onNewInApp(any(IterableInAppMessage.class))).thenAnswer(invocation -> {
            IterableInAppMessage message = invocation.getArgument(0);
            if (MESSAGE_ID.equals(message.getMessageId())) {
                doReturn(now + 2_000L).when(utilsRule.iterableUtilSpy).currentTimeMillis();
            }
            return IterableInAppHandler.InAppResponse.SHOW;
        });

        dispatcher.enqueueResponse("/inApp/getMessages", new MockResponse().setBody(payload.toString()));
        inAppManager.syncInApp();
        shadowOf(getMainLooper()).idle();

        IterableInAppMessage expired = inAppManager.getMessageById(MESSAGE_ID);
        IterableInAppMessage shown = inAppManager.getMessageById("nextMessageId");
        assertTrue(expired.isProcessed());
        assertFalse(expired.isRead());
        assertNotNull(IterableInAppDialogNotification.getInstance());
        assertTrue(shown.isRead());
    }

    @Test
    public void autoDisplayFromWorkerThread_messageExpiresBeforeMainRuns_showsNextMessage() throws Exception {
        final long now = EXPIRES_AT - 60_000L;
        doReturn(now).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        when(inAppHandler.onNewInApp(any(IterableInAppMessage.class))).thenReturn(IterableInAppHandler.InAppResponse.SHOW);
        inAppManager.setAutoDisplayPaused(true);
        dispatcher.enqueueResponse("/inApp/getMessages", new MockResponse().setBody(expiringAndNextPayload(now).toString()));
        inAppManager.syncInApp();
        shadowOf(getMainLooper()).idle();

        // processMessages runs on the worker and posts the display; the message expires before main runs it.
        LooperTestUtils.runOnBackgroundLooperAndWait(() -> inAppManager.setAutoDisplayPaused(false));
        doReturn(now + 2_000L).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        shadowOf(getMainLooper()).idle();

        assertFalse(inAppManager.getMessageById(MESSAGE_ID).isRead());
        assertNotNull(IterableInAppDialogNotification.getInstance());
        assertTrue(inAppManager.getMessageById("nextMessageId").isRead());
    }

    @Test
    public void processMessages_handlerPausesWhileMessageExpires_doesNotOfferNextMessage() throws Exception {
        final long now = EXPIRES_AT - 60_000L;
        doReturn(now).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        when(inAppHandler.onNewInApp(any(IterableInAppMessage.class))).thenAnswer(invocation -> {
            IterableInAppMessage message = invocation.getArgument(0);
            if (MESSAGE_ID.equals(message.getMessageId())) {
                inAppManager.setAutoDisplayPaused(true);
                doReturn(now + 2_000L).when(utilsRule.iterableUtilSpy).currentTimeMillis();
            }
            return IterableInAppHandler.InAppResponse.SHOW;
        });

        dispatcher.enqueueResponse("/inApp/getMessages", new MockResponse().setBody(expiringAndNextPayload(now).toString()));
        inAppManager.syncInApp();
        shadowOf(getMainLooper()).idle();

        IterableInAppMessage next = inAppManager.getMessageById("nextMessageId");
        verify(inAppHandler, never()).onNewInApp(next);
        assertFalse(next.isProcessed());
        assertNull(IterableInAppDialogNotification.getInstance());
    }

    @Test
    public void showMessageFromWorkerThread_messageExpiresBeforeMainRuns_doesNotStartAutoDisplay() throws Exception {
        final long now = EXPIRES_AT - 60_000L;
        doReturn(now).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        when(inAppHandler.onNewInApp(any(IterableInAppMessage.class))).thenReturn(IterableInAppHandler.InAppResponse.DEFER);
        dispatcher.enqueueResponse("/inApp/getMessages", new MockResponse().setBody(expiringAndNextPayload(now).toString()));
        inAppManager.syncInApp();
        shadowOf(getMainLooper()).idle();
        when(inAppHandler.onNewInApp(any(IterableInAppMessage.class))).thenReturn(IterableInAppHandler.InAppResponse.SHOW);
        IterableInAppMessage expiring = inAppManager.getMessageById(MESSAGE_ID);
        IterableInAppMessage next = inAppManager.getMessageById("nextMessageId");

        LooperTestUtils.runOnBackgroundLooperAndWait(() -> inAppManager.showMessage(expiring));
        doReturn(now + 2_000L).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        shadowOf(getMainLooper()).idle();

        verify(inAppHandler, times(1)).onNewInApp(next);
        assertFalse(next.isRead());
        assertNull(IterableInAppDialogNotification.getInstance());
    }

    // "expiring" (priority 100) expires a second after now, "nextMessageId" (priority 200) an hour after.
    private JSONObject expiringAndNextPayload(long now) throws Exception {
        JSONObject payload = new JSONObject(IterableTestUtils.getResourceString("inapp_payload_single.json"));
        JSONArray messages = payload.getJSONArray(IterableConstants.ITERABLE_IN_APP_MESSAGE);
        JSONObject expiring = messages.getJSONObject(0);
        expiring.put(IterableConstants.ITERABLE_IN_APP_PRIORITY_LEVEL, 100.0);
        expiring.put(IterableConstants.ITERABLE_IN_APP_EXPIRES_AT, now + 1_000L);
        JSONObject next = new JSONObject(expiring.toString());
        next.put(IterableConstants.KEY_MESSAGE_ID, "nextMessageId");
        next.put(IterableConstants.ITERABLE_IN_APP_PRIORITY_LEVEL, 200.0);
        next.put(IterableConstants.ITERABLE_IN_APP_EXPIRES_AT, now + 3_600_000L);
        messages.put(next);
        return payload;
    }

    // Mirrors the React Native bridge, which looks the message up by ID after the app got it from getMessages().
    private IterableInAppMessage syncMessageAndSetTime(long currentTimeMillis) throws Exception {
        doReturn(EXPIRES_AT - 60_000L).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        dispatcher.enqueueResponse("/inApp/getMessages", new MockResponse().setBody(IterableTestUtils.getResourceString("inapp_payload_single.json")));
        inAppManager.syncInApp();
        shadowOf(getMainLooper()).idle();
        assertEquals(1, inAppManager.getMessages().size());

        doReturn(currentTimeMillis).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        IterableInAppMessage message = inAppManager.getMessageById(MESSAGE_ID);
        assertNotNull(message);
        return message;
    }

    private void assertNotShownOrChanged(IterableInAppMessage message) {
        assertEquals(0, inAppManager.getMessages().size());
        assertNull(IterableInAppDialogNotification.getInstance());
        assertFalse(message.isRead());
        assertFalse(message.isMarkedForDeletion());
        assertFalse(message.isConsumed());
    }
}
