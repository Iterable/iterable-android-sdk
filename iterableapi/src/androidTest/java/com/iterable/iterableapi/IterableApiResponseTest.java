package com.iterable.iterableapi;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.MediumTest;

import org.hamcrest.CoreMatchers;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.QueueDispatcher;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

import static com.iterable.iterableapi.IterableTestUtils.createIterableApi;
import static com.iterable.iterableapi.IterableTestUtils.initIterableApi;
import static junit.framework.Assert.assertEquals;
import static junit.framework.Assert.assertNotNull;
import static junit.framework.Assert.assertNull;
import static junit.framework.Assert.fail;
import static org.junit.Assert.assertThat;
import static org.mockito.Mockito.mock;

@RunWith(AndroidJUnit4.class)
@MediumTest
public class IterableApiResponseTest {

    private static final String NO_STUB_REASON = "No stub queued for this request";

    private MockWebServer server;
    private ExecutorService requestExecutor;
    private Handler mainHandler;
    private IterableRequestDispatcher requestDispatcher;

    @Before
    public void setUp() throws IOException {
        server = new MockWebServer();
        QueueDispatcher queueDispatcher = new QueueDispatcher();
        queueDispatcher.setFailFast(new MockResponse().setResponseCode(404)
                .setBody("{\"msg\":\"" + NO_STUB_REASON + "\"}"));
        server.setDispatcher(queueDispatcher);
        server.start();
        IterableApi.overrideURLEndpointPath(server.url("").toString());
        createIterableApi();

        requestExecutor = Executors.newSingleThreadExecutor();
        mainHandler = new Handler(Looper.getMainLooper());
        requestDispatcher = new IterableRequestDispatcher(
                requestExecutor,
                requestExecutor,
                mainHandler::post,
                mainHandler::postDelayed
        );
    }

    @After
    public void tearDown() throws Exception {
        // Stop the request thread before the auth reset: a request still in flight can schedule an auth refresh after it.
        requestExecutor.shutdownNow();
        requestExecutor.awaitTermination(5, TimeUnit.SECONDS);
        mainHandler.removeCallbacksAndMessages(null);
        IterableApi.sharedInstance.getAuthManager().reset();
        IterableKeychain keychain = IterableApi.sharedInstance.getKeychain();
        keychain.saveEmail(null);
        keychain.saveAuthToken(null);
        server.shutdown();
        server = null;
    }

    private void stubAnyRequestReturningStatusCode(int statusCode, JSONObject data) {
        String body = null;
        if (data != null)
            body = data.toString();
        stubAnyRequestReturningStatusCode(statusCode, body);
    }

    private void stubAnyRequestReturningStatusCode(int statusCode, String body) {
        MockResponse response = new MockResponse().setResponseCode(statusCode);
        if (body != null) {
            response.setBody(body);
        }
        stubResponse(response);
    }

    private void stubResponse(MockResponse response) {
        server.enqueue(response);
    }

    private static IterableApiRequest postRequest(IterableHelper.SuccessHandler onSuccess, IterableHelper.FailureHandler onFailure) {
        return new IterableApiRequest("fake_key", "", new JSONObject(), IterableApiRequest.POST, null, onSuccess, onFailure);
    }

    private static IterableApiRequest postRequest(ResponseCapture capture) {
        return postRequest(capture, capture);
    }

    private void assertServerReceivedRequest() throws InterruptedException {
        assertNotNull("MockWebServer received the request", server.takeRequest(5, TimeUnit.SECONDS));
    }

    @Test
    public void testResponseCode200() throws Exception {
        final JSONObject responseData = new JSONObject("{\"key\":\"value\"}");
        stubAnyRequestReturningStatusCode(200, responseData);

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertEquals(responseData.toString(), capture.awaitSuccess().toString());
    }

    @Test
    public void testResponseCode200WithNoData() throws Exception {
        stubAnyRequestReturningStatusCode(200, (String) null);

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertEquals("No data received", capture.awaitFailure());
    }

    @Test
    public void testResponseCode200WithInvalidJson() throws Exception {
        stubAnyRequestReturningStatusCode(200, "{'''}}");

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertThat(capture.awaitFailure(), CoreMatchers.containsString("Could not parse json"));
    }

    @Test
    public void testResponseCode400WithoutMessage() throws Exception {
        stubAnyRequestReturningStatusCode(400, "{}");

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertEquals("Invalid Request", capture.awaitFailure());
        assertEquals(400, capture.failureData.getInt(IterableConstants.HTTP_STATUS_CODE));
    }

    @Test
    public void testResponseCode400WithMessage() throws Exception {
        final JSONObject responseData = new JSONObject("{\"msg\":\"Test error\"}");
        stubAnyRequestReturningStatusCode(400, responseData);

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertEquals("Test error", capture.awaitFailure());
        assertEquals(400, capture.failureData.getInt(IterableConstants.HTTP_STATUS_CODE));
    }

    @Test
    public void testResponseCode401() throws Exception {
        stubAnyRequestReturningStatusCode(401, "{}");

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertEquals("Invalid API Key", capture.awaitFailure());
    }

    @Test
    public void testResponseCode401AuthError() throws Exception {
        stubAnyRequestReturningStatusCode(401, "{\"msg\":\"JWT Authorization header error\",\"code\":\"InvalidJwtPayload\"}");

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertEquals("JWT Authorization header error", capture.awaitFailure());
    }

    @Test
    public void testRetryOnInvalidJwtPayload() throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        String refreshedToken = jwt("refreshed");
        initWithAuthHandler(new IterableAuthHandler() {
            @Override
            public String onAuthTokenRequested() {
                tokenRequests.incrementAndGet();
                return refreshedToken;
            }

            @Override
            public void onTokenRegistrationSuccessful(String authToken) {}

            @Override
            public void onAuthFailure(AuthFailure authFailure) {}
        });
        stubAnyRequestReturningStatusCode(401, "{\"msg\":\"JWT Authorization header error\",\"code\":\"InvalidJwtPayload\"}");
        final JSONObject responseData = new JSONObject("{\"key\":\"Success\"}");
        stubAnyRequestReturningStatusCode(200, responseData);

        ResponseCapture capture = new ResponseCapture();
        // Only an AuthRetrySuccessHandler is carried over to the re-sent request.
        dispatchRequest(postRequest((IterableApiRequest.AuthRetrySuccessHandler) capture::onSuccess, capture));

        assertEquals(responseData.toString(), capture.nextSuccessAfterJwtFailure().toString());
        assertServerReceivedRequest();
        RecordedRequest resend = server.takeRequest(5, TimeUnit.SECONDS);
        assertNotNull("The SDK re-sent the request", resend);
        assertEquals(IterableConstants.HEADER_SDK_AUTH_FORMAT + refreshedToken, resend.getHeader(IterableConstants.HEADER_SDK_AUTHORIZATION));
        assertNull("No request after the re-send", server.takeRequest(1, TimeUnit.SECONDS));
        capture.assertNoMoreCallbacks();
        assertEquals(2, server.getRequestCount());
        assertEquals(1, tokenRequests.get());
    }

    @Test
    public void testResponseCode500() throws Exception {
        stubAnyRequestReturningStatusCode(500, "{}");
        stubAnyRequestReturningStatusCode(500, "{}");
        stubAnyRequestReturningStatusCode(200, "{}");

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertNotNull("Initial request", server.takeRequest(5, TimeUnit.SECONDS));
        assertNotNull("Retries after 500 status code", server.takeRequest(5, TimeUnit.SECONDS));
        assertNotNull("Retries after second 500 status code", server.takeRequest(5, TimeUnit.SECONDS));
        assertEquals("{}", capture.awaitSuccess().toString());
        assertNull("No request after the 200", server.takeRequest(1, TimeUnit.SECONDS));
        assertEquals(3, server.getRequestCount());
    }

    @Test
    public void testNon200ResponseCode() throws Exception {
        stubAnyRequestReturningStatusCode(302, "{}");

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(capture));

        assertServerReceivedRequest();
        assertThat(capture.awaitFailure(), CoreMatchers.containsString("Received non-200 response"));
    }

    @Test
    public void testConnectionError() throws Exception {
        stubResponse(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY));

        ResponseCapture capture = new ResponseCapture();
        dispatchRequest(postRequest(null, capture.failureResultHandler()));

        assertServerReceivedRequest();
        IterableResponseObject.Failure failure = capture.awaitFailureResult();
        assertEquals(failure.toString(), IterableResponseObject.Category.NETWORK, failure.getCategory());
        assertNull(failure.getHttpStatusCode());
        assertEquals(1, server.getRequestCount());
    }

    private void dispatchRequest(IterableApiRequest request) {
        requestDispatcher.execute(request);
    }

    // The identity comes with a token so login schedules no refresh timer, which would make the SDK skip the 401 refresh.
    private static void initWithAuthHandler(IterableAuthHandler authHandler) {
        IterableApi.getInstance().setEmail(null);
        IterableApi.sharedInstance = new IterableApi(mock(IterableInAppManager.class));
        initIterableApi(new IterableConfig.Builder()
                .setAuthHandler(authHandler)
                .setAuthRetryPolicy(new RetryPolicy(10, 0, RetryPolicy.Type.LINEAR))
                .setAutoPushRegistration(false)
                .build());
        IterableApi.getInstance().setEmail("jwt_test@example.com", jwt("initial"));
    }

    private static String jwt(String subject) {
        int flags = Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING;
        long exp = System.currentTimeMillis() / 1000 + 3600;
        return Base64.encodeToString("{\"alg\":\"HS256\"}".getBytes(), flags) + "."
                + Base64.encodeToString(("{\"sub\":\"" + subject + "\",\"exp\":" + exp + "}").getBytes(), flags) + ".sig";
    }

    // Callbacks run on the main looper, where a failed assert crashes the instrumentation process; assert on the test thread instead.
    private static final class ResponseCapture implements IterableHelper.SuccessHandler, IterableHelper.FailureHandler {
        private final BlockingQueue<Callback> received = new LinkedBlockingQueue<>();
        private JSONObject failureData;

        @Override
        public void onSuccess(@NonNull JSONObject data) {
            received.add(new Callback(true, null, data, null));
        }

        @Override
        public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
            received.add(new Callback(false, reason, data, null));
        }

        IterableHelper.FailureResultHandler failureResultHandler() {
            return failure -> received.add(new Callback(false, failure.getReason(), failure.getResponseJson(), failure));
        }

        JSONObject awaitSuccess() throws InterruptedException {
            JSONObject data = nextSuccess();
            assertNoMoreCallbacks();
            return data;
        }

        String awaitFailure() throws InterruptedException {
            String reason = nextFailure();
            assertNoMoreCallbacks();
            return reason;
        }

        IterableResponseObject.Failure awaitFailureResult() throws InterruptedException {
            Callback callback = expectFailure(next());
            assertNoMoreCallbacks();
            return callback.failureResult;
        }

        JSONObject nextSuccess() throws InterruptedException {
            return expectSuccess(next());
        }

        // Whether the 401's own failure callback fires before the re-send is not a requirement, so allow it but don't require it.
        JSONObject nextSuccessAfterJwtFailure() throws InterruptedException {
            Callback callback = next();
            if (!callback.success && "JWT Authorization header error".equals(callback.reason)) {
                callback = next("No callback after the 401 failure: re-send missing or never answered");
            }
            return expectSuccess(callback);
        }

        private JSONObject expectSuccess(Callback callback) {
            if (!callback.success) {
                fail("Expected success, got " + callback);
            }
            return callback.data;
        }

        String nextFailure() throws InterruptedException {
            return expectFailure(next()).reason;
        }

        private Callback expectFailure(Callback callback) {
            if (callback.success) {
                fail("Expected failure, got " + callback);
            }
            failureData = callback.data;
            return callback;
        }

        void assertNoMoreCallbacks() throws InterruptedException {
            Callback extra = received.poll(500, TimeUnit.MILLISECONDS);
            if (extra != null) {
                fail("Unexpected extra callback: " + extra);
            }
        }

        private Callback next() throws InterruptedException {
            return next("A callback is called");
        }

        private Callback next(String timeoutMessage) throws InterruptedException {
            Callback callback = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(timeoutMessage, callback);
            return callback;
        }
    }

    private static final class Callback {
        final boolean success;
        final String reason;
        final JSONObject data;
        final IterableResponseObject.Failure failureResult;

        Callback(boolean success, String reason, JSONObject data, IterableResponseObject.Failure failureResult) {
            this.success = success;
            this.reason = reason;
            this.data = data;
            this.failureResult = failureResult;
        }

        @Override
        public String toString() {
            return success ? "success: " + data : "failure: " + reason + " " + data;
        }
    }
}
