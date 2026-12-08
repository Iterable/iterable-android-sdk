package com.iterable.iterableapi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Looper;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

public class IterableTaskStoragePreInitTest extends BaseTest {
    private static final String TRACK_PATH = "/" + IterableConstants.ENDPOINT_TRACK;

    private interface PreInitCall {
        void run(IterableApi api);
    }

    private static final PreInitCall SET_EMAIL = api -> api.setEmail("pre@init.com");
    private static final PreInitCall SET_USER_ID = api -> api.setUserId("pre-init-user");
    private static final PreInitCall NONE = api -> { };

    private MockWebServer server;
    private final List<String> paths = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                paths.add(request.getPath().split("\\?")[0]);
                return new MockResponse().setResponseCode(200).setBody("{}");
            }
        });
        IterableApi.overrideURLEndpointPath(server.url("").toString());
        resetProcess();
        IterableTaskStorage.sharedInstance(getContext()).deleteAllTasks();
        resetProcess();
    }

    @After
    public void tearDown() throws Exception {
        IterableApi.sharedInstance.apiClient.dispose();
        IterableTaskStorage storage = IterableTaskStorage.sharedInstance(getContext());
        storage.deleteAllTasks();
        resetProcess();
        server.shutdown();
    }

    @Test
    public void offlineRequestsArePersistedAndSentAfterPreInitIdentity() throws Exception {
        for (PreInitCall preInit : new PreInitCall[]{SET_EMAIL, SET_USER_ID}) {
            initAfter(preInit, true);
            IterableApi.getInstance().track("event");
            assertEquals(1, storage().getNumberOfTasks());
            assertEquals(0, trackRequests());

            enterForeground();
            assertSentOnceAndDrained();

            IterableApi.sharedInstance.apiClient.dispose();
            resetProcess();
            paths.clear();
        }
    }

    @Test
    public void tasksFromEarlierProcessAreDrainedOnceAfterPreInitSetEmail() throws Exception {
        JSONObject body = new JSONObject().put(IterableConstants.KEY_EVENT_NAME, "earlier");
        IterableApiRequest request = new IterableApiRequest("key", IterableConstants.ENDPOINT_TRACK, body,
                IterableApiRequest.POST, null, null, null);
        for (boolean offlineMode : new boolean[]{true, false}) {
            assertNotNull(IterableTaskStorage.sharedInstance(getContext())
                    .createTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, request.toJSONObject().toString()));
            resetProcess();

            initAfter(SET_EMAIL, offlineMode, false);
            assertEquals(1, storage().getNumberOfTasks());
            enterForeground();

            assertSentOnceAndDrained();

            IterableApi.sharedInstance.apiClient.dispose();
            resetProcess();
            paths.clear();
        }
    }

    @Test
    public void logoutDeletesQueuedTasksAfterPreInitSetEmail() throws Exception {
        initAfter(SET_EMAIL, true);
        IterableApi.getInstance().track("event");
        assertEquals(1, storage().getNumberOfTasks());

        IterableApi.getInstance().setEmail(null);

        assertEquals(0, storage().getNumberOfTasks());
    }

    @Test
    public void offlineModeOffSendsRequestsOnlineAfterPreInitSetEmail() throws Exception {
        initAfter(SET_EMAIL, false);
        IterableApi.getInstance().track("event");

        assertEquals(1, trackRequests());
        assertEquals(0, storage().getNumberOfTasks());
    }

    @Test
    public void offlineRequestsArePersistedWhenUserIsSetAfterInit() throws Exception {
        initAfter(NONE, true);
        IterableApi.getInstance().track("event");

        assertEquals(1, storage().getNumberOfTasks());
        assertEquals(0, trackRequests());
    }

    @Test
    public void failedDatabaseOpenWithContextIsCached() throws Exception {
        File notADirectory = File.createTempFile("iterable", null);
        notADirectory.deleteOnExit();
        Context unopenable = new ContextWrapper(getContext()) {
            @Override
            public File getDatabasePath(String name) {
                return new File(notADirectory, name);
            }
        };

        IterableTaskStorage storage = IterableTaskStorage.sharedInstance(unopenable);

        assertNull(ReflectionHelpers.getField(storage, "database"));
        assertSame(storage, IterableTaskStorage.sharedInstance(unopenable));
        resetProcess();
    }

    private void initAfter(PreInitCall preInit, boolean offlineMode) {
        initAfter(preInit, offlineMode, true);
    }

    private void initAfter(PreInitCall preInit, boolean offlineMode, boolean setUserAfterInit) {
        preInit.run(IterableApi.getInstance());
        getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_SAVED_CONFIGURATION, Context.MODE_PRIVATE)
                .edit().putBoolean(IterableConstants.SHARED_PREFS_OFFLINE_MODE_KEY, offlineMode).commit();
        IterableApi.initialize(getContext(), "key", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        if (setUserAfterInit) {
            IterableApi.getInstance().setEmail("user@x.com");
        }
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void enterForeground() {
        ReflectionHelpers.setField(IterableNetworkConnectivityManager.sharedInstance(getContext()), "isConnected", true);
        Robolectric.buildActivity(Activity.class).create().start().resume();
    }

    private void awaitTasks(long expected) throws Exception {
        for (int i = 0; i < 100 && storage().getNumberOfTasks() != expected; i++) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(50);
        }
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(expected, storage().getNumberOfTasks());
    }

    private void assertSentOnceAndDrained() throws Exception {
        awaitTasks(0);
        // Quiet period so a late duplicate send would be counted.
        for (int i = 0; i < 10; i++) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            Thread.sleep(100);
        }
        assertEquals(0, storage().getNumberOfTasks());
        assertEquals(1, trackRequests());
    }

    private IterableTaskStorage storage() {
        return IterableTaskStorage.sharedInstance(getContext());
    }

    private int trackRequests() {
        int count = 0;
        synchronized (paths) {
            for (String path : paths) {
                if (TRACK_PATH.equals(path)) {
                    count++;
                }
            }
        }
        return count;
    }

    private void resetProcess() {
        ReflectionHelpers.setStaticField(IterableTaskStorage.class, "sharedInstance", null);
        IterableBackgroundInitializer.resetBackgroundInitializationState();
        IterableActivityMonitor.getInstance().unregisterLifecycleCallbacks(getContext());
        IterableActivityMonitor.instance = new IterableActivityMonitor();
        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests();
    }
}
