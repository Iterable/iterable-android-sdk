package com.iterable.iterableapi;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.iterable.iterableapi.unit.TestRunner;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(TestRunner.class)
public class IterableResponseObjectTest {

    private final List<String> reasons = new ArrayList<>();
    private final List<JSONObject> payloads = new ArrayList<>();

    private void assertForwarded(IterableHelper.FailureHandler handler) throws Exception {
        String reason = "Internal Server Error";
        JSONObject json = new JSONObject().put("msg", "boom").put(IterableConstants.HTTP_STATUS_CODE, 500);
        IterableResponseObject.Failure failure = IterableNetworkRetryClassifier.toFailure(
                IterableApiResponse.failure(500, null, json, reason), false, true);

        IterableFailureDelivery.deliver(handler, failure);

        assertEquals(1, reasons.size());
        assertSame(reason, reasons.get(0));
        assertSame(json, payloads.get(0));
        assertEquals("{\"msg\":\"boom\",\"httpStatusCode\":500}", payloads.get(0).toString());
    }

    @Test
    public void twoArgLambdaReceivesTheLegacyArguments() throws Exception {
        assertForwarded((reason, data) -> {
            reasons.add(reason);
            payloads.add(data);
        });
    }

    @Test
    public void twoArgAnonymousClassReceivesTheLegacyArguments() throws Exception {
        assertForwarded(new IterableHelper.FailureHandler() {
            @Override
            public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
                reasons.add(reason);
                payloads.add(data);
            }
        });
    }

    @Test
    public void nullJsonIsForwardedAsNull() {
        IterableHelper.FailureHandler handler = (reason, data) -> {
            reasons.add(reason);
            payloads.add(data);
        };

        IterableFailureDelivery.deliver(handler, IterableNetworkRetryClassifier.toFailure(IterableApiResponse.networkFailure(null, "timeout"), true, false));

        assertEquals(1, reasons.size());
        assertSame("timeout", reasons.get(0));
        assertEquals(null, payloads.get(0));
    }

    @Test
    public void nullReasonIsForwardedAsNull() {
        IterableHelper.FailureHandler handler = (reason, data) -> {
            reasons.add(reason);
            payloads.add(data);
        };
        IterableResponseObject.Failure failure = IterableNetworkRetryClassifier.toFailure(
                IterableApiResponse.networkFailure(null, null), false, false);

        IterableFailureDelivery.deliver(handler, failure);

        assertNull(failure.getReason());
        assertEquals(1, reasons.size());
        assertNull(reasons.get(0));
    }

    @Test
    public void failureResultHandlerGetsOnlyTheTypedFailure() {
        List<IterableResponseObject.Failure> typed = new ArrayList<>();
        IterableResponseObject.Failure failure = IterableNetworkRetryClassifier.toFailure(
                IterableApiResponse.failure(500, null, null, "Internal Server Error"), false, true);

        IterableFailureDelivery.deliver(new IterableHelper.FailureResultHandler() {
            @Override
            public void onFailureResult(@NonNull IterableResponseObject.Failure f) {
                typed.add(f);
            }

            @Override
            public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
                reasons.add(reason);
            }
        }, failure);

        assertEquals(1, typed.size());
        assertSame(failure, typed.get(0));
        assertTrue(reasons.isEmpty());
    }

    @Test
    public void legacyCallOnFailureResultHandlerIsPassedOnAsSdkTerminalFailure() throws Exception {
        List<IterableResponseObject.Failure> typed = new ArrayList<>();
        IterableHelper.FailureResultHandler handler = typed::add;
        JSONObject data = new JSONObject().put("msg", "merge failed");

        handler.onFailure("merge failed", data);

        assertEquals(1, typed.size());
        IterableResponseObject.TerminalFailure failure = (IterableResponseObject.TerminalFailure) typed.get(0);
        assertEquals(IterableResponseObject.Category.SDK, failure.getCategory());
        assertNull(failure.getHttpStatusCode());
        assertNull(failure.getIterableCode());
        assertEquals("merge failed", failure.getReason());
        assertSame(data, failure.getResponseJson());
        assertEquals(false, failure.isRetriesExhausted());
    }

    @Test
    public void nullHandlerIsIgnored() {
        IterableFailureDelivery.deliver(null, IterableNetworkRetryClassifier.toFailure(
                IterableApiResponse.networkFailure(null, "timeout"), true, false));
    }
}
