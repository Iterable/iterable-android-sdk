package com.iterable.iterableapi;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

/**
 * The result of an SDK request, as delivered to its callbacks.
 */
public abstract class IterableResponseObject {

    IterableResponseObject() {
    }

    /**
     * What caused a failure. New values may be added in later versions, so handle unknown values.
     */
    public enum Category {
        /** A connection error or a timeout, with no HTTP response. */
        NETWORK,
        /** A server error (5xx) or another unexpected HTTP status. */
        SERVER_ERROR,
        /** The server rejected the request as rate limited (429). */
        RATE_LIMITED,
        /** The server rejected the JWT (401 with a JWT error code). */
        AUTH,
        /** The server rejected the request (4xx), including a 401 for an invalid API key. */
        CLIENT_ERROR,
        /** The SDK could not send the request or could not use the response. */
        SDK
    }

    /**
     * A failed request. It is either a {@link RetriableFailure} or a {@link TerminalFailure}.
     */
    public abstract static class Failure extends IterableResponseObject {
        @NonNull
        private final String message;
        @Nullable
        private final Integer httpStatusCode;
        @Nullable
        private final JSONObject responseJson;
        @Nullable
        private final String iterableCode;
        @NonNull
        private final Category category;

        Failure(@NonNull String message, @Nullable Integer httpStatusCode, @Nullable JSONObject responseJson,
                @Nullable String iterableCode, @NonNull Category category) {
            this.message = message;
            this.httpStatusCode = httpStatusCode;
            this.responseJson = responseJson;
            this.iterableCode = iterableCode;
            this.category = category;
        }

        /** The same reason string passed to {@link IterableHelper.FailureHandler#onFailure(String, JSONObject)}. */
        @NonNull
        public String getMessage() {
            return message;
        }

        /** The HTTP status code, or null when there was no usable HTTP response. */
        @Nullable
        public Integer getHttpStatusCode() {
            return httpStatusCode;
        }

        /** The same JSON object passed to {@link IterableHelper.FailureHandler#onFailure(String, JSONObject)}. Don't modify it. */
        @Nullable
        public JSONObject getResponseJson() {
            return responseJson;
        }

        /** The {@code code} field of the response body, such as {@code InvalidJwtPayload}, if present. */
        @Nullable
        public String getIterableCode() {
            return iterableCode;
        }

        @NonNull
        public Category getCategory() {
            return category;
        }
    }

    /**
     * The SDK kept this request and schedules it to be sent again in the background (offline queue, or JWT refresh
     * and re-send). The result of that later attempt is not reported to this handler.
     */
    public static final class RetriableFailure extends Failure {
        RetriableFailure(@NonNull String message, @Nullable Integer httpStatusCode, @Nullable JSONObject responseJson,
                         @Nullable String iterableCode, @NonNull Category category) {
            super(message, httpStatusCode, responseJson, iterableCode, category);
        }
    }

    /**
     * The SDK won't send this request again.
     */
    public static final class TerminalFailure extends Failure {
        private final boolean retriesExhausted;

        TerminalFailure(@NonNull String message, @Nullable Integer httpStatusCode, @Nullable JSONObject responseJson,
                        @Nullable String iterableCode, @NonNull Category category, boolean retriesExhausted) {
            super(message, httpStatusCode, responseJson, iterableCode, category);
            this.retriesExhausted = retriesExhausted;
        }

        /** True when the request could have been retried but the SDK used up its retry attempts or deadline. */
        public boolean isRetriesExhausted() {
            return retriesExhausted;
        }
    }
}
