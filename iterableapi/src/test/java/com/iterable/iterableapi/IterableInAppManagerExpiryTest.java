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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import androidx.activity.ComponentActivity;

import com.iterable.iterableapi.unit.PathBasedQueueDispatcher;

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

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        dispatcher = new PathBasedQueueDispatcher();
        server.setDispatcher(dispatcher);
        final IterableInAppHandler inAppHandler = mock(IterableInAppHandler.class);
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
    public void showMessage_expiredFromBackgroundThread_isNotShownOrChanged() throws Exception {
        IterableInAppMessage message = syncMessageAndSetTime(EXPIRES_AT + 60_000L);

        LooperTestUtils.runOnBackgroundLooperAndWait(() -> inAppManager.showMessage(message));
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

    // Mirrors the React Native bridge, which looks the message up by ID after the app got it from getMessages().
    private IterableInAppMessage syncMessageAndSetTime(long currentTimeMillis) throws Exception {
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
