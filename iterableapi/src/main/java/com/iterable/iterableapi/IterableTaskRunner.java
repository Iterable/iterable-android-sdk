package com.iterable.iterableapi;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;

class IterableTaskRunner implements IterableTaskStorage.TaskCreatedListener, Handler.Callback, IterableNetworkConnectivityManager.IterableNetworkMonitorListener, IterableActivityMonitor.AppStateCallback, IterableAuthManager.AuthTokenReadyListener {
    private static final String TAG = "IterableTaskRunner";
    private IterableTaskStorage taskStorage;
    private IterableActivityMonitor activityMonitor;
    private IterableNetworkConnectivityManager networkConnectivityManager;
    private HealthMonitor healthMonitor;
    private ApiEndpointClassification classification;
    private final IterableRequestDispatcher requestDispatcher;
    private final IterableRemoteRetryConfig remoteRetryConfig;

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

    IterableTaskRunner(IterableTaskStorage taskStorage,
                       IterableActivityMonitor activityMonitor,
                       IterableNetworkConnectivityManager networkConnectivityManager,
                       HealthMonitor healthMonitor,
                       ApiEndpointClassification classification,
                       IterableRequestDispatcher requestDispatcher,
                       IterableRemoteRetryConfig remoteRetryConfig) {
        this.taskStorage = taskStorage;
        this.activityMonitor = activityMonitor;
        this.networkConnectivityManager = networkConnectivityManager;
        this.healthMonitor = healthMonitor;
        this.classification = classification;
        this.requestDispatcher = requestDispatcher;
        this.remoteRetryConfig = remoteRetryConfig;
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
        handler.removeCallbacksAndMessages(OPERATION_PROCESS_TASKS);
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

        IterableTask task = getNextActionableTask(autoRetry);
        if (task != null) {
            processTask(task, autoRetry);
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
    private void processTask(@NonNull IterableTask task, boolean autoRetry) {
        if (disposed || task.taskType != IterableTaskType.API) {
            return;
        }

        if (!taskStorage.markTaskProcessingIfAvailable(task.id)) {
            runNow();
            return;
        }

        if (isQueuedForAnotherUser(task)) {
            IterableLogger.w(TAG, "Deleting stored task " + task.id + " without sending it: it was queued for a different user");
            callTaskCompletedListeners(task.id, TaskResult.FAILURE,
                    IterableApiResponse.failure(0, "", null, "Request was queued for a different user"));
            taskStorage.deleteTask(task.id);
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
                            handleTaskResponse(task, autoRetry, response))
            );
        } catch (Exception e) {
            IterableLogger.e(TAG, "Error while processing request task", e);
            healthMonitor.onDBError();
            handleTaskResponse(task, autoRetry, null);
        }
    }

    @WorkerThread
    private void handleTaskResponse(
            @NonNull IterableTask task,
            boolean autoRetry,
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
            } else if (!isPermanentFailure(response)) {
                result = TaskResult.RETRY;
            }
        }

        callTaskCompletedListeners(task.id, result, response);
        if (result == TaskResult.RETRY) {
            taskStorage.updateIsProcessing(task.id, false);
            scheduleRetry();
        } else {
            taskStorage.deleteTask(task.id);
            runNow();
        }
        finishDisposeIfNeeded();
    }

    // Sending would get a 401 that keeps this row at the head of the queue. Matches the server's
    // check: email ignoring case and spaces, userId exact; the other identifier kind is left to it.
    private boolean isQueuedForAnotherUser(IterableTask task) {
        IterableApi api = IterableApi.getInstance();
        if (api.config.authHandler == null) {
            return false;
        }
        try {
            JSONObject data = new JSONObject(task.data).getJSONObject("data");
            JSONObject user = data.optJSONObject(IterableConstants.KEY_USER);
            JSONObject identity = user != null ? user : data;
            String email = api.getEmail();
            if (email != null) {
                return !identity.isNull(IterableConstants.KEY_EMAIL)
                        && !identity.getString(IterableConstants.KEY_EMAIL).trim().equalsIgnoreCase(email.trim());
            }
            String userId = api.getUserId();
            // With only the unknown id restored, a row may still belong to the known user whose token was loaded.
            if (identity.isNull(IterableConstants.KEY_USER_ID) || userId == null) {
                return false;
            }
            String unknownUserId = api._userIdUnknown;
            String rowUserId = identity.getString(IterableConstants.KEY_USER_ID);
            return !rowUserId.equals(userId) && !rowUserId.equals(unknownUserId);
        } catch (Exception e) {
            return false;
        }
    }

    JSONObject getTaskDataWithDate(IterableTask task) {
        try {
            JSONObject jsonData = new JSONObject(task.data);
            jsonData.getJSONObject("data").put(IterableConstants.KEY_CREATED_AT, task.createdAt / 1000);
            return jsonData;
        } catch (JSONException e) {
            e.printStackTrace();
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
