package com.iterable.iterableapi;

import static com.iterable.iterableapi.IterableConstants.ENDPOINT_DISABLE_DEVICE;
import static com.iterable.iterableapi.IterableConstants.ENDPOINT_GET_REMOTE_CONFIGURATION;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Date;
import java.util.Iterator;
import java.util.Objects;

/**
 * Runnable task to handle sending data to the Iterable server
 * Created by David Truong dt@iterable.com
 */
class IterableRequestTask implements Runnable {
    static final String TAG = "IterableRequest";

    static String overrideUrl;

    static final int POST_REQUEST_DEFAULT_TIMEOUT_MS = 3000;    //3 seconds
    static final int GET_REQUEST_DEFAULT_TIMEOUT_MS = 10000;    //10 seconds
    static final long RETRY_DELAY_MS = 2000;      //2 seconds
    static final int MAX_RETRY_COUNT = 5;

    private final int retryCount;
    private final IterableApiRequest iterableApiRequest;
    private final IterableRequestDispatcher requestDispatcher;
    private final boolean retry;

    IterableRequestTask(
            IterableApiRequest iterableApiRequest,
            int retryCount,
            IterableRequestDispatcher requestDispatcher
    ) {
        this(iterableApiRequest, retryCount, requestDispatcher, false);
    }

    IterableRequestTask(
            IterableApiRequest iterableApiRequest,
            int retryCount,
            IterableRequestDispatcher requestDispatcher,
            boolean retry
    ) {
        this.iterableApiRequest = iterableApiRequest;
        this.retryCount = retryCount;
        this.requestDispatcher = requestDispatcher;
        this.retry = retry;
    }

    @Override
    public void run() {
        if (retry && !iterableApiRequest.canRetry()) {
            return;
        }
        if (iterableApiRequest.getNetworkRetryPolicy() != null && !startNetworkRetryAttempt()) {
            return;
        }

        IterableApiResponse response = executeApiRequest(iterableApiRequest, requestDispatcher);
        requestDispatcher.deliverResult(() -> {
            if (response != null && (!retry || iterableApiRequest.canRetry())) {
                handleResponse(response);
            }
        });
    }

    // The retry was approved before its delay and executor wait, so the deadline is checked again here.
    private boolean startNetworkRetryAttempt() {
        long now = requestDispatcher.elapsedRealtimeMillis();
        if (iterableApiRequest.getNetworkRetryAttempts() == 0) {
            iterableApiRequest.setNetworkRetryStartMillis(now);
        } else {
            IterableApiResponse retriedFailure = iterableApiRequest.takeNetworkRetriedFailure();
            if (retriedFailure != null && new IterableNetworkRetryClassifier(iterableApiRequest.getNetworkRetryPolicy())
                    .isPastDeadline(iterableApiRequest.getNetworkRetryStartMillis(), now)) {
                requestDispatcher.deliverResult(() -> {
                    if (!retry || iterableApiRequest.canRetry()) {
                        finish(retriedFailure, true);
                    }
                });
                return false;
            }
        }
        iterableApiRequest.setNetworkRetryAttempts(retryCount + 1);
        return true;
    }

    static void retryRequestWithNewAuthToken(
            String newAuthToken,
            IterableApiRequest iterableApiRequest,
            IterableRequestDispatcher requestDispatcher
    ) {
        IterableApiRequest request = new IterableApiRequest(
                iterableApiRequest.apiKey,
                iterableApiRequest.resourcePath,
                iterableApiRequest.json,
                iterableApiRequest.requestType,
                newAuthToken,
                iterableApiRequest.legacyCallback
        );
        if (iterableApiRequest.keepsHandlersOnAuthRetry()) {
            request.successCallback = iterableApiRequest.successCallback;
            request.failureCallback = iterableApiRequest.failureCallback;
        }
        request.copyRetryStateFrom(iterableApiRequest);
        // The re-send takes the place of the attempt that got the 401, so it keeps that attempt's number.
        int retryCount = request.getNetworkRetryPolicy() != null ? Math.max(0, request.getNetworkRetryAttempts() - 1) : 0;
        requestDispatcher.executeRetry(request, retryCount);
    }

    /**
     * Sends the given request to Iterable using a HttpURLConnection.
     * Reference - http://developer.android.com/reference/java/net/HttpURLConnection.html
     */
    @WorkerThread
    static IterableApiResponse executeApiRequest(
            IterableApiRequest iterableApiRequest,
            IterableRequestDispatcher requestDispatcher
    ) {
        IterableApiResponse apiResponse = null;
        String requestResult = null;

        if (iterableApiRequest != null) {
            URL url;
            HttpURLConnection urlConnection = null;

            IterableLogger.v(TAG, ">>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>>\n");
            String baseUrl = getBaseUrl();
            boolean postConnected = false;

            try {
                if (iterableApiRequest.requestType == IterableApiRequest.GET) {
                    Uri.Builder builder = Uri.parse(baseUrl + iterableApiRequest.resourcePath).buildUpon();

                    Iterator<?> keys = iterableApiRequest.json.keys();
                    while (keys.hasNext()) {
                        String key = (String) keys.next();
                        builder.appendQueryParameter(key, iterableApiRequest.json.getString(key));
                    }

                    url = new URL(builder.build().toString());
                    urlConnection = (HttpURLConnection) url.openConnection();

                    urlConnection.setReadTimeout(GET_REQUEST_DEFAULT_TIMEOUT_MS);
                    urlConnection.setConnectTimeout(GET_REQUEST_DEFAULT_TIMEOUT_MS);

                    urlConnection.setRequestProperty(IterableConstants.HEADER_API_KEY, iterableApiRequest.apiKey);
                    urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_PLATFORM, "Android");
                    urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_VERSION, IterableConstants.ITBL_KEY_SDK_VERSION_NUMBER);
                    urlConnection.setRequestProperty(IterableConstants.KEY_SENT_AT, String.valueOf(new Date().getTime() / 1000));
                    urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_PROCESSOR_TYPE, iterableApiRequest.getProcessorType().toString());
                    if (iterableApiRequest.authToken != null) {
                        urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_AUTHORIZATION, IterableConstants.HEADER_SDK_AUTH_FORMAT + iterableApiRequest.authToken);
                    }

                    IterableLogger.v(TAG, "GET Request \nURI : " + baseUrl + iterableApiRequest.resourcePath + buildHeaderString(urlConnection) + "\n body : \n" + iterableApiRequest.json.toString(2));

                } else {
                    url = new URL(baseUrl + iterableApiRequest.resourcePath);
                    urlConnection = (HttpURLConnection) url.openConnection();
                    urlConnection.setDoOutput(true);
                    urlConnection.setRequestMethod(iterableApiRequest.requestType);

                    urlConnection.setReadTimeout(POST_REQUEST_DEFAULT_TIMEOUT_MS);
                    urlConnection.setConnectTimeout(POST_REQUEST_DEFAULT_TIMEOUT_MS);

                    urlConnection.setRequestProperty("Accept", "application/json");
                    urlConnection.setRequestProperty("Content-Type", "application/json");
                    urlConnection.setRequestProperty(IterableConstants.HEADER_API_KEY, iterableApiRequest.apiKey);
                    urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_PLATFORM, "Android");
                    urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_VERSION, IterableConstants.ITBL_KEY_SDK_VERSION_NUMBER);
                    urlConnection.setRequestProperty(IterableConstants.KEY_SENT_AT, String.valueOf(new Date().getTime() / 1000));
                    urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_PROCESSOR_TYPE, iterableApiRequest.getProcessorType().toString());
                    if (iterableApiRequest.authToken != null) {
                        urlConnection.setRequestProperty(IterableConstants.HEADER_SDK_AUTHORIZATION, IterableConstants.HEADER_SDK_AUTH_FORMAT + iterableApiRequest.authToken);
                    }

                    IterableLogger.v(TAG, "POST Request \nURI : " + baseUrl + iterableApiRequest.resourcePath + buildHeaderString(urlConnection) + "\n body : \n" + iterableApiRequest.json.toString(2));

                    // Connecting first tells a failure before the send from one after it, since both timeouts share one exception type.
                    urlConnection.connect();
                    postConnected = true;
                    OutputStream os = urlConnection.getOutputStream();
                    BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(os, "UTF-8"));
                    writer.write(iterableApiRequest.json.toString());

                    writer.close();
                    os.close();
                }

                IterableLogger.v(TAG, "======================================");
                int responseCode = urlConnection.getResponseCode();

                String error = null;

                // Read the response body
                try {
                    BufferedReader in;
                    if (responseCode >= 0 && responseCode < 400) {
                        in = new BufferedReader(
                                new InputStreamReader(urlConnection.getInputStream()));
                    } else {
                        InputStream errorStream = urlConnection.getErrorStream();
                        if (errorStream != null) {
                            in = new BufferedReader(
                                    new InputStreamReader(errorStream));
                        } else {
                            in = null;
                        }
                    }
                    if (in != null) {
                        String inputLine;
                        StringBuffer response = new StringBuffer();
                        while ((inputLine = in.readLine()) != null) {
                            response.append(inputLine);
                        }
                        in.close();
                        requestResult = response.toString();
                    }
                } catch (IOException e) {
                    logError(iterableApiRequest, baseUrl, e);
                    error = e.getMessage();
                }

                // Parse JSON
                JSONObject jsonResponse = null;
                String jsonError = null;

                try {
                    jsonResponse = new JSONObject(requestResult);
                    IterableLogger.v(TAG, "<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<\n" +
                            "Response from : " + baseUrl + iterableApiRequest.resourcePath);
                    IterableLogger.v(TAG, jsonResponse.toString(2));
                } catch (Exception e) {
                    logError(iterableApiRequest, baseUrl, e);
                    jsonError = e.getMessage();
                }

                // If getResponseCode() returned -1 (e.g. due to network inspector
                // interference) but the response body contains JWT error codes,
                // we can infer the actual response was a 401.
                if (responseCode == -1 && IterableNetworkRetryClassifier.matchesJWTErrorCodes(jsonResponse)) {
                    responseCode = 401;
                }

                // Handle HTTP status codes
                if (responseCode == 401) {
                    if (IterableNetworkRetryClassifier.matchesJWTErrorCodes(jsonResponse)) {
                        apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, "JWT Authorization header error");
                        IterableApi.getInstance().getAuthManager().handleAuthFailure(iterableApiRequest.authToken, getMappedErrorCodeForMessage(jsonResponse));

                        handleJwtAuthRetry(iterableApiRequest, requestDispatcher);
                    } else {
                        apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, "Invalid API Key");
                    }
                } else if (responseCode >= 400) {
                    String errorMessage = "Invalid Request";

                    if (jsonResponse != null && jsonResponse.has("msg")) {
                        errorMessage = jsonResponse.getString("msg");
                    } else if (responseCode >= 500) {
                        errorMessage = "Internal Server Error";
                    }

                    apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, errorMessage);
                } else if (responseCode == 200) {
                    if (error == null && requestResult.length() > 0) {
                        if (jsonError != null) {
                            apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, "Could not parse json: " + jsonError);
                        } else if (jsonResponse != null) {
                            apiResponse = IterableApiResponse.success(responseCode, requestResult, jsonResponse);
                        } else {
                            apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, "Response is not a JSON object");
                        }
                    } else if (error == null && requestResult.length() == 0) {
                        apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, "No data received");
                    } else if (error != null) {
                        apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, error);
                    }
                } else {
                    apiResponse = IterableApiResponse.failure(responseCode, requestResult, jsonResponse, "Received non-200 response: " + responseCode);
                }
            } catch (JSONException e) {
                logError(iterableApiRequest, baseUrl, e);
                apiResponse = IterableApiResponse.failure(0, requestResult, null, e.getMessage());
            } catch (IOException e) {
                logError(iterableApiRequest, baseUrl, e);
                // The server may already have a POST that failed after it was sent, and there's no idempotency key.
                if (!IterableNetworkRetryClassifier.isNetworkFailure(e)) {
                    apiResponse = IterableApiResponse.failure(0, requestResult, null, e.getMessage());
                } else if (postConnected) {
                    apiResponse = IterableApiResponse.networkErrorAfterSend(requestResult, e.getMessage());
                } else {
                    apiResponse = IterableApiResponse.networkFailure(requestResult, e.getMessage());
                }
            } catch (ArrayIndexOutOfBoundsException e) {
                // This exception is sometimes thrown from the inside of HttpUrlConnection/OkHttp
                logError(iterableApiRequest, baseUrl, e);
                apiResponse = IterableApiResponse.failure(0, requestResult, null, e.getMessage());
            } catch (Exception e) {
                logError(iterableApiRequest, baseUrl, e);
                apiResponse = IterableApiResponse.failure(0, requestResult, null, e.getMessage());
            } finally {
                if (urlConnection != null) {
                    urlConnection.disconnect();
                }
            }
            IterableLogger.v(TAG, "======================================");
        }
        return apiResponse;
    }

    /**
     * When autoRetry is enabled and this is an offline task, skip the inline retry.
     * The task stays in the DB and IterableTaskRunner will retry it once a valid JWT
     * is obtained via the AuthTokenReadyListener callback.
     * For online requests or when autoRetry is disabled, use the existing inline retry.
     */
    private static void handleJwtAuthRetry(
            IterableApiRequest iterableApiRequest,
            IterableRequestDispatcher requestDispatcher
    ) {
        boolean autoRetry = iterableApiRequest.isAutoRetryOnJwtFailure();
        if (autoRetry && iterableApiRequest.getProcessorType() == IterableApiRequest.ProcessorType.OFFLINE) {
            IterableAuthManager authManager = IterableApi.getInstance().getAuthManager();
            authManager.setIsLastAuthTokenValid(false);
            long retryInterval = authManager.getNextRetryInterval();
            authManager.scheduleAuthTokenRefresh(
                    retryInterval,
                    IterableAuthRefreshReason.JWT_401,
                    null
            );
        } else {
            requestNewAuthTokenAndRetry(iterableApiRequest, requestDispatcher);
        }
    }

    private static String getBaseUrl() {
        IterableConfig config = IterableApi.getInstance().config;
        IterableDataRegion dataRegion = config.dataRegion;
        String baseUrl = dataRegion.getEndpoint();

        if (overrideUrl != null && !overrideUrl.isEmpty()) {
            baseUrl = overrideUrl;
        }

        return baseUrl;
    }

    private static AuthFailureReason getMappedErrorCodeForMessage(JSONObject jsonResponse) {
        try {
            if (jsonResponse == null || !jsonResponse.has("msg")) {
                return null;
            }

            String errorMessage = jsonResponse.getString("msg");

            switch (errorMessage.toLowerCase()) {
                case "exp must be less than 1 year from iat":
                    return AuthFailureReason.AUTH_TOKEN_EXPIRATION_INVALID;
                case "jwt format is invalid":
                    return AuthFailureReason.AUTH_TOKEN_FORMAT_INVALID;
                case "jwt token is expired":
                    return AuthFailureReason.AUTH_TOKEN_EXPIRED;
                case "jwt is invalid":
                    return AuthFailureReason.AUTH_TOKEN_SIGNATURE_INVALID;
                case "jwt payload requires a value for userid or email":
                case "email could not be found":
                    return AuthFailureReason.AUTH_TOKEN_USER_KEY_INVALID;
                case "jwt token has been invalidated":
                    return AuthFailureReason.AUTH_TOKEN_INVALIDATED;
                case "invalid payload":
                    return AuthFailureReason.AUTH_TOKEN_PAYLOAD_INVALID;
                case "jwt authorization header is not set":
                    return AuthFailureReason.AUTH_TOKEN_MISSING;
                default:
                    return AuthFailureReason.AUTH_TOKEN_GENERIC_ERROR;
            }
        } catch (JSONException e) {
            return null;
        }
    }

    private static void logError(IterableApiRequest iterableApiRequest, String baseUrl, Exception e) {
        IterableLogger.e(TAG, "<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<<\n" +
                "Exception occurred for : " + baseUrl + iterableApiRequest.resourcePath);
        IterableLogger.e(TAG, e.getMessage(), e);
    }

    private static String buildHeaderString(HttpURLConnection urlConnection) {
        StringBuilder headerString = new StringBuilder();
        headerString.append("\nHeaders { \n");
        Iterator<?> headerKeys = urlConnection.getRequestProperties().keySet().iterator();
        while (headerKeys.hasNext()) {
            String key = (String) headerKeys.next();
            if (isSensitive(key)) {
                continue;
            }
            headerString.append(key).append(" : ").append(urlConnection.getRequestProperties().get(key)).append("\n");
        }
        headerString.append("}");
        return headerString.toString();
    }

    private static boolean isSensitive(String key) {
        return (key.equals(IterableConstants.HEADER_API_KEY)) || key.equals(IterableConstants.HEADER_SDK_AUTHORIZATION);
    }

    void handleResponse(IterableApiResponse response) {
        if (shouldRetry(response)) {
            retryRequestWithDelay(response);
            return;
        }
        finish(response, usedAllRetries(response));
    }

    private void finish(IterableApiResponse response, boolean retriesExhausted) {
        if (response.success) {
            handleSuccessResponse(response);
        } else {
            handleErrorResponse(response, retriesExhausted);
        }

        if (iterableApiRequest.legacyCallback != null) {
            iterableApiRequest.legacyCallback.execute(response.responseBody);
        }
    }

    private boolean shouldRetry(IterableApiResponse response) {
        IterableNetworkRetryPolicy policy = iterableApiRequest.getNetworkRetryPolicy();
        if (policy != null) {
            return new IterableNetworkRetryClassifier(policy).shouldRetry(
                    IterableNetworkRetryClassifier.classify(response),
                    retryCount + 1,
                    iterableApiRequest.getNetworkRetryStartMillis(),
                    requestDispatcher.elapsedRealtimeMillis()
            );
        }
        return !response.success && response.responseCode >= 500 && retryCount <= MAX_RETRY_COUNT;
    }

    // Called once shouldRetry said no, so a failure the loop would retry has used up its attempts or deadline.
    private boolean usedAllRetries(IterableApiResponse response) {
        IterableNetworkRetryPolicy policy = iterableApiRequest.getNetworkRetryPolicy();
        if (policy != null) {
            return policy.isRetryEnabled()
                    && IterableNetworkRetryClassifier.classify(response) == IterableNetworkRetryClassifier.Outcome.RETRIABLE;
        }
        return !response.success && response.responseCode >= 500;
    }

    private void retryRequestWithDelay(IterableApiResponse response) {
        IterableNetworkRetryPolicy policy = iterableApiRequest.getNetworkRetryPolicy();
        long delay;
        if (policy != null) {
            iterableApiRequest.setNetworkRetriedFailure(response);
            delay = new IterableNetworkRetryClassifier(policy).delayMillis();
        } else {
            delay = (retryCount > 2) ? RETRY_DELAY_MS * retryCount : 0;
        }
        requestDispatcher.retry(iterableApiRequest, retryCount + 1, delay);
    }

    private void handleSuccessResponse(IterableApiResponse response) {
        if (!Objects.equals(iterableApiRequest.resourcePath, ENDPOINT_GET_REMOTE_CONFIGURATION) && !Objects.equals(iterableApiRequest.resourcePath, ENDPOINT_DISABLE_DEVICE)) {
            IterableApi.getInstance().getAuthManager().resetFailedAuth();
            IterableApi.getInstance().getAuthManager().pauseAuthRetries(false);
            IterableApi.getInstance().getAuthManager().setIsLastAuthTokenValid(true);
        }

        if (iterableApiRequest.successCallback != null) {
            iterableApiRequest.successCallback.onSuccess(response.responseJson);
        }
    }

    private void handleErrorResponse(IterableApiResponse response, boolean retriesExhausted) {
        if (iterableApiRequest.failureCallback != null) {
            JSONObject responseJson = response.responseJson;
            if (responseJson != null) {
                try {
                    responseJson.put(IterableConstants.HTTP_STATUS_CODE, response.responseCode);
                } catch (JSONException e) {}
            }
            IterableFailureDelivery.deliver(iterableApiRequest.failureCallback, IterableNetworkRetryClassifier.toFailure(response, false, retriesExhausted));
        }
    }

    private static void requestNewAuthTokenAndRetry(
            IterableApiRequest iterableApiRequest,
            IterableRequestDispatcher requestDispatcher
    ) {
        IterableApi.getInstance().getAuthManager().setIsLastAuthTokenValid(false);
        long retryInterval = IterableApi.getInstance().getAuthManager().getNextRetryInterval();
        IterableApi.getInstance().getAuthManager().scheduleAuthTokenRefresh(
                retryInterval,
                IterableAuthRefreshReason.JWT_401,
                data -> {
                    try {
                        String newAuthToken = data.getString("newAuthToken");
                        retryRequestWithNewAuthToken(
                                newAuthToken,
                                iterableApiRequest,
                                requestDispatcher
                        );
                    } catch (JSONException e) {
                        e.printStackTrace();
                    }
                }
        );
    }
}

/**
 *  Iterable Request object
 */
class IterableApiRequest {
    private static final String TAG = "IterableApiRequest";

    static final String GET = "GET";
    static final String POST = "POST";

    final String apiKey;
    final String baseUrl;
    final String resourcePath;
    final JSONObject json;
    final String requestType;
    final String authToken;
    private @Nullable IterableRequestRetryState retryState;
    private @Nullable IterableNetworkRetryPolicy networkRetryPolicy;
    private long networkRetryStartMillis;
    private int networkRetryAttempts;
    private @Nullable IterableApiResponse networkRetriedFailure;
    private @Nullable IterableRemoteRetryConfig remoteRetryConfig;

    private ProcessorType processorType = ProcessorType.ONLINE;
    IterableHelper.IterableActionHandler legacyCallback;
    IterableHelper.SuccessHandler successCallback;
    IterableHelper.FailureHandler failureCallback;

    enum ProcessorType {
        ONLINE {
            @NonNull
            @Override
            public String toString() {
                return "Online";
            }
        },
        OFFLINE {
            @NonNull
            @Override
            public String toString() {
                return "Offline";
            }
        }
    }

    public ProcessorType getProcessorType() {
        return processorType;
    }

    void setProcessorType(ProcessorType processorType) {
        this.processorType = processorType;
    }

    void setRetryState(@Nullable IterableRequestRetryState retryState) {
        this.retryState = retryState;
    }

    void copyRetryStateFrom(@NonNull IterableApiRequest request) {
        setRetryState(request.retryState);
        setNetworkRetryPolicy(request.networkRetryPolicy);
        setNetworkRetryStartMillis(request.networkRetryStartMillis);
        setNetworkRetryAttempts(request.networkRetryAttempts);
    }

    // Null when the policy is off locally or remotely, which keeps the legacy retry loop.
    @Nullable
    IterableNetworkRetryPolicy getNetworkRetryPolicy() {
        return networkRetryPolicy;
    }

    void setNetworkRetryPolicy(@Nullable IterableNetworkRetryPolicy networkRetryPolicy) {
        this.networkRetryPolicy = networkRetryPolicy;
    }

    long getNetworkRetryStartMillis() {
        return networkRetryStartMillis;
    }

    void setNetworkRetryStartMillis(long networkRetryStartMillis) {
        this.networkRetryStartMillis = networkRetryStartMillis;
    }

    int getNetworkRetryAttempts() {
        return networkRetryAttempts;
    }

    void setNetworkRetryAttempts(int networkRetryAttempts) {
        this.networkRetryAttempts = networkRetryAttempts;
    }

    void setNetworkRetriedFailure(@Nullable IterableApiResponse networkRetriedFailure) {
        this.networkRetriedFailure = networkRetriedFailure;
    }

    @Nullable
    IterableApiResponse takeNetworkRetriedFailure() {
        IterableApiResponse failure = networkRetriedFailure;
        networkRetriedFailure = null;
        return failure;
    }

    void setRemoteRetryConfig(@Nullable IterableRemoteRetryConfig remoteRetryConfig) {
        this.remoteRetryConfig = remoteRetryConfig;
    }

    boolean isAutoRetryOnJwtFailure() {
        return remoteRetryConfig != null && remoteRetryConfig.isAutoRetryEnabled();
    }

    boolean canRetry() {
        return retryState == null || retryState.canRetry();
    }

    // Public calls already got onFailure from the first attempt, so only opted-in internal handlers see the retry.
    interface AuthRetrySuccessHandler extends IterableHelper.SuccessHandler { }

    boolean keepsHandlersOnAuthRetry() {
        return processorType != ProcessorType.OFFLINE && successCallback instanceof AuthRetrySuccessHandler;
    }

    IterableApiRequest(String apiKey, String baseUrl, String resourcePath, JSONObject json, String requestType, String authToken, IterableHelper.SuccessHandler onSuccess, IterableHelper.FailureHandler onFailure) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.resourcePath = resourcePath;
        this.json = json;
        this.requestType = requestType;
        this.authToken = authToken;
        this.successCallback = onSuccess;
        this.failureCallback = onFailure;
    }

    IterableApiRequest(String apiKey, String resourcePath, JSONObject json, String requestType, String authToken, IterableHelper.SuccessHandler onSuccess, IterableHelper.FailureHandler onFailure) {
        this.apiKey = apiKey;
        this.baseUrl = null;
        this.resourcePath = resourcePath;
        this.json = json;
        this.requestType = requestType;
        this.authToken = authToken;
        this.successCallback = onSuccess;
        this.failureCallback = onFailure;
    }

    IterableApiRequest(String apiKey, String resourcePath, JSONObject json, String requestType, String authToken, final IterableHelper.IterableActionHandler callback) {
        this.apiKey = apiKey;
        this.baseUrl = null;
        this.resourcePath = resourcePath;
        this.json = json;
        this.requestType = requestType;
        this.authToken = authToken;
        this.legacyCallback = callback;
    }

    public JSONObject toJSONObject() throws JSONException {
        JSONObject jsonObject = new JSONObject();
        jsonObject.put("apiKey", this.apiKey);
        jsonObject.put("resourcePath", this.resourcePath);
        jsonObject.put("authToken", this.authToken);
        jsonObject.put("requestType", this.requestType);
        jsonObject.put("data", this.json);
        return jsonObject;
    }

    static IterableApiRequest fromJSON(JSONObject jsonData, @Nullable IterableHelper.SuccessHandler onSuccess, @Nullable IterableHelper.FailureHandler onFailure) {
        return fromJSON(jsonData, null, onSuccess, onFailure);
    }

    /**
     * Deserializes an IterableApiRequest from JSON.
     * @param authTokenOverride If non-null, uses this token instead of the one stored in JSON.
     *                          This allows offline tasks to use the latest auth token rather
     *                          than the stale one captured at queue time.
     */
    static IterableApiRequest fromJSON(JSONObject jsonData, @Nullable String authTokenOverride, @Nullable IterableHelper.SuccessHandler onSuccess, @Nullable IterableHelper.FailureHandler onFailure) {
        try {
            String apikey = jsonData.getString("apiKey");
            String resourcePath = jsonData.getString("resourcePath");
            Object requestType = jsonData.get("requestType");
            if (!GET.equals(requestType) && !POST.equals(requestType)) {
                IterableLogger.e(TAG, "Invalid request type in stored Iterable request");
                return null;
            }
            String authToken;
            if (authTokenOverride != null) {
                authToken = authTokenOverride;
            } else if (jsonData.has("authToken")) {
                authToken = jsonData.getString("authToken");
            } else {
                authToken = "";
            }
            JSONObject json = jsonData.getJSONObject("data");
            return new IterableApiRequest(apikey, resourcePath, json, (String) requestType, authToken, onSuccess, onFailure);
        } catch (JSONException e) {
            IterableLogger.e(TAG, "Failed to create Iterable request from JSON");
        }
        return null;
    }
}

interface IterableRequestRetryState {
    boolean canRetry();
}

class IterableApiResponse {
    final boolean success;
    final int responseCode;
    final String responseBody;
    final JSONObject responseJson;
    final String errorMessage;
    // Only read by the network retry policy; the legacy retry loop ignores it.
    final boolean networkFailure;
    // Any connection error or timeout, including a POST that failed after it was sent and so isn't safe to retry.
    final boolean networkError;

    IterableApiResponse(boolean success, int responseCode, String responseBody, JSONObject responseJson, String errorMessage) {
        this(success, responseCode, responseBody, responseJson, errorMessage, false, false);
    }

    private IterableApiResponse(boolean success, int responseCode, String responseBody, JSONObject responseJson, String errorMessage,
                                boolean networkFailure, boolean networkError) {
        this.success = success;
        this.responseCode = responseCode;
        this.responseBody = responseBody;
        this.responseJson = responseJson;
        this.errorMessage = errorMessage;
        this.networkFailure = networkFailure;
        this.networkError = networkError;
    }

    static IterableApiResponse success(int responseCode, String body, @NonNull JSONObject json) {
        return new IterableApiResponse(true, responseCode, body, json, null);
    }

    static IterableApiResponse failure(int responseCode, String body, @Nullable JSONObject json, String errorMessage) {
        return new IterableApiResponse(false, responseCode, body, json, errorMessage);
    }

    static IterableApiResponse networkFailure(String body, String errorMessage) {
        return new IterableApiResponse(false, 0, body, null, errorMessage, true, true);
    }

    static IterableApiResponse networkErrorAfterSend(String body, String errorMessage) {
        return new IterableApiResponse(false, 0, body, null, errorMessage, false, true);
    }
}
