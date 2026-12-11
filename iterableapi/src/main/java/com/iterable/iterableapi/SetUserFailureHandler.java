package com.iterable.iterableapi;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

final class SetUserFailureHandler implements IterableHelper.FailureResultHandler {
    private final Runnable beforeDelivery;
    @Nullable
    private final IterableHelper.FailureHandler userHandler;
    private final Runnable afterUserDelivery;

    SetUserFailureHandler(@NonNull Runnable beforeDelivery, @Nullable IterableHelper.FailureHandler userHandler,
                          @NonNull Runnable afterUserDelivery) {
        this.beforeDelivery = beforeDelivery;
        this.userHandler = userHandler;
        this.afterUserDelivery = afterUserDelivery;
    }

    @Override
    public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
        deliver(() -> userHandler.onFailure(reason, data));
    }

    @Override
    public void onFailureResult(@NonNull IterableResponseObject.Failure failure) {
        deliver(() -> IterableFailureDelivery.deliver(userHandler, failure));
    }

    private void deliver(Runnable callUserHandler) {
        beforeDelivery.run();
        if (userHandler != null) {
            callUserHandler.run();
            afterUserDelivery.run();
        }
    }
}
