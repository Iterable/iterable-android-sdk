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

    static TerminalFailure localFailure(@NonNull String reason) {
        return new TerminalFailure(reason, null, null, null, Category.SDK, false);
    }

    /**
     * What caused a failure. New values may be added in later versions, so keep an else or default branch
     * when you switch on it.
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
        /** The SDK didn't send the request, for example because it isn't initialized, or couldn't use the response. */
        SDK
    }

    /**
     * A failed request, as passed to {@link IterableHelper.FailureResultHandler#onFailureResult}. It is either a
     * {@link RetriableFailure} or a {@link TerminalFailure}.
     */
    public abstract static class Failure extends IterableResponseObject {
        @Nullable
        private final String reason;
        @Nullable
        private final Integer httpStatusCode;
        @Nullable
        private final JSONObject responseJson;
        @Nullable
        private final String iterableCode;
        @NonNull
        private final Category category;

        Failure(@Nullable String reason, @Nullable Integer httpStatusCode, @Nullable JSONObject responseJson,
                @Nullable String iterableCode, @NonNull Category category) {
            this.reason = reason;
            this.httpStatusCode = httpStatusCode;
            this.responseJson = responseJson;
            this.iterableCode = iterableCode;
            this.category = category;
        }

        /** The same reason string passed to {@link IterableHelper.FailureHandler#onFailure(String, JSONObject)}. */
        @Nullable
        public String getReason() {
            return reason;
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

        @NonNull
        @Override
        public String toString() {
            return getClass().getSimpleName() + "{category=" + category + ", httpStatusCode=" + httpStatusCode
                    + ", reason=" + reason + "}";
        }
    }

    /**
     * The SDK may send this request again in the background (offline queue, or JWT refresh and re-send). For a JWT
     * 401 the re-send isn't guaranteed: it is skipped if the token refresh doesn't run, for example while auth
     * retries are paused. The result of a later attempt is not reported to this handler.
     */
    public static final class RetriableFailure extends Failure {
        RetriableFailure(@Nullable String reason, @Nullable Integer httpStatusCode, @Nullable JSONObject responseJson,
                         @Nullable String iterableCode, @NonNull Category category) {
            super(reason, httpStatusCode, responseJson, iterableCode, category);
        }
    }

    /**
     * The SDK won't send this request again, or, for a failure it found before sending, won't send it at all.
     */
    public static final class TerminalFailure extends Failure {
        private final boolean retriesExhausted;

        TerminalFailure(@Nullable String reason, @Nullable Integer httpStatusCode, @Nullable JSONObject responseJson,
                        @Nullable String iterableCode, @NonNull Category category, boolean retriesExhausted) {
            super(reason, httpStatusCode, responseJson, iterableCode, category);
            this.retriesExhausted = retriesExhausted;
        }

        /** True when the request could have been retried but the SDK used up its retry attempts or deadline. */
        public boolean isRetriesExhausted() {
            return retriesExhausted;
        }
    }
}
