package com.iterable.iterableapi;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@Config(sdk = 21)
@RunWith(RobolectricTestRunner.class)
public class IterableBackgroundInitRobustnessTest {

    private static final String TEST_API_KEY = "test-api-key";
    private static final String TEST_EMAIL = "user@example.com";
    private static final String TEST_USER_ID = "user-id";
    private static final String DROP_WARNING = "No user is loaded yet and unknown user activation is not ready, dropping this call";

    private Context context;
    private IterableApiClient apiClient;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        IterableTestUtils.resetIterableApi();
        apiClient = mock(IterableApiClient.class);
        ShadowLog.clear();
    }

    @After
    public void tearDown() {
        IterableTestUtils.resetIterableApi();
    }

    @AfterClass
    public static void tearDownClass() {
        IterableBackgroundInitializer.shutdownBackgroundExecutor();
    }

    // Mirrors what initializeInBackground publishes on the caller thread before initialize runs.
    private IterableApi startBackgroundInitWindow() {
        IterableApi api = IterableApi.sharedInstance;
        api._applicationContext = context;
        api._apiKey = TEST_API_KEY;
        api.config = new IterableConfig.Builder().setEnableUnknownUserActivation(true).setLogLevel(Log.WARN).build();
        api.apiClient = apiClient;
        context.getSharedPreferences(IterableConstants.SHARED_PREFS_FILE, Context.MODE_PRIVATE).edit()
                .putBoolean(IterableConstants.SHARED_PREFS_VISITOR_USAGE_TRACKED, true).commit();
        IterableBackgroundInitializer.simulateInitializingState();
        return api;
    }

    private IterableApi afterInitTimeout() {
        IterableApi api = startBackgroundInitWindow();
        IterableBackgroundInitializer.simulateInitializationComplete();
        return api;
    }

    private static IterableApi loggedIn(IterableApi api) throws Exception {
        setField(api, "_email", TEST_EMAIL);
        return api;
    }

    private static IterableApi withUnknownUserManager(IterableApi api, UnknownUserManager manager) throws Exception {
        setField(api, "unknownUserManager", manager);
        return api;
    }

    private static void callAllUnknownUserSites(IterableApi api) throws Exception {
        api.updateUser(new JSONObject().put("key", "value"));
        api.track("event", 1, 2, null);
        api.updateCart(new ArrayList<>());
        api.trackPurchase(1.0, new ArrayList<>(), null, null);
        api.registerDeviceToken("fcm-token");
        waitForPushExecutor();
    }

    private static void setField(IterableApi api, String name, Object value) throws Exception {
        Field field = IterableApi.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(api, value);
    }

    // Lets initialize finish restoring the stored user and creating the manager right after the call's identity check.
    private static AtomicBoolean restoreStoredUserAfterIdentityCheck(UnknownUserManager manager) {
        AtomicBoolean restored = new AtomicBoolean();
        IterableApi.sharedInstance = new IterableApi(mock(IterableInAppManager.class)) {
            @Override
            boolean checkSDKInitialization() {
                boolean initialized = super.checkSDKInitialization();
                if (restored.compareAndSet(false, true)) {
                    try {
                        setField(this, "_email", TEST_EMAIL);
                        setField(this, "unknownUserManager", manager);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
                return initialized;
            }
        };
        return restored;
    }

    private void assertStoredUserCallNotCachedAsVisitor(Supplier<IterableApi> window, Consumer<IterableApi> call) throws Exception {
        UnknownUserManager manager = mock(UnknownUserManager.class);
        AtomicBoolean restored = restoreStoredUserAfterIdentityCheck(manager);

        call.accept(window.get());
        waitForPushExecutor();

        assertTrue(restored.get());
        verifyNoInteractions(manager);
        assertDroppedWithWarning();
    }

    private static void waitForPushExecutor() throws InterruptedException {
        CountDownLatch drained = new CountDownLatch(1);
        IterableExecutors.push().execute(drained::countDown);
        assertTrue(drained.await(5, TimeUnit.SECONDS));
    }

    private void assertDroppedWithWarning() {
        verifyNoInteractions(apiClient);
        SharedPreferences prefs = context.getSharedPreferences(IterableConstants.SHARED_PREFS_FILE, Context.MODE_PRIVATE);
        assertFalse(prefs.contains(IterableConstants.SHARED_PREFS_EVENT_LIST_KEY));
        assertFalse(prefs.contains(IterableConstants.SHARED_PREFS_USER_UPDATE_OBJECT_KEY));
        assertTrue(ShadowLog.getLogsForTag("IterableApi").stream().anyMatch(item -> item.type == Log.WARN && item.msg.contains(DROP_WARNING)));
    }

    @Test
    public void updateUser_duringBackgroundInit_noUser_dropsWithWarning() throws Exception {
        startBackgroundInitWindow().updateUser(new JSONObject().put("key", "value"));

        assertDroppedWithWarning();
    }

    @Test
    public void track4_duringBackgroundInit_noUser_dropsWithWarning() {
        startBackgroundInitWindow().track("event", 0, 0, null);

        assertDroppedWithWarning();
    }

    @Test
    public void registerDeviceToken_afterInitTimeout_noUser_dropsWithWarning() {
        Executor pushExecutor = mock(Executor.class);

        afterInitTimeout().registerDeviceToken(null, null, null, "push-integration", "fcm-token", new HashMap<>(), pushExecutor);

        verifyNoInteractions(pushExecutor);
        assertDroppedWithWarning();
    }

    @Test
    public void queuedDuringBackgroundInit_initTimedOutOrThrew_noUser_droppedWithWarning() throws Exception {
        IterableApi api = startBackgroundInitWindow();
        CountDownLatch replayed = new CountDownLatch(1);

        api.updateCart(new ArrayList<>());
        api.trackPurchase(1.0, new ArrayList<>(), null, null);
        api.registerDeviceToken("fcm-token");
        IterableBackgroundInitializer.queueOrExecute(replayed::countDown, "replay done");
        assertEquals(4, IterableBackgroundInitializer.getQueuedOperationCount());

        IterableBackgroundInitializer.simulateInitializationComplete();
        assertTrue(replayed.await(5, TimeUnit.SECONDS));
        waitForPushExecutor();

        assertDroppedWithWarning();
        assertEquals(3, ShadowLog.getLogsForTag("IterableApi").stream().filter(item -> item.msg.contains(DROP_WARNING)).count());
    }

    @Test
    public void updateCart_afterInitTimeout_noUser_dropsWithWarning() {
        afterInitTimeout().updateCart(new ArrayList<>());

        assertDroppedWithWarning();
    }

    @Test
    public void trackPurchase_afterInitTimeout_noUser_dropsWithWarning() {
        afterInitTimeout().trackPurchase(1.0, new ArrayList<>(), null, null);

        assertDroppedWithWarning();
    }

    @Test
    public void guard_updateUser_duringBackgroundInit_loggedIn_sendsRequest() throws Exception {
        JSONObject dataFields = new JSONObject().put("key", "value");

        loggedIn(startBackgroundInitWindow()).updateUser(dataFields);

        verify(apiClient).updateUser(dataFields, false);
    }

    @Test
    public void guard_track4_duringBackgroundInit_loggedIn_sendsRequest() throws Exception {
        loggedIn(startBackgroundInitWindow()).track("event", 1, 2, null);

        verify(apiClient).track("event", 1, 2, null);
    }

    @Test
    public void guard_registerDeviceToken_afterInitTimeout_loggedIn_sendsRequest() throws Exception {
        loggedIn(afterInitTimeout()).registerDeviceToken("fcm-token");
        waitForPushExecutor();

        verify(apiClient, times(1)).registerDeviceToken(eq(TEST_EMAIL), isNull(), isNull(), any(), eq("fcm-token"),
                isNull(), anyMap(), any(), any());
    }

    @Test
    public void guard_registerDeviceToken_afterInitTimeout_loggedInByUserIdOnly_sendsRequest() throws Exception {
        IterableApi api = afterInitTimeout();
        setField(api, "_userId", TEST_USER_ID);

        api.registerDeviceToken("fcm-token");
        waitForPushExecutor();

        verify(apiClient, times(1)).registerDeviceToken(isNull(), eq(TEST_USER_ID), isNull(), any(), eq("fcm-token"),
                isNull(), anyMap(), any(), any());
    }

    @Test
    public void guard_unknownUserActivationOff_noUser_callsAreNotCachedOrSent() throws Exception {
        IterableApi api = afterInitTimeout();
        api.config = new IterableConfig.Builder().setEnableUnknownUserActivation(false).setLogLevel(Log.WARN).build();
        UnknownUserManager manager = mock(UnknownUserManager.class);

        callAllUnknownUserSites(withUnknownUserManager(api, manager));

        verifyNoInteractions(manager);
        verifyNoInteractions(apiClient);
        assertFalse(ShadowLog.getLogsForTag("IterableApi").stream().anyMatch(item -> item.msg.contains(DROP_WARNING)));
    }

    @Test
    public void guard_unknownUserIdOnly_callsAreSentNotCached() throws Exception {
        IterableApi api = afterInitTimeout();
        setField(api, "_userIdUnknown", "unknown-user-id");
        UnknownUserManager manager = mock(UnknownUserManager.class);

        callAllUnknownUserSites(withUnknownUserManager(api, manager));

        verifyNoInteractions(manager);
        verify(apiClient).updateUser(any(), eq(false));
        verify(apiClient).track("event", 1, 2, null);
        verify(apiClient).updateCart(any());
        verify(apiClient).trackPurchase(eq(1.0), any(), isNull(), isNull());
        verify(apiClient, never()).registerDeviceToken(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    public void guard_unknownUserActivationOff_noUser_managerNotReady_dropsWithoutWarning() throws Exception {
        IterableApi api = afterInitTimeout();
        api.config = new IterableConfig.Builder().setEnableUnknownUserActivation(false).setLogLevel(Log.WARN).build();

        callAllUnknownUserSites(withUnknownUserManager(api, null));

        verifyNoInteractions(apiClient);
        assertFalse(ShadowLog.getLogsForTag("IterableApi").stream().anyMatch(item -> item.msg.contains(DROP_WARNING)));
    }

    @Test
    public void guard_unknownUserIdOnly_managerNotReady_callsAreSent() throws Exception {
        IterableApi api = afterInitTimeout();
        setField(api, "_userIdUnknown", "unknown-user-id");

        callAllUnknownUserSites(withUnknownUserManager(api, null));

        verify(apiClient).updateUser(any(), eq(false));
        verify(apiClient).track("event", 1, 2, null);
        verify(apiClient).updateCart(any());
        verify(apiClient).trackPurchase(eq(1.0), any(), isNull(), isNull());
        verify(apiClient, never()).registerDeviceToken(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    public void guard_updateCart_afterInitTimeout_loggedIn_sendsRequest() throws Exception {
        List<CommerceItem> items = new ArrayList<>();

        loggedIn(afterInitTimeout()).updateCart(items);

        verify(apiClient).updateCart(items);
    }

    @Test
    public void guard_trackPurchase_afterInitTimeout_loggedIn_sendsRequest() throws Exception {
        List<CommerceItem> items = new ArrayList<>();

        loggedIn(afterInitTimeout()).trackPurchase(1.0, items, null, null);

        verify(apiClient).trackPurchase(1.0, items, null, null);
    }

    @Test
    public void guard_afterCompletedInit_unknownUserCallsReachManager() throws Exception {
        IterableApi.initialize(context, TEST_API_KEY,
                new IterableConfig.Builder().setEnableUnknownUserActivation(true).setAutoPushRegistration(false).build());
        IterableApi api = IterableApi.sharedInstance;
        UnknownUserManager manager = mock(UnknownUserManager.class);
        setField(api, "unknownUserManager", manager);
        JSONObject dataFields = new JSONObject().put("key", "value");
        List<CommerceItem> items = new ArrayList<>();

        api.updateUser(dataFields);
        api.track("event", 0, 0, null);
        api.updateCart(items);
        api.trackPurchase(1.0, items, null, null);
        api.registerDeviceToken("fcm-token");

        verify(manager).trackUnknownUpdateUser(dataFields);
        verify(manager).trackUnknownEvent(eq("event"), any());
        verify(manager).trackUnknownUpdateCart(items);
        verify(manager).trackUnknownPurchaseEvent(1.0, items, null);
        verify(manager).trackUnknownTokenRegistration("fcm-token");
    }

    @Test
    public void updateUser_storedUserRestoredAfterIdentityCheck_notCachedAsVisitor() throws Exception {
        assertStoredUserCallNotCachedAsVisitor(this::startBackgroundInitWindow, api -> api.updateUser(new JSONObject()));
    }

    @Test
    public void track4_storedUserRestoredAfterIdentityCheck_notCachedAsVisitor() throws Exception {
        assertStoredUserCallNotCachedAsVisitor(this::startBackgroundInitWindow, api -> api.track("event", 0, 0, null));
    }

    @Test
    public void registerDeviceToken_storedUserRestoredAfterIdentityCheck_notCachedAsVisitor() throws Exception {
        assertStoredUserCallNotCachedAsVisitor(this::afterInitTimeout, api -> api.registerDeviceToken("fcm-token"));
    }

    @Test
    public void updateCart_storedUserRestoredAfterIdentityCheck_notCachedAsVisitor() throws Exception {
        assertStoredUserCallNotCachedAsVisitor(this::afterInitTimeout, api -> api.updateCart(new ArrayList<>()));
    }

    @Test
    public void trackPurchase_storedUserRestoredAfterIdentityCheck_notCachedAsVisitor() throws Exception {
        assertStoredUserCallNotCachedAsVisitor(this::afterInitTimeout, api -> api.trackPurchase(1.0, new ArrayList<>(), null, null));
    }
}
