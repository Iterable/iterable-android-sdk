package com.iterable.iterableapi;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

class IterableTaskRunner implements IterableTaskStorage.TaskCreatedListener, Handler.Callback, IterableNetworkConnectivityManager.IterableNetworkMonitorListener, IterableActivityMonitor.AppStateCallback, IterableAuthManager.AuthTokenReadyListener {
    private static final String TAG = "IterableTaskRunner";
    private IterableTaskStorage taskStorage;
    private IterableActivityMonitor activityMonitor;
    private IterableNetworkConnectivityManager networkConnectivityManager;
    private HealthMonitor healthMonitor;
    private ApiEndpointClassification classification;
    private final IterableRequestDispatcher requestDispatcher;
    private final IterableRemoteRetryConfig remoteRetryConfig;
    private final IterableApiClient.NetworkRetryPolicyProvider networkRetryPolicyProvider;

    private static final int RETRY_INTERVAL_SECONDS = 60;

    private static final int OPERATION_PROCESS_TASKS = 100;

    private final HandlerThread networkThread = new HandlerThread("NetworkThread");
    Handler handler;
    private volatile boolean requestInFlight;
    private volatile boolean disposed;

    enum TaskResult {
        SUCCESS, FAILURE, RETRY
    }

    interface TaskCompletedListener {
        @MainThread
        void onTaskCompleted(String taskId, TaskResult result, IterableApiResponse response);
    }

    private ArrayList<TaskCompletedListener> taskCompletedListeners = new ArrayList<>();

    // Tracks whether processing is paused due to a JWT auth failure
    private volatile boolean isPausedForAuth = false;

    // Confined to the handler thread.
    private final Set<String> warnedTaskIds = new HashSet<>();

    IterableTaskRunner(IterableTaskStorage taskStorage,
                       IterableActivityMonitor activityMonitor,
                       IterableNetworkConnectivityManager networkConnectivityManager,
                       HealthMonitor healthMonitor,
                       ApiEndpointClassification classification,
                       IterableRequestDispatcher requestDispatcher,
                       IterableRemoteRetryConfig remoteRetryConfig,
                       IterableApiClient.NetworkRetryPolicyProvider networkRetryPolicyProvider) {
        this.taskStorage = taskStorage;
        this.activityMonitor = activityMonitor;
        this.networkConnectivityManager = networkConnectivityManager;
        this.healthMonitor = healthMonitor;
        this.classification = classification;
        this.requestDispatcher = requestDispatcher;
        this.remoteRetryConfig = remoteRetryConfig;
        this.networkRetryPolicyProvider = networkRetryPolicyProvider;
        networkThread.start();
        handler = new Handler(networkThread.getLooper(), this);
        taskStorage.addTaskCreatedListener(this);
        networkConnectivityManager.addNetworkListener(this);
        activityMonitor.addCallback(this);
    }

    void addTaskCompletedListener(TaskCompletedListener listener) {
        taskCompletedListeners.add(listener);
    }

    void start() {
        runNow();
    }

    void removeTaskCompletedListener(TaskCompletedListener listener) {
        taskCompletedListeners.remove(listener);
    }

    void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        taskStorage.removeTaskCreatedListener(this);
        networkConnectivityManager.removeNetworkListener(this);
        activityMonitor.removeCallback(this);
        handler.post(() -> {
            handler.removeCallbacksAndMessages(null);
            if (!requestInFlight) {
                finishDispose();
            }
        });
    }

    @Override
    public void onTaskCreated(IterableTask iterableTask) {
        runNow();
    }

    @Override
    public void onNetworkConnected() {
        runNow();
    }

    @Override
    public void onNetworkDisconnected() {

    }

    @Override
    public void onSwitchToForeground() {
        runNow();
    }

    @Override
    public void onSwitchToBackground() {

    }

    @Override
    public void onAuthTokenReady() {
        isPausedForAuth = false;
        runNow();
    }

    private synchronized void runNow() {
        if (disposed) {
            return;
        }
        handler.removeMessages(OPERATION_PROCESS_TASKS);
        handler.sendEmptyMessage(OPERATION_PROCESS_TASKS);
    }

    private void scheduleRetry() {
        if (disposed) {
            return;
        }
        handler.removeMessages(OPERATION_PROCESS_TASKS);
        handler.sendEmptyMessageDelayed(OPERATION_PROCESS_TASKS, RETRY_INTERVAL_SECONDS * 1000);
    }

    @WorkerThread
    @Override
    public boolean handleMessage(@NonNull Message msg) {
        if (msg.what == OPERATION_PROCESS_TASKS) {
            processTasks();
            return true;
        }
        return false;
    }

    @WorkerThread
    private void processTasks() {
        if (disposed || requestInFlight) {
            return;
        }

        if (!activityMonitor.isInForeground()) {
            IterableLogger.d(TAG, "App not in foreground, skipping processing tasks");
            return;
        }

        if (!healthMonitor.canProcess()) {
            return;
        }

        boolean autoRetry = remoteRetryConfig.isAutoRetryEnabled();

        if (!networkConnectivityManager.isConnected()) {
            return;
        }

        IterableNetworkRetryPolicy retryPolicy = autoRetry
                ? remoteRetryConfig.activeNetworkRetryPolicy(networkRetryPolicyProvider.getNetworkRetryPolicy())
                : null;
        IterableTask task = getNextActionableTask(autoRetry);
        if (task != null) {
            processTask(task, autoRetry, retryPolicy);
        }
    }

    private IterableTask getNextActionableTask(boolean autoRetry) {
        boolean authBlocked = isPausedForAuth ||
                (autoRetry && !IterableApi.getInstance().getAuthManager().isAuthTokenReady());
        if (!authBlocked) {
            return taskStorage.getNextScheduledTask();
        }
        return taskStorage.getNextScheduledTaskNotRequiringJwt(classification);
    }

    void setIsPausedForAuth(boolean paused) {
        this.isPausedForAuth = paused;
    }

    @WorkerThread
    private void processTask(@NonNull IterableTask task, boolean autoRetry, @Nullable IterableNetworkRetryPolicy retryPolicy) {
        if (disposed) {
            return;
        }

        if (task.id == null || task.taskType != IterableTaskType.API) {
            IterableLogger.e(TAG, "Dropping corrupt offline task: id=" + task.id + ", type=" + task.taskType);
            taskStorage.deleteTask(task.id);
            if (task.id != null) {
                callTaskCompletedListeners(task.id, TaskResult.FAILURE, null);
            }
            runNow();
            return;
        }

        if (!taskStorage.markTaskProcessingIfAvailable(task.id)) {
            runNow();
            return;
        }

        try {
            // Use the current live auth token instead of the stale one stored in the DB.
            // The token in the DB was captured at queue time and may have since expired.
            String currentAuthToken = IterableApi.getInstance().getAuthToken();
            IterableApiRequest request = IterableApiRequest.fromJSON(
                    getTaskDataWithDate(task),
                    currentAuthToken,
                    null,
                    null
            );
            request.setProcessorType(IterableApiRequest.ProcessorType.OFFLINE);
            request.setRemoteRetryConfig(remoteRetryConfig);
            requestInFlight = true;
            requestDispatcher.executeForResponse(
                    request,
                    response -> handler.post(() ->
                            handleTaskResponse(task, autoRetry, retryPolicy, response))
            );
        } catch (Exception e) {
            IterableLogger.e(TAG, "Error while processing request task", e);
            handleTaskResponse(task, autoRetry, retryPolicy, null);
        }
    }

    @WorkerThread
    private void handleTaskResponse(
            @NonNull IterableTask task,
            boolean autoRetry,
            @Nullable IterableNetworkRetryPolicy retryPolicy,
            IterableApiResponse response
    ) {
        requestInFlight = false;
        TaskResult result = TaskResult.FAILURE;

        if (response != null) {
            if (response.success) {
                result = TaskResult.SUCCESS;
            } else if (autoRetry && isJwtFailure(response)) {
                IterableLogger.d(
                        TAG,
                        "JWT auth failure on task " + task.id
                                + ". Retaining task and pausing processing."
                );
                IterableApi.getInstance().getAuthManager().setAuthTokenInvalid();
                isPausedForAuth = true;
                taskStorage.updateIsProcessing(task.id, false);
                callTaskCompletedListeners(task.id, TaskResult.RETRY, response);
                finishDisposeIfNeeded();
                return;
            } else if (retryPolicy != null) {
                result = gatedFailureResult(task, response);
            } else if (!isPermanentFailure(response)) {
                result = TaskResult.RETRY;
            }
        }

        callTaskCompletedListeners(task.id, result, response);
        if (result == TaskResult.RETRY) {
            taskStorage.updateIsProcessing(task.id, false);
            scheduleRetry();
        } else {
            warnedTaskIds.remove(task.id);
            taskStorage.deleteTask(task.id);
            runNow();
        }
        finishDisposeIfNeeded();
    }

    @WorkerThread
    private TaskResult gatedFailureResult(@NonNull IterableTask task, @NonNull IterableApiResponse response) {
        IterableNetworkRetryClassifier.OfflineAction action = IterableNetworkRetryClassifier.classifyOffline(response);
        if (action == IterableNetworkRetryClassifier.OfflineAction.DELETE) {
            return TaskResult.FAILURE;
        }
        if (action == IterableNetworkRetryClassifier.OfflineAction.KEEP_NO_BURST
                && response.responseCode != 429 && warnedTaskIds.add(task.id)) {
            IterableLogger.w(TAG, "Offline task " + task.id + " (" + task.name
                    + ") stays queued on the 60 s cadence without a retry burst, response code " + response.responseCode);
        }
        return TaskResult.RETRY;
    }

    JSONObject getTaskDataWithDate(IterableTask task) {
        try {
            JSONObject jsonData = new JSONObject(task.data);
            jsonData.getJSONObject("data").put(IterableConstants.KEY_CREATED_AT, task.createdAt / 1000);
            return jsonData;
        } catch (JSONException e) {
            IterableLogger.e(TAG, "Unreadable offline task " + task.id + ": " + e.getClass().getSimpleName());
        }
        return null;
    }

    /**
     * Returns true for permanent client errors that should NOT be retried.
     * 4xx (except 401 JWT handled above, and 429 rate limit) are permanent.
     * 5xx, network errors (responseCode 0), timeouts, and connection failures are transient.
     */
    private boolean isPermanentFailure(IterableApiResponse response) {
        int code = response.responseCode;
        if (code == 0) {
            // No HTTP status — network-level error (timeout, DNS, connection reset). Transient.
            return false;
        }
        if (code == 429) {
            // Rate limit — server asking us to retry later. Transient.
            return false;
        }
        return code >= 400 && code < 500;
    }

    /**
     * Checks if the response indicates a JWT authentication failure (401).
     * In the offline processing context, the API key is known to be valid (the task was
     * queued with it), so any 401 response is a JWT auth error.
     */
    private boolean isJwtFailure(IterableApiResponse response) {
        return response.responseCode == 401;
    }

    @WorkerThread
    private void callTaskCompletedListeners(final String taskId, final TaskResult result, final IterableApiResponse response) {
        for (final TaskCompletedListener listener : new ArrayList<>(taskCompletedListeners)) {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    listener.onTaskCompleted(taskId, result, response);
                }
            });
        }
    }

    @WorkerThread
    private void finishDisposeIfNeeded() {
        if (disposed && !requestInFlight) {
            finishDispose();
        }
    }

    @WorkerThread
    private void finishDispose() {
        handler.removeCallbacksAndMessages(null);
        taskCompletedListeners.clear();
        networkThread.quitSafely();
    }
}
