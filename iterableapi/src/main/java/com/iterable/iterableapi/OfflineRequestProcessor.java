package com.iterable.iterableapi;

import android.content.Context;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

class OfflineRequestProcessor implements RequestProcessor {
    private TaskScheduler taskScheduler;
    private IterableTaskRunner taskRunner;
    private IterableTaskStorage taskStorage;
    private HealthMonitor healthMonitor;
    private final IterableRequestDispatcher immediateRequestDispatcher;
    private final IterableApiClient.NetworkRetryPolicyProvider networkRetryPolicyProvider;
    private final IterableRemoteRetryConfig remoteRetryConfig;

    private static final Set<String> offlineApiSet = new HashSet<>(Arrays.asList(
            IterableConstants.ENDPOINT_TRACK,
            IterableConstants.ENDPOINT_TRACK_PUSH_OPEN,
            IterableConstants.ENDPOINT_TRACK_PURCHASE,
            IterableConstants.ENDPOINT_TRACK_INAPP_OPEN,
            IterableConstants.ENDPOINT_TRACK_INAPP_CLICK,
            IterableConstants.ENDPOINT_TRACK_INAPP_CLOSE,
            IterableConstants.ENDPOINT_TRACK_INBOX_SESSION,
            IterableConstants.ENDPOINT_TRACK_INAPP_DELIVERY,
            IterableConstants.ENDPOINT_INAPP_CONSUME,
            IterableConstants.ENDPOINT_UPDATE_CART,
            IterableConstants.ENDPOINT_TRACK_EMBEDDED_RECEIVED,
            IterableConstants.ENDPOINT_TRACK_EMBEDDED_CLICK,
            IterableConstants.ENDPOINT_TRACK_EMBEDDED_SESSION
    ));

    OfflineRequestProcessor(
            Context context,
            IterableRequestDispatcher immediateRequestDispatcher,
            IterableRequestDispatcher offlineRequestDispatcher,
            IterableRemoteRetryConfig remoteRetryConfig,
            IterableApiClient.NetworkRetryPolicyProvider networkRetryPolicyProvider
    ) {
        this.immediateRequestDispatcher = immediateRequestDispatcher;
        this.networkRetryPolicyProvider = networkRetryPolicyProvider;
        this.remoteRetryConfig = remoteRetryConfig;
        IterableNetworkConnectivityManager networkConnectivityManager = IterableNetworkConnectivityManager.sharedInstance(context);
        taskStorage = IterableTaskStorage.sharedInstance(context);
        healthMonitor = new HealthMonitor(taskStorage);
        ApiEndpointClassification classification = IterableApi.getInstance().apiEndpointClassification;
        taskRunner = new IterableTaskRunner(taskStorage,
                IterableActivityMonitor.getInstance(),
                networkConnectivityManager,
                healthMonitor,
                classification,
                offlineRequestDispatcher,
                remoteRetryConfig,
                networkRetryPolicyProvider);
        taskScheduler = new TaskScheduler(
                taskStorage,
                taskRunner,
                immediateRequestDispatcher
        );

        // Register task runner as auth token ready listener for JWT auto-retry support
        try {
            IterableApi.getInstance().getAuthManager().addAuthTokenReadyListener(taskRunner);
        } catch (Exception e) {
            IterableLogger.w("OfflineRequestProcessor", "Failed to register auth token listener. " +
                    "Auto-retry on JWT failure will not work until AuthManager is available.");
        }
        taskRunner.start();
    }

    /**
     * Releases the persisted-task runner when the owning API client is disposed.
     */
    void dispose() {
        try {
            IterableApi.getInstance().getAuthManager().removeAuthTokenReadyListener(taskRunner);
        } catch (Exception e) {
            IterableLogger.w("OfflineRequestProcessor", "Failed to unregister auth token listener on dispose.");
        }
        taskRunner.dispose();
    }

    OfflineRequestProcessor(
            TaskScheduler scheduler,
            IterableTaskRunner iterableTaskRunner,
            IterableTaskStorage storage,
            HealthMonitor mockHealthMonitor,
            IterableRequestDispatcher immediateRequestDispatcher,
            IterableRemoteRetryConfig remoteRetryConfig,
            IterableApiClient.NetworkRetryPolicyProvider networkRetryPolicyProvider
    ) {
        taskRunner = iterableTaskRunner;
        taskScheduler = scheduler;
        taskStorage = storage;
        healthMonitor = mockHealthMonitor;
        this.immediateRequestDispatcher = immediateRequestDispatcher;
        this.networkRetryPolicyProvider = networkRetryPolicyProvider;
        this.remoteRetryConfig = remoteRetryConfig;
    }

    private void executeImmediately(@NonNull IterableApiRequest request) {
        request.setNetworkRetryPolicy(remoteRetryConfig.activeNetworkRetryPolicy(
                networkRetryPolicyProvider.getNetworkRetryPolicy()));
        immediateRequestDispatcher.execute(request);
    }

    @Override
    public void processGetRequest(@Nullable String apiKey, @NonNull String resourcePath, @NonNull JSONObject json, String authToken, @Nullable IterableHelper.IterableActionHandler onCallback) {
        IterableApiRequest request = new IterableApiRequest(apiKey, resourcePath, json, IterableApiRequest.GET, authToken, onCallback);
        executeImmediately(request);
    }

    @Override
    public void processGetRequest(@Nullable String apiKey, @NonNull String resourcePath, @NonNull JSONObject json, String authToken,  @Nullable IterableHelper.SuccessHandler onSuccess, @Nullable IterableHelper.FailureHandler onFailure) {
        IterableApiRequest request = new IterableApiRequest(apiKey, resourcePath, json, IterableApiRequest.GET, authToken, onSuccess, onFailure);
        executeImmediately(request);
    }

    @Override
    public void processPostRequest(@Nullable String apiKey, @NonNull String resourcePath, @NonNull JSONObject json, String authToken, @Nullable IterableHelper.SuccessHandler onSuccess, @Nullable IterableHelper.FailureHandler onFailure) {
        IterableApiRequest request = new IterableApiRequest(apiKey, resourcePath, json, IterableApiRequest.POST, authToken, onSuccess, onFailure);
        if (isRequestOfflineCompatible(request.resourcePath) && healthMonitor.canSchedule()) {
            request.setProcessorType(IterableApiRequest.ProcessorType.OFFLINE);
            // TaskScheduler sends this request directly if it cannot be stored.
            request.setRemoteRetryConfig(remoteRetryConfig);
            taskScheduler.scheduleTask(request, onSuccess, onFailure);
        } else {
            executeImmediately(request);
        }
    }

    @Override
    public void onLogout(Context context) {
        taskStorage.deleteAllTasks();
        taskRunner.clearRetryState();
    }

    boolean isRequestOfflineCompatible(String baseUrl) {
        return offlineApiSet.contains(baseUrl);
    }
}

class TaskScheduler implements IterableTaskRunner.TaskCompletedListener {
    static HashMap<String, IterableHelper.SuccessHandler> successCallbackMap = new HashMap<>();
    static HashMap<String, IterableHelper.FailureHandler> failureCallbackMap = new HashMap<>();
    private final IterableTaskStorage taskStorage;
    private final IterableTaskRunner taskRunner;
    private final IterableRequestDispatcher requestDispatcher;

    TaskScheduler(
            IterableTaskStorage taskStorage,
            IterableTaskRunner taskRunner,
            IterableRequestDispatcher requestDispatcher
    ) {
        this.taskStorage = taskStorage;
        this.taskRunner = taskRunner;
        this.requestDispatcher = requestDispatcher;
        taskRunner.addTaskCompletedListener(this);
    }

    void scheduleTask(IterableApiRequest request, @Nullable IterableHelper.SuccessHandler onSuccess, @Nullable IterableHelper.FailureHandler onFailure) {
        JSONObject serializedRequest = null;
        try {
            serializedRequest = request.toJSONObject();
        } catch (JSONException e) {
            IterableLogger.e("RequestProcessor", "Failed serializing the request for offline execution. Attempting to request the request now...");
            requestDispatcher.execute(request);
            return;
        }

        String taskId = taskStorage.createTask(request.resourcePath, IterableTaskType.API, serializedRequest.toString());
        if (taskId == null) {
            requestDispatcher.execute(request);
            return;
        }
        successCallbackMap.put(taskId, onSuccess);
        failureCallbackMap.put(taskId, onFailure);
    }

    @MainThread
    @Override
    public void onTaskCompleted(String taskId, IterableTaskRunner.TaskResult result, IterableApiResponse response) {
        IterableHelper.SuccessHandler onSuccess = successCallbackMap.get(taskId);
        IterableHelper.FailureHandler onFailure = failureCallbackMap.get(taskId);
        successCallbackMap.remove(taskId);
        failureCallbackMap.remove(taskId);
        if (response == null) {
            if (onFailure != null) {
                onFailure.onFailureResult(new IterableResponseObject.TerminalFailure("Offline task could not be processed",
                        null, null, null, IterableResponseObject.Category.SDK, false));
            }
        } else if (response.success) {
            if (onSuccess != null) {
                onSuccess.onSuccess(response.responseJson);
            }
        } else {
            if (onFailure != null) {
                onFailure.onFailureResult(storedTaskFailure(result, response));
            }
        }
    }

    // The subtype follows what the runner did with the task; the policy never deletes a task for running out of retries.
    @NonNull
    private static IterableResponseObject.Failure storedTaskFailure(IterableTaskRunner.TaskResult result,
                                                                    @NonNull IterableApiResponse response) {
        boolean kept = result == IterableTaskRunner.TaskResult.RETRY;
        // The runner keeps a 401 only when it pauses for a new JWT.
        IterableResponseObject.Category category = kept && response.responseCode == 401
                ? IterableResponseObject.Category.AUTH
                : IterableNetworkRetryClassifier.categoryOf(response);
        return IterableNetworkRetryClassifier.toFailure(response, kept, category, false);
    }
}
