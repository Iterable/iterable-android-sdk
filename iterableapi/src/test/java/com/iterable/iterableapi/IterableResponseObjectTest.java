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

@RunWith(TestRunner.class)
public class IterableResponseObjectTest {

    private final List<String> reasons = new ArrayList<>();
    private final List<JSONObject> payloads = new ArrayList<>();

    private void assertForwarded(IterableHelper.FailureHandler handler) throws Exception {
        String reason = "Internal Server Error";
        JSONObject json = new JSONObject().put("msg", "boom").put(IterableConstants.HTTP_STATUS_CODE, 500);
        IterableResponseObject.Failure failure = IterableNetworkRetryClassifier.toFailure(
                IterableApiResponse.failure(500, null, json, reason), false, true);

        handler.onFailureResult(failure);

        assertEquals(1, reasons.size());
        assertSame(reason, reasons.get(0));
        assertSame(json, payloads.get(0));
        assertEquals("{\"msg\":\"boom\",\"httpStatusCode\":500}", payloads.get(0).toString());
    }

    @Test
    public void twoArgLambdaReceivesTheLegacyArgumentsThroughTheTypedMethod() throws Exception {
        assertForwarded((reason, data) -> {
            reasons.add(reason);
            payloads.add(data);
        });
    }

    @Test
    public void twoArgAnonymousClassReceivesTheLegacyArgumentsThroughTheTypedMethod() throws Exception {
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

        handler.onFailureResult(IterableNetworkRetryClassifier.toFailure(IterableApiResponse.networkFailure(null, "timeout"), true, false));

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

        handler.onFailureResult(failure);

        assertNull(failure.getReason());
        assertEquals(1, reasons.size());
        assertNull(reasons.get(0));
    }
}
