package com.iterable.iterableapi;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.robolectric.Shadows.shadowOf;

public class IterablePushOpenTrackingTest extends BaseTest {

    private static final String EMAIL = "user@example.com";
    private static final String FUTURE_JWT = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyLCJleHAiOjQwNzA5MDg4MDB9.nyNoTjTq05Xm78tHk52i_h4Tj3KrK8Qcyb039ZyIq4o";
    private static final String EXPIRED_JWT = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyLCJleHAiOjE1MTYyNDkwMjJ9.6Yc3QcBGwCdV1sdKmgOtw4D69P_HUoVqEW3YMuEgH8c";
    private static final String HTTPS_URL = "https://www.example.com/deal/1";
    private static final String[] PUSH_TYPES = {"a_noAction", "b_openApp", "c_openAppHandler", "d1_https", "d2_customScheme"};

    private MockWebServer server;
    private final List<String> opens = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger handlerCalls = new AtomicInteger();
    private final AtomicInteger foregrounds = new AtomicInteger();
    private volatile boolean jwtRequired;
    private volatile boolean strictJwtUsers;
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final IterableActivityMonitor.AppStateCallback foregroundCounter = new IterableActivityMonitor.AppStateCallback() {
        @Override
        public void onSwitchToForeground() {
            foregrounds.incrementAndGet();
        }

        @Override
        public void onSwitchToBackground() { }
    };

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if (strictJwtUsers) {
                    return strictJwtUserResponse(request);
                }
                if (request.getPath() == null || !request.getPath().startsWith("/" + IterableConstants.ENDPOINT_TRACK_PUSH_OPEN)) {
                    return new MockResponse().setResponseCode(200).setBody("{}");
                }
                String key = request.getHeader(IterableConstants.HEADER_API_KEY);
                int code;
                String entry;
                try {
                    JSONObject body = new JSONObject(request.getBody().readUtf8());
                    boolean hasUser = body.has(IterableConstants.KEY_EMAIL) || body.has(IterableConstants.KEY_USER_ID);
                    String jwt = request.getHeader(IterableConstants.HEADER_SDK_AUTHORIZATION);
                    boolean noJwt = jwtRequired && (jwt == null || jwt.endsWith(EXPIRED_JWT));
                    code = key == null || key.isEmpty() || "null".equals(key) || noJwt ? 401 : hasUser ? 200 : 400;
                    entry = body.optString(IterableConstants.KEY_MESSAGE_ID) + ":" + code + ":" + body.optString(IterableConstants.KEY_USER_ID);
                } catch (Exception e) {
                    code = 500;
                    entry = "bad:500:";
                }
                opens.add(entry);
                return new MockResponse().setResponseCode(code).setBody("{}");
            }
        });
        server.start();
    }

    @After
    public void tearDown() throws Exception {
        try {
            cancelAuthRefresh();
        } finally {
            IterableBackgroundInitializer.resetBackgroundInitializationState();
            server.shutdown();
        }
    }

    @Test
    public void testOneOpenPerTapForEveryPushTypeAndInitOrder() throws Exception {
        List<String> failures = new ArrayList<>();
        for (boolean lateInit : new boolean[]{true, false}) {
            for (boolean storedUser : new boolean[]{true, false}) {
                for (String type : PUSH_TYPES) {
                    String cell = (lateInit ? "late" : "early") + "/" + (storedUser ? "storedUser" : "noUser") + "/" + type;
                    previousSession(storedUser);
                    freshProcess();
                    if (type.equals("d1_https")) {
                        registerDeepLinkActivity();
                    }
                    if (!lateInit) {
                        IterableApi.initialize(getContext(), "apiKey", appConfig(type));
                    }
                    tap(type, "msg-" + type);
                    Intent startedAtTap = shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
                    if (lateInit) {
                        IterableApi.initialize(getContext(), "apiKey", appConfig(type));
                    }
                    awaitOpens(storedUser ? 1 : 0);
                    int sentBeforeLogin = opens.size();
                    IterableApi.getInstance().setEmail(EMAIL);
                    foreground(3);
                    IterableApi.initialize(getContext(), "apiKey", appConfig(type));
                    awaitOpens(1);

                    String actual = "opens=" + opens + " handlerCalls=" + handlerCalls.get()
                            + " pending=" + IterablePushNotificationUtil.hasPendingAction();
                    int expectedHandlerCalls = type.equals("c_openAppHandler") || type.equals("d2_customScheme") ? 1 : 0;
                    String expected = "opens=[msg-" + type + ":200:] handlerCalls=" + expectedHandlerCalls + " pending=false";
                    if (!expected.equals(actual) || foregrounds.get() != 3 || sentBeforeLogin != (storedUser ? 1 : 0)) {
                        failures.add(cell + " expected " + expected + " got " + actual + " foregrounds=" + foregrounds.get()
                                + " sentBeforeLogin=" + sentBeforeLogin);
                    }
                    if (type.equals("d1_https") && (startedAtTap == null || !Intent.ACTION_VIEW.equals(startedAtTap.getAction()))) {
                        failures.add(cell + " deep link did not open at the tap: " + startedAtTap);
                    }
                }
            }
        }
        assertEquals(String.join("\n", failures), 0, failures.size());
    }

    @Test
    public void testTwoTapsBeforeInitSendOneOpenPerTap() throws Exception {
        String[][] cases = {
                {"msg-1", "msg-2", "[msg-1:200:, msg-2:200:]", "2"},
                {"msg-1", "msg-1", "[msg-1:200:, msg-1:200:]", "2"},
                {"", "", "[:200:, :200:]", "2"},
                {null, "msg-2", "[msg-2:200:]", "1"},
        };
        for (boolean storedUser : new boolean[]{true, false}) {
            for (String[] c : cases) {
                previousSession(storedUser);
                freshProcess();
                tap("a_noAction", c[0]);
                tap("a_noAction", c[1]);
                IterableApi.initialize(getContext(), "apiKey", appConfig("a_noAction"));
                IterableApi.getInstance().setEmail(EMAIL);
                foreground(1);
                awaitOpens(Integer.parseInt(c[3]));
                assertEquals("storedUser=" + storedUser + " taps=" + c[0] + "," + c[1], c[2], opens.toString());
            }
        }
    }

    @Test
    public void testInitDuringAnUnhandledTapDispatchStillReplaysTheAction() throws Exception {
        previousSession(true);
        freshProcess();
        Context initDuringDispatch = new ContextWrapper(getContext()) {
            @Override
            public PackageManager getPackageManager() {
                IterableApi.sharedInstance._apiKey = "apiKey";
                return super.getPackageManager();
            }
        };
        IterablePushNotificationUtil.handlePushAction(initDuringDispatch, pushIntent("d1_https", "msg-1"));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false)
                .setUrlHandler((uri, context) -> handlerCalls.incrementAndGet() > 0).build());
        awaitOpens(1);
        assertEquals("opens=[msg-1:200:] handlerCalls=1", "opens=" + opens + " handlerCalls=" + handlerCalls.get());
    }

    @Test
    public void testOpensFlushedAtInitUseTheSavedOfflineMode() throws Exception {
        previousSession(true);
        freshProcess();
        getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_SAVED_CONFIGURATION, Context.MODE_PRIVATE)
                .edit().putBoolean(IterableConstants.SHARED_PREFS_OFFLINE_MODE_KEY, true).commit();
        IterableApiClient apiClient = spy(IterableApi.sharedInstance.apiClient);
        IterableApi.sharedInstance.apiClient = apiClient;
        Field requestProcessor = IterableApiClient.class.getDeclaredField("requestProcessor");
        requestProcessor.setAccessible(true);
        List<String> processors = new ArrayList<>();
        doAnswer(invocation -> processors.add(invocation.getArgument(2) + "="
                + (requestProcessor.get(apiClient) instanceof OfflineRequestProcessor ? "offline" : "online")))
                .when(apiClient).trackPushOpen(anyInt(), anyInt(), anyString(), anyBoolean(), any());
        registerDeepLinkActivity();
        tap("d1_https", "msg-held");
        tap("a_noAction", "msg-pending");
        try {
            IterableApi.initialize(getContext(), "apiKey", appConfig("a_noAction"));
            assertEquals("[msg-held=offline, msg-pending=offline]", processors.toString());
        } finally {
            apiClient.dispose();
        }
    }

    @Test
    public void testHeldOpensAreCappedEvictingTheOldest() throws Exception {
        previousSession(false);
        freshProcess();
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            tap("a_noAction", "msg-" + i);
            if (i > 1) {
                expected.add("msg-" + i + ":200:user-1");
            }
        }
        IterableApi.initialize(getContext(), "apiKey", appConfig("a_noAction"));
        IterableApi.getInstance().setUserId("user-1");
        awaitOpens(expected.size());
        assertEquals(expected.toString(), opens.toString());
        assertFlushLogged("10 sent, 1 dropped over the limit of 10, 0 dropped after 24 hours");
    }

    @Test
    public void testHeldOpenExpiresAfter24Hours() throws Exception {
        previousSession(true);
        freshProcess();
        long tapTime = System.currentTimeMillis();
        doReturn(tapTime).when(getIterableUtilSpy()).currentTimeMillis();
        tap("a_noAction", "msg-old");
        doReturn(tapTime + TimeUnit.HOURS.toMillis(24) + 1).when(getIterableUtilSpy()).currentTimeMillis();
        tap("a_noAction", "msg-new");
        IterableApi.initialize(getContext(), "apiKey", appConfig("a_noAction"));
        foreground(1);
        awaitOpens(1);
        assertEquals("[msg-new:200:]", opens.toString());
        assertFlushLogged("1 sent, 0 dropped over the limit of 10, 1 dropped after 24 hours");
    }

    @Test
    public void testHeldOpenThatThrowsDoesNotDropTheOthers() throws Exception {
        previousSession(false);
        freshProcess();
        tap("a_noAction", "msg-1");
        tap("a_noAction", "msg-2");
        IterableApi.initialize(getContext(), "apiKey", appConfig("a_noAction"));
        IterableApiClient apiClient = spy(IterableApi.sharedInstance.apiClient);
        IterableApi.sharedInstance.apiClient = apiClient;
        doThrow(new IllegalStateException("boom")).doCallRealMethod()
                .when(apiClient).trackPushOpen(anyInt(), anyInt(), anyString(), anyBoolean(), any());
        IterableApi.getInstance().setEmail(EMAIL);
        awaitOpens(1);
        assertEquals("[msg-2:200:]", opens.toString());
    }

    @Test
    public void testLogoutDuringFlushHoldsTheRemainingOpens() throws Exception {
        previousSession(false);
        freshProcess();
        tap("a_noAction", "msg-1");
        tap("a_noAction", "msg-2");
        IterableApi.initialize(getContext(), "apiKey", appConfig("a_noAction"));
        IterableApiClient apiClient = spy(IterableApi.sharedInstance.apiClient);
        IterableApi.sharedInstance.apiClient = apiClient;
        doAnswer(invocation -> {
            invocation.callRealMethod();
            IterableApi.getInstance().setEmail(null);
            return null;
        }).doCallRealMethod().when(apiClient).trackPushOpen(anyInt(), anyInt(), anyString(), anyBoolean(), any());
        IterableApi.getInstance().setEmail(EMAIL);
        awaitOpens(1);
        assertEquals("[msg-1:200:]", opens.toString());
        IterableApi.getInstance().setEmail(EMAIL);
        awaitOpens(2);
        assertEquals("[msg-1:200:, msg-2:200:]", opens.toString());
    }

    @Test
    public void testOpensRequeuedAfterALogoutMidFlushKeepTheCap() throws Exception {
        previousSession(false);
        freshProcess();
        tap("a_noAction", "msg-1");
        tap("a_noAction", "msg-2");
        IterableApi.initialize(getContext(), "apiKey", appConfig("a_noAction"));
        IterableApiClient apiClient = spy(IterableApi.sharedInstance.apiClient);
        IterableApi.sharedInstance.apiClient = apiClient;
        doAnswer(invocation -> {
            invocation.callRealMethod();
            IterableApi.getInstance().setEmail(null);
            for (int i = 2; i <= 11; i++) {
                IterablePushNotificationUtil.handlePushAction(getContext(), pushIntent("a_noAction", "msg-" + i));
            }
            return null;
        }).doCallRealMethod().when(apiClient).trackPushOpen(anyInt(), anyInt(), anyString(), anyBoolean(), any());
        IterableApi.getInstance().setEmail(EMAIL);
        awaitOpens(1);
        assertEquals("[msg-1:200:]", opens.toString());
        ShadowLog.clear();
        IterableApi.getInstance().setEmail(EMAIL);
        awaitOpens(11);
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= 11; i++) {
            expected.add("msg-" + i + ":200:");
        }
        assertEquals(expected.toString(), opens.toString());
        assertFlushLogged("10 sent, 1 dropped over the limit of 10, 0 dropped after 24 hours");
    }

    @Test
    public void testJwtAppHoldsOpensUntilTheTokenArrives() throws Exception {
        for (String trigger : new String[]{"foreground", "tap", "initialize"}) {
            previousSession(false);
            freshProcess();
            jwtRequired = true;
            CountDownLatch tokenReady = new CountDownLatch(1);
            IterableConfig config = jwtConfig(tokenReady, false);
            try {
                if (!trigger.equals("tap")) {
                    tap("a_noAction", "msg-jwt");
                }
                IterableApi.initialize(getContext(), "apiKey", config);
                IterableApi.getInstance().setEmail(EMAIL);
                if (trigger.equals("tap")) {
                    tap("a_noAction", "msg-jwt");
                }
                if (trigger.equals("initialize")) {
                    IterableApi.initialize(getContext(), "apiKey", config);
                } else {
                    foreground(1);
                }
                assertEquals(trigger + " before the token", "[]", opens.toString());
            } finally {
                tokenReady.countDown();
            }
            awaitOpens(1);
            assertEquals(trigger + " after the token", "[msg-jwt:200:]", opens.toString());
        }
    }

    @Test
    public void testJwtAppHoldsOpensWhileTheRestoredTokenIsExpired() throws Exception {
        previousSession(true);
        IterableApi.getInstance().getKeychain().saveAuthToken(EXPIRED_JWT);
        freshProcess();
        jwtRequired = true;
        CountDownLatch refreshedToken = new CountDownLatch(1);
        try {
            IterableApi.initialize(getContext(), "apiKey", jwtConfig(refreshedToken, false));
            tap("a_noAction", "msg-expired");
            assertEquals("[]", opens.toString());
            IterableApi.getInstance().setAuthToken(FUTURE_JWT);
            awaitOpens(1);
            assertEquals("[msg-expired:200:]", opens.toString());
        } finally {
            refreshedToken.countDown();
        }
    }

    @Test
    public void testJwtUnknownToKnownHeldOpenIsDroppedBeforeTheMerge() throws Exception {
        previousSession(false);
        freshProcess();
        jwtRequired = true;
        CountDownLatch unknownUserToken = new CountDownLatch(1);
        try {
            IterableApi.initialize(getContext(), "apiKey", jwtConfig(unknownUserToken, true));
            IterableApi.getInstance().setVisitorUsageTracked(true);
            IterableApi.getInstance().setUnknownUser("anon-1");
            tap("a_noAction", "msg-merge");
            assertEquals("[]", opens.toString());
            IterableApi.getInstance().setUserId("known-1", FUTURE_JWT);
            awaitOpens(0);
            assertFlushLogged("0 sent, 0 dropped over the limit of 10, 0 dropped after 24 hours, 1 dropped for a JWT mismatch");
        } finally {
            unknownUserToken.countDown();
        }
    }

    @Test
    public void testJwtUnknownToKnownHeldOpenDoesNotBlockTheOfflineQueue() throws Exception {
        previousSession(false);
        IterableTaskStorage.sharedInstance(getContext()).deleteAllTasks();
        freshProcess();
        strictJwtUsers = true;
        IterableNetworkConnectivityManager connectivity = IterableNetworkConnectivityManager.sharedInstance(getContext());
        boolean wasConnected = ReflectionHelpers.getField(connectivity, "isConnected");
        ReflectionHelpers.setField(connectivity, "isConnected", true);
        ActivityController<Activity> activity = Robolectric.buildActivity(Activity.class);
        CountDownLatch unknownUserToken = new CountDownLatch(1);
        try {
            IterableApi.initialize(getContext(), "apiKey", jwtConfig(unknownUserToken, true));
            activity.create().start().resume();
            IterableApi.getInstance().setVisitorUsageTracked(true);
            IterableApi.getInstance().setUnknownUser("anon-1");
            tap("a_noAction", "msg-merge");
            IterableApi.getInstance().setUserId("known-1", jwtFor("known-1"));
            unknownUserToken.countDown();
            IterableApi.getInstance().track("later");
            String later = "events/track(later):200:known-1";
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(8);
            while (!requests.contains(later) && System.currentTimeMillis() < deadline) {
                ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
                Thread.sleep(50);
            }
            assertTrue("later track not sent: " + requests + " authState=" + IterableApi.getInstance().getAuthManager().getAuthState()
                    + " storedTasks=" + IterableTaskStorage.sharedInstance(getContext()).getAllTaskIds().size(), requests.contains(later));
            for (String request : requests) {
                assertTrue("open sent: " + requests, !request.startsWith(IterableConstants.ENDPOINT_TRACK_PUSH_OPEN));
            }
            assertEquals(0, IterableTaskStorage.sharedInstance(getContext()).getAllTaskIds().size());
        } finally {
            unknownUserToken.countDown();
            IterableApi.getInstance().apiClient.dispose();
            IterableTaskStorage.sharedInstance(getContext()).deleteAllTasks();
            ReflectionHelpers.setField(connectivity, "isConnected", wasConnected);
            activity.pause().stop().destroy();
        }
    }

    @Test
    public void testUnknownUserOpenIsSentOnceUnderTheUnknownUserId() throws Exception {
        boolean[][] cases = {{false, false}, {true, false}, {true, true}};
        for (boolean[] c : cases) {
            boolean unknownIdOnly = c[0];
            boolean jwt = c[1];
            previousSession(false);
            if (unknownIdOnly) {
                IterableApi.getInstance().getKeychain().saveUserIdUnknown("anon-123");
            }
            if (jwt) {
                IterableApi.getInstance().getKeychain().saveAuthToken(FUTURE_JWT);
            }
            freshProcess();
            jwtRequired = jwt;
            tap("a_noAction", "msg-uua");
            CountDownLatch tokenReady = new CountDownLatch(1);
            IterableConfig config = jwt ? jwtConfig(tokenReady, true) : new IterableConfig.Builder()
                    .setAutoPushRegistration(false)
                    .setEnableUnknownUserActivation(true)
                    .build();
            try {
                IterableApi.initialize(getContext(), "apiKey", config);
                if (!unknownIdOnly) {
                    IterableApi.getInstance().setUnknownUser("anon-123");
                }
                foreground(2);
                awaitOpens(1);
            } finally {
                tokenReady.countDown();
            }
            assertEquals("unknownIdOnly=" + unknownIdOnly + " jwt=" + jwt, "[msg-uua:200:anon-123]", opens.toString());
        }
    }

    @Test
    public void testLateBackgroundInitOpensDeepLinkAtTapAndSendsOneOpen() throws Exception {
        previousSession(true);
        freshProcess();
        registerDeepLinkActivity();
        tap("d1_https", "msg-bg");
        Intent startedAtTap = shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
        assertEquals(Intent.ACTION_VIEW, startedAtTap.getAction());
        assertEquals("[]", opens.toString());

        CountDownLatch latch = new CountDownLatch(1);
        IterableApi.initializeInBackground(getContext(), "apiKey", appConfig("d1_https"), latch::countDown);
        for (int i = 0; i < 100 && latch.getCount() > 0; i++) {
            Thread.sleep(50);
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
        }
        assertEquals(0, latch.getCount());
        foreground(2);
        awaitOpens(1);
        assertEquals("[msg-bg:200:]", opens.toString());
    }

    private void previousSession(boolean storedUser) throws Exception {
        freshProcess();
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail(storedUser ? EMAIL : null);
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
    }

    private void freshProcess() throws Exception {
        cancelAuthRefresh();
        IterableActivityMonitor.getInstance().unregisterLifecycleCallbacks(getContext());
        IterableActivityMonitor.instance = new IterableActivityMonitor();
        IterableActivityMonitor.instance.addCallback(foregroundCounter);
        IterablePushNotificationUtil.clearPendingAction();
        IterableBackgroundInitializer.resetBackgroundInitializationState();
        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests();
        IterableApi.overrideURLEndpointPath(server.url("").toString());
        shadowOf(RuntimeEnvironment.getApplication()).clearNextStartedActivities();
        opens.clear();
        jwtRequired = false;
        strictJwtUsers = false;
        requests.clear();
        ShadowLog.clear();
        handlerCalls.set(0);
        foregrounds.set(0);
    }

    private void cancelAuthRefresh() throws Exception {
        IterableAuthManager authManager = IterableApi.sharedInstance.getAuthManager();
        drainAuthJobs(authManager);
        authManager.reset();
        drainAuthJobs(authManager);
        assertNull("auth refresh still scheduled: " + authManager.scheduledRefreshReason, authManager.scheduledRefreshTask);
    }

    private static void drainAuthJobs(IterableAuthManager authManager) throws Exception {
        Field executorField = IterableAuthManager.class.getDeclaredField("executor");
        executorField.setAccessible(true);
        Field pendingAuth = IterableAuthManager.class.getDeclaredField("pendingAuth");
        pendingAuth.setAccessible(true);
        ExecutorService executor = (ExecutorService) executorField.get(authManager);
        for (int i = 0; i < 10; i++) {
            executor.submit(() -> { }).get(10, TimeUnit.SECONDS);
            if (!pendingAuth.getBoolean(authManager)) {
                return;
            }
        }
    }

    private void registerDeepLinkActivity() {
        Context context = getContext();
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(HTTPS_URL));
        if (context.getPackageManager().queryIntentActivities(view, 0).isEmpty()) {
            ResolveInfo info = new ResolveInfo();
            info.activityInfo = new ActivityInfo();
            info.activityInfo.packageName = context.getPackageName();
            info.activityInfo.name = "DeepLinkActivity";
            shadowOf(context.getPackageManager()).addResolveInfoForIntent(view, info);
        }
    }

    private void assertFlushLogged(String counts) {
        boolean logged = false;
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag("IterablePushNotificationUtil")) {
            logged |= item.msg.contains("Flushed held push opens: " + counts);
        }
        assertTrue("no flush log with " + counts + " in " + ShadowLog.getLogsForTag("IterablePushNotificationUtil"), logged);
    }

    private IterableConfig appConfig(String type) {
        IterableConfig.Builder builder = new IterableConfig.Builder().setAutoPushRegistration(false).setLogLevel(Log.DEBUG);
        if (type.equals("c_openAppHandler")) {
            builder.setCustomActionHandler((action, context) -> handlerCalls.incrementAndGet() > 0);
        } else if (type.equals("d2_customScheme")) {
            builder.setAllowedProtocols(new String[]{"tcapp"});
            builder.setUrlHandler((uri, context) -> handlerCalls.incrementAndGet() > 0);
        }
        return builder.build();
    }

    private IterableConfig jwtConfig(CountDownLatch tokenReady, boolean unknownUsers) {
        return new IterableConfig.Builder()
                .setAutoPushRegistration(false)
                .setEnableUnknownUserActivation(unknownUsers)
                .setLogLevel(Log.DEBUG)
                .setAuthHandler(new IterableAuthHandler() {
                    @Override
                    public String onAuthTokenRequested() {
                        try {
                            tokenReady.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) { }
                        return strictJwtUsers ? jwtFor(IterableApi.getInstance().getUserId()) : FUTURE_JWT;
                    }

                    @Override
                    public void onTokenRegistrationSuccessful(String authToken) { }

                    @Override
                    public void onAuthFailure(AuthFailure authFailure) { }
                })
                .build();
    }

    private static String jwtFor(String sub) {
        String payload = "{\"sub\":\"" + sub + "\",\"exp\":4070908800}";
        return "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9."
                + Base64.encodeToString(payload.getBytes(), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING) + ".sig";
    }

    // Like the server, rejects an event whose user isn't the JWT's sub (JwtUserIdentifiersMismatched).
    private MockResponse strictJwtUserResponse(RecordedRequest request) {
        String path = request.getPath().substring(1);
        if (path.startsWith(IterableConstants.ENDPOINT_GET_REMOTE_CONFIGURATION)) {
            return new MockResponse().setResponseCode(200).setBody("{\"offlineMode\":true,\"autoRetry\":true}");
        }
        String user = "";
        String name = "";
        String sub = "none";
        try {
            if ("POST".equals(request.getMethod())) {
                JSONObject body = new JSONObject(request.getBody().readUtf8());
                user = body.optString(IterableConstants.KEY_USER_ID);
                name = body.optString(IterableConstants.KEY_EVENT_NAME, body.optString(IterableConstants.KEY_MESSAGE_ID));
            }
            String auth = request.getHeader(IterableConstants.HEADER_SDK_AUTHORIZATION);
            if (auth != null) {
                String jwt = auth.substring(auth.lastIndexOf(' ') + 1);
                sub = new JSONObject(new String(Base64.decode(jwt.split("\\.")[1], Base64.URL_SAFE))).optString("sub");
            }
        } catch (Exception e) {
            user = "bad";
        }
        int code = path.startsWith("events/") && !user.equals(sub) ? 401 : 200;
        requests.add(path + "(" + name + "):" + code + ":" + user);
        return new MockResponse().setResponseCode(code)
                .setBody(code == 401 ? "{\"code\":\"JwtUserIdentifiersMismatched\"}" : "{}");
    }

    private void tap(String type, String messageId) throws Exception {
        IterablePushNotificationUtil.handlePushAction(getContext(), pushIntent(type, messageId));
        ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
    }

    private Intent pushIntent(String type, String messageId) throws Exception {
        JSONObject itbl = new JSONObject()
                .put("campaignId", 111)
                .put("templateId", 222)
                .put("isGhostPush", false);
        if (messageId != null && !messageId.isEmpty()) {
            itbl.put("messageId", messageId);
        }
        if (type.startsWith("b") || type.startsWith("c")) {
            itbl.put("defaultAction", new JSONObject().put("type", "openApp"));
        } else if (type.equals("d1_https")) {
            itbl.put("defaultAction", new JSONObject().put("type", "openUrl").put("data", HTTPS_URL));
        } else if (type.equals("d2_customScheme")) {
            itbl.put("defaultAction", new JSONObject().put("type", "openUrl").put("data", "tcapp://deal/1"));
        }
        Intent intent = new Intent(IterableConstants.ACTION_PUSH_ACTION);
        intent.putExtra(IterableConstants.ITERABLE_DATA_ACTION_IDENTIFIER, IterableConstants.ITERABLE_ACTION_DEFAULT);
        intent.putExtra(IterableConstants.ITERABLE_DATA_KEY, messageId == null ? "not-json" : itbl.toString());
        return intent;
    }

    // Held opens are sent by whichever SDK thread identifies the user first, not always the test thread.
    private void awaitOpens(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5);
        while (opens.size() < count && System.currentTimeMillis() < deadline) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
            Thread.sleep(50);
        }
        for (int quiet = 0; quiet < 6; quiet++) {
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
            Thread.sleep(50);
        }
        assertEquals("open count: " + opens, count, opens.size());
    }

    private void foreground(int times) {
        for (int i = 0; i < times; i++) {
            ActivityController<Activity> activity = Robolectric.buildActivity(Activity.class).create().start().resume();
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
            activity.pause().stop().destroy();
            Robolectric.flushForegroundThreadScheduler();
        }
    }
}
