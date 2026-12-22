package com.iterable.iterableapi;

import static android.os.Looper.getMainLooper;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.robolectric.Shadows.shadowOf;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

public class FailureResultHandlerTest extends BaseTest {
    private MockWebServer server;

    @Before
    public void setUp() {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return new MockResponse().setResponseCode(400).setBody("{\"msg\":\"Bad params\",\"code\":\"BadParams\"}");
            }
        });
        IterableApi.overrideURLEndpointPath(server.url("").toString());
        IterableTestUtils.resetIterableApi();
        IterableTestUtils.createIterableApiNew();
    }

    @After
    public void tearDown() throws Exception {
        server.shutdown();
    }

    private void failUpdateEmail(IterableHelper.FailureHandler handler) throws Exception {
        IterableApi.getInstance().updateEmail("new@email.com", null, handler);
        RecordedRequest request;
        do {
            request = server.takeRequest(5, TimeUnit.SECONDS);
            assertNotNull(request);
        } while (!request.getPath().contains(IterableConstants.ENDPOINT_UPDATE_EMAIL));
        shadowOf(getMainLooper()).idle();
    }

    @Test
    public void plainMockVerifyOnFailureMatches() throws Exception {
        IterableHelper.FailureHandler failure = mock(IterableHelper.FailureHandler.class);

        failUpdateEmail(failure);

        verify(failure, times(1)).onFailure(eq("Bad params"), any(JSONObject.class));
    }

    @Test
    public void plainMockDoAnswerOnFailureRunsOnce() throws Exception {
        IterableHelper.FailureHandler failure = mock(IterableHelper.FailureHandler.class);
        List<String> reasons = new ArrayList<>();
        doAnswer(invocation -> reasons.add(invocation.getArgument(0))).when(failure).onFailure(any(), any());

        failUpdateEmail(failure);

        assertEquals(1, reasons.size());
        assertEquals("Bad params", reasons.get(0));
    }

    @Test
    public void typedMockGetsOnlyOnFailureResult() throws Exception {
        IterableHelper.FailureResultHandler failure = mock(IterableHelper.FailureResultHandler.class);

        failUpdateEmail(failure);

        verify(failure, times(1)).onFailureResult(any(IterableResponseObject.Failure.class));
        verify(failure, never()).onFailure(any(), any());
    }

    @Test
    public void javaHandlerShapesGetExactlyOneCallback() throws Exception {
        List<Object> seen = new ArrayList<>();
        IterableHelper.FailureResultHandler typedVariable = seen::add;

        failUpdateEmail((reason, data) -> seen.add(reason));
        failUpdateEmail((IterableHelper.FailureResultHandler) seen::add);
        failUpdateEmail(typedVariable);
        failUpdateEmail(new IterableHelper.FailureHandler() {
            @Override
            public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
                seen.add(reason);
            }
        });
        failUpdateEmail(new IterableHelper.FailureResultHandler() {
            @Override
            public void onFailureResult(@NonNull IterableResponseObject.Failure failure) {
                seen.add(failure);
            }
        });

        assertEquals(5, seen.size());
        assertEquals("Bad params", seen.get(0));
        assertEquals("Bad params", seen.get(3));
        for (int i : new int[]{1, 2, 4}) {
            assertTrue(seen.get(i) instanceof IterableResponseObject.TerminalFailure);
            assertEquals(IterableResponseObject.Category.CLIENT_ERROR, ((IterableResponseObject.Failure) seen.get(i)).getCategory());
            assertEquals(Integer.valueOf(400), ((IterableResponseObject.Failure) seen.get(i)).getHttpStatusCode());
        }
    }
}
