package com.iterable.iterableapi;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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
    public void onFailureResult(@NonNull IterableResponseObject.Failure failure) {
        beforeDelivery.run();
        if (userHandler != null) {
            IterableFailureDelivery.deliver(userHandler, failure);
            afterUserDelivery.run();
        }
    }
}
