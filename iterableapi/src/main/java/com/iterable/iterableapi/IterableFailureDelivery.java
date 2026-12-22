package com.iterable.iterableapi;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

final class IterableFailureDelivery {

    private IterableFailureDelivery() {
    }

    static void deliver(@Nullable IterableHelper.FailureHandler handler, @NonNull IterableResponseObject.Failure failure) {
        if (handler instanceof IterableHelper.FailureResultHandler) {
            ((IterableHelper.FailureResultHandler) handler).onFailureResult(failure);
        } else if (handler != null) {
            handler.onFailure(failure.getReason(), failure.getResponseJson());
        }
    }
}
