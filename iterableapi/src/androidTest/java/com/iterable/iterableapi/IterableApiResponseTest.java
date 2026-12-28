package com.iterable.iterableapi;

import android.os.Handler;
import android.os.Looper;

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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.QueueDispatcher;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;

import static com.iterable.iterableapi.IterableTestUtils.createIterableApi;
import static junit.framework.Assert.assertEquals;
import static junit.framework.Assert.assertNotNull;
import static junit.framework.Assert.assertNull;
import static junit.framework.Assert.assertTrue;
import static junit.framework.Assert.fail;
import static org.junit.Assert.assertThat;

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
        // Drops scheduled retries and undelivered callbacks so none of them reach the next test's server.
        requestExecutor.shutdownNow();
        requestExecutor.awaitTermination(5, TimeUnit.SECONDS);
        mainHandler.removeCallbacksAndMessages(null);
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
        stubAnyRequestReturningStatusCode(401, "{\"msg\":\"JWT Authorization header error\",\"code\":\"InvalidJwtPayload\"}");

        ResponseCapture jwtFailure = new ResponseCapture();
        dispatchRequest(postRequest(jwtFailure));

        assertServerReceivedRequest();
        jwtFailure.awaitFailure();
        assertEquals("InvalidJwtPayload", jwtFailure.failureData.optString("code"));

        final JSONObject responseData = new JSONObject("{\n" +
                "   \"key\":\"Success\",\n" +
                "   \"message\":\"Event tracked successfully.\"\n" +
                "}");
        stubAnyRequestReturningStatusCode(200, responseData);

        ResponseCapture retry = new ResponseCapture();
        dispatchRequest(postRequest(retry));

        assertServerReceivedRequest();
        assertEquals(responseData.toString(), retry.awaitSuccess().toString());
    }

    @Test
    public void testMaxRetriesOnMultipleInvalidJwtPayloads() throws Exception {
        for (int i = 0; i < 5; i++) {
            stubAnyRequestReturningStatusCode(401, "{\"msg\":\"JWT Authorization header error\",\"code\":\"InvalidJwtPayload\"}");
        }

        IterableApiRequest request = new IterableApiRequest("fake_key", "", new JSONObject(), IterableApiRequest.POST, null, null, null);
        dispatchRequest(request);

        RecordedRequest request1 = server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest request2 = server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest request3 = server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest request4 = server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest request5 = server.takeRequest(5, TimeUnit.SECONDS);
        RecordedRequest request6 = server.takeRequest(5, TimeUnit.SECONDS);
        assertNull("Request should be null since retries hit the max of 5", request6);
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

        final CountDownLatch signal = new CountDownLatch(1);
        final IterableResponseObject.Failure[] failure = new IterableResponseObject.Failure[1];
        dispatchRequest(postRequest(null, (IterableHelper.FailureResultHandler) result -> {
            failure[0] = result;
            signal.countDown();
        }));

        assertServerReceivedRequest();
        assertTrue("onFailureResult is called", signal.await(5, TimeUnit.SECONDS));
        assertEquals(failure[0].toString(), IterableResponseObject.Category.NETWORK, failure[0].getCategory());
        assertNull(failure[0].getHttpStatusCode());
        assertEquals(1, server.getRequestCount());
    }

    private void dispatchRequest(IterableApiRequest request) {
        requestDispatcher.execute(request);
    }

    // Callbacks run on the main looper, where a failed assert crashes the instrumentation process; assert on the test thread instead.
    private static final class ResponseCapture implements IterableHelper.SuccessHandler, IterableHelper.FailureHandler {
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile JSONObject successData;
        private volatile String failureReason;
        private volatile JSONObject failureData;

        @Override
        public void onSuccess(@NonNull JSONObject data) {
            successData = data;
            latch.countDown();
        }

        @Override
        public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
            failureReason = reason;
            failureData = data;
            latch.countDown();
        }

        JSONObject awaitSuccess() throws InterruptedException {
            assertTrue("A callback is called", latch.await(5, TimeUnit.SECONDS));
            if (failureReason != null) {
                fail("Expected success, got failure: " + failureReason + " " + failureData);
            }
            return successData;
        }

        String awaitFailure() throws InterruptedException {
            assertTrue("A callback is called", latch.await(5, TimeUnit.SECONDS));
            if (successData != null) {
                fail("Expected failure, got success: " + successData);
            }
            return failureReason;
        }
    }
}
