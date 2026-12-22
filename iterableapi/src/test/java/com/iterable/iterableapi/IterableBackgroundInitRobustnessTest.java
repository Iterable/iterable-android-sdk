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

import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Config(sdk = 21)
@RunWith(RobolectricTestRunner.class)
public class IterableBackgroundInitRobustnessTest {

    private static final String TEST_API_KEY = "test-api-key";
    private static final String RESTORED_EMAIL = "restored@example.com";
    private static final String RESTORED_USER_ID = "restored-user";

    private Context context;
    private IterablePushRegistrationTask.Util.UtilImpl originalPushUtil;

    @Before
    public void setUp() {
        context = ApplicationProvider.getApplicationContext();
        IterableTestUtils.resetIterableApi();
        originalPushUtil = IterablePushRegistrationTask.Util.instance;
    }

    @After
    public void tearDown() {
        IterablePushRegistrationTask.Util.instance = originalPushUtil;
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

        assertNull(api.getEmail());
    }

    @Test
    public void setUserIdNull6_duringBackgroundInit_restoredUser_doesNotThrow() throws Exception {
        IterableApi api = startBackgroundInitWindow();
        setField(api, "_userId", RESTORED_USER_ID);

        api.setUserId(null, null, null, null, null, false);

        assertNull(api.getUserId());
    }

    @Test
    public void updateUser_afterInitTimeout_managerStillNull_doesNotThrow() throws Exception {
        IterableApi api = startBackgroundInitWindow();
        IterableBackgroundInitializer.simulateInitializationComplete();

        api.updateUser(new JSONObject().put("key", "value"));
    }

    @Test
    public void pushTokenArrival_duringBackgroundInit_noUser_doesNotThrow() {
        startBackgroundInitWindow();
        IterablePushRegistrationTask.Util.UtilImpl pushUtil = mock(IterablePushRegistrationTask.Util.UtilImpl.class);
        when(pushUtil.getSenderId(any(Context.class))).thenReturn("12345");
        when(pushUtil.getFirebaseToken()).thenReturn("fcm-token");
        IterablePushRegistrationTask.Util.instance = pushUtil;

        new IterablePushRegistrationTask(new IterablePushRegistrationData(null, null, null, "integration",
                IterablePushRegistrationData.PushRegistrationAction.ENABLE)).run();
    }

    @Test
    public void guard_setEmailNull5_duringBackgroundInit_noUser_returnsEarly() {
        IterableApi api = startBackgroundInitWindow();

        api.setEmail(null, null, null, null, null);

        assertNull(api.getEmail());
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
