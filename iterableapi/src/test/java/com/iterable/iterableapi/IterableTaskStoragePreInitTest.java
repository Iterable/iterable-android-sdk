package com.iterable.iterableapi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
import java.util.concurrent.atomic.AtomicInteger;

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
    private IterableAuthHandler authHandler;
    private boolean wasConnected;
    private final List<String> paths = Collections.synchronizedList(new ArrayList<>());
    private final List<String> trackBodies = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger failingTrackResponses = new AtomicInteger();
    private volatile Runnable onTrackRequest;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath().split("\\?")[0];
                paths.add(path);
                if (TRACK_PATH.equals(path)) {
                    trackBodies.add(request.getBody().readUtf8());
                    Runnable hook = onTrackRequest;
                    if (hook != null) {
                        hook.run();
                    }
                    if (failingTrackResponses.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                        return new MockResponse().setResponseCode(500).setBody("{}");
                    }
                }
                return new MockResponse().setResponseCode(200).setBody("{}");
            }
        });
        IterableApi.overrideURLEndpointPath(server.url("").toString());
        wasConnected = ReflectionHelpers.getField(IterableNetworkConnectivityManager.sharedInstance(getContext()), "isConnected");
        resetProcess();
        IterableTaskStorage.sharedInstance(getContext()).deleteAllTasks();
        resetProcess();
    }

    @After
    public void tearDown() throws Exception {
        IterableApi.sharedInstance.apiClient.dispose();
        IterableApi.sharedInstance.getAuthManager().reset();
        IterableTaskStorage storage = IterableTaskStorage.sharedInstance(getContext());
        storage.deleteAllTasks();
        resetProcess();
        ReflectionHelpers.setField(IterableNetworkConnectivityManager.sharedInstance(getContext()), "isConnected", wasConnected);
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
    public void offlineRequestFailingWithServerErrorIsKeptAndRetriedAfterPreInitIdentity() throws Exception {
        for (PreInitCall preInit : new PreInitCall[]{SET_EMAIL, SET_USER_ID}) {
            failingTrackResponses.set(1);
            initAfter(preInit, true);
            IterableApi.getInstance().track("event");
            // Deliver onTaskCreated now; run during the wait, its runNow() would replace the 60 s retry.
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(1, storage().getNumberOfTasks());

            enterForeground();
            awaitTrackRequests(1);
            awaitTaskReleased();
            quietPeriod();
            assertEquals(1, trackRequests());
            assertEquals(1, storage().getNumberOfTasks());

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61));
            awaitTasks(0);
            quietPeriod();
            assertEquals(2, trackRequests());

            IterableApi.sharedInstance.apiClient.dispose();
            resetProcess();
            paths.clear();
        }
    }

    @Test
    public void claimedTaskWipedWhileItsRequestFailsDoesNotKeepItsId() throws Exception {
        initAfter(SET_EMAIL, true);
        IterableApi.getInstance().track("event");
        shadowOf(Looper.getMainLooper()).idle();
        String id = storage().getNextScheduledTask().id;
        failingTrackResponses.set(1);
        onTrackRequest = () -> storage().deleteAllTasks();

        enterForeground();
        awaitTrackRequests(1);
        for (int i = 0; i < 100 && storage().isCreatedInThisProcess(id); i++) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(50);
        }

        assertEquals(0, storage().getNumberOfTasks());
        assertFalse(storage().isCreatedInThisProcess(id));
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
    public void jwtAppSendsRequestQueuedInThisProcessBeforeUpdateEmail() throws Exception {
        authHandler = jwtAuthHandler();

        initAfter(NONE, true, false);
        IterableApi.getInstance().setEmail("old@x.com");
        IterableApi.getInstance().track("event");
        IterableApi.getInstance().updateEmail("new@x.com");
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("new@x.com", IterableApi.getInstance().getEmail());
        enterForeground();
        assertSentOnceAndDrained();
    }

    @Test
    public void jwtAppSendsUnknownUserRequestQueuedInThisProcessAfterSetUserId() throws Exception {
        authHandler = jwtAuthHandler();

        initAfter(NONE, true, false);
        ReflectionHelpers.setField(IterableApi.getInstance(), "_userIdUnknown", "unknown-1");
        IterableApi.getInstance().track("event");
        ReflectionHelpers.setField(IterableApi.getInstance(), "_userId", "known-1");
        ReflectionHelpers.setField(IterableApi.getInstance(), "_userIdUnknown", null);
        enterForeground();
        assertSentOnceAndDrained();
    }

    @Test
    public void jwtAppDeletesUnsentRequestsFromEarlierProcessQueuedForADifferentUser() throws Exception {
        authHandler = jwtAuthHandler();
        IterableTaskStorage earlier = IterableTaskStorage.sharedInstance(getContext());
        assertNotNull(earlier.createTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, trackRequest("other@x.com")));
        assertNotNull(earlier.createTask(IterableConstants.ENDPOINT_TRACK, IterableTaskType.API, trackRequest("user@x.com")));
        resetProcess();

        initAfter(NONE, true, false);
        ReflectionHelpers.setField(IterableApi.getInstance(), "_email", "user@x.com");
        enterForeground();

        assertSentOnceAndDrained();
        assertEquals("user@x.com", new JSONObject(trackBodies.get(0)).getString(IterableConstants.KEY_EMAIL));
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
        IterableApi.initialize(getContext(), "key", new IterableConfig.Builder().setAutoPushRegistration(false)
                .setAuthHandler(authHandler).build());
        if (setUserAfterInit) {
            IterableApi.getInstance().setEmail("user@x.com");
        }
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static IterableAuthHandler jwtAuthHandler() {
        return new IterableAuthHandler() {
            @Override
            public String onAuthTokenRequested() {
                return "jwt";
            }

            @Override
            public void onTokenRegistrationSuccessful(String authToken) {
            }

            @Override
            public void onAuthFailure(AuthFailure authFailure) {
            }
        };
    }

    private static String trackRequest(String email) throws Exception {
        JSONObject body = new JSONObject().put(IterableConstants.KEY_EMAIL, email).put(IterableConstants.KEY_EVENT_NAME, "earlier");
        return new IterableApiRequest("key", IterableConstants.ENDPOINT_TRACK, body,
                IterableApiRequest.POST, null, null, null).toJSONObject().toString();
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

    // The runner unclaims a kept row when it handles the response, then schedules the retry.
    private void awaitTaskReleased() throws Exception {
        for (int i = 0; i < 100 && storage().getNextScheduledTask() == null; i++) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(50);
        }
        assertNotNull(storage().getNextScheduledTask());
    }

    private void awaitTrackRequests(int expected) throws Exception {
        for (int i = 0; i < 100 && trackRequests() < expected; i++) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(50);
        }
        assertEquals(expected, trackRequests());
    }

    // About 1 s of clock: long enough for a late duplicate send or response, short of the 60 s task retry.
    private void quietPeriod() throws Exception {
        for (int i = 0; i < 10; i++) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            Thread.sleep(100);
        }
    }

    private void assertSentOnceAndDrained() throws Exception {
        awaitTasks(0);
        quietPeriod();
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
