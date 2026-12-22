package com.iterable.iterableapi;

import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.util.ArrayList;

import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@Config(sdk = 21)
@RunWith(RobolectricTestRunner.class)
public class IterableBackgroundInitRobustnessTest {

    private static final String TEST_API_KEY = "test-api-key";
    private static final String RESTORED_EMAIL = "restored@example.com";
    private static final String RESTORED_USER_ID = "restored-user";

    private Context context;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        IterableTestUtils.resetIterableApi();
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
        api.config = new IterableConfig.Builder().setEnableUnknownUserActivation(true).build();
        IterableBackgroundInitializer.simulateInitializingState();
        return api;
    }

    private IterableApi afterInitTimeout() {
        IterableApi api = startBackgroundInitWindow();
        IterableBackgroundInitializer.simulateInitializationComplete();
        return api;
    }

    private static void setField(IterableApi api, String name, Object value) throws Exception {
        Field field = IterableApi.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(api, value);
    }

    @Test
    public void updateUser_duringBackgroundInit_noUser_doesNotThrow() throws Exception {
        startBackgroundInitWindow().updateUser(new JSONObject().put("key", "value"));
    }

    @Test
    public void track4_duringBackgroundInit_noUser_doesNotThrow() {
        startBackgroundInitWindow().track("event", 0, 0, null);
    }

    @Test
    public void setEmailNull5_duringBackgroundInit_restoredUser_doesNotThrow() throws Exception {
        IterableApi api = startBackgroundInitWindow();
        setField(api, "_email", RESTORED_EMAIL);

        api.setEmail(null, null, null, null, null);
    }

    @Test
    public void setUserIdNull6_duringBackgroundInit_restoredUser_doesNotThrow() throws Exception {
        IterableApi api = startBackgroundInitWindow();
        setField(api, "_userId", RESTORED_USER_ID);

        api.setUserId(null, null, null, null, null, false);
    }

    @Test
    public void updateUser_afterInitTimeout_managerStillNull_doesNotThrow() throws Exception {
        afterInitTimeout().updateUser(new JSONObject().put("key", "value"));
    }

    @Test
    public void track4_afterInitTimeout_managerStillNull_doesNotThrow() {
        afterInitTimeout().track("event", 0, 0, null);
    }

    @Test
    public void setEmailNull5_afterInitTimeout_restoredUser_logsOutAndClearsKeychain() throws Exception {
        IterableApi api = afterInitTimeout();
        setField(api, "_email", RESTORED_EMAIL);
        api.getKeychain().saveEmail(RESTORED_EMAIL);

        api.setEmail(null, null, null, null, null);

        assertNull(api.getEmail());
        assertNull(api.getKeychain().getEmail());
    }

    @Test
    public void setUserIdNull6_afterInitTimeout_restoredUser_logsOutAndClearsKeychain() throws Exception {
        IterableApi api = afterInitTimeout();
        setField(api, "_userId", RESTORED_USER_ID);
        api.getKeychain().saveUserId(RESTORED_USER_ID);

        api.setUserId(null, null, null, null, null, false);

        assertNull(api.getUserId());
        assertNull(api.getKeychain().getUserId());
    }

    @Test
    public void registerDeviceToken_afterInitTimeout_noUser_doesNotThrow() {
        afterInitTimeout().registerDeviceToken("fcm-token");
    }

    @Test
    public void updateCart_afterInitTimeout_managerStillNull_doesNotThrow() {
        afterInitTimeout().updateCart(new ArrayList<>());
    }

    @Test
    public void trackPurchase_afterInitTimeout_managerStillNull_doesNotThrow() {
        afterInitTimeout().trackPurchase(1.0, new ArrayList<>(), null, null);
    }

    @Test
    public void setEmail5_afterInitTimeout_visitorUsageTracked_doesNotThrow() {
        afterInitTimeoutWithVisitorUsageTracked().setEmail("new@example.com", null, null, null, null);
    }

    @Test
    public void setEmail5_afterInitTimeout_visitorUsageTracked_noReplay_doesNotThrow() {
        afterInitTimeoutWithVisitorUsageTracked()
                .setEmail("new@example.com", null, new IterableIdentityResolution(false, true), null, null);
    }

    private IterableApi afterInitTimeoutWithVisitorUsageTracked() {
        IterableApi api = afterInitTimeout();
        context.getSharedPreferences(IterableConstants.SHARED_PREFS_FILE, Context.MODE_PRIVATE).edit()
                .putBoolean(IterableConstants.SHARED_PREFS_VISITOR_USAGE_TRACKED, true).commit();
        return api;
    }

    @Test
    public void guard_setEmailNull5_duringBackgroundInit_noUser_doesNotThrow() {
        startBackgroundInitWindow().setEmail(null, null, null, null, null);
    }

    @Test
    public void guard_afterCompletedInit_unknownUserCallsReachManager() throws Exception {
        IterableApi.initialize(context, TEST_API_KEY,
                new IterableConfig.Builder().setEnableUnknownUserActivation(true).setAutoPushRegistration(false).build());
        IterableApi api = IterableApi.sharedInstance;
        UnknownUserManager manager = mock(UnknownUserManager.class);
        setField(api, "unknownUserManager", manager);
        JSONObject dataFields = new JSONObject().put("key", "value");

        api.updateUser(dataFields);
        api.track("event", 0, 0, null);

        verify(manager).trackUnknownUpdateUser(dataFields);
        verify(manager).trackUnknownEvent(eq("event"), any());
    }
}
