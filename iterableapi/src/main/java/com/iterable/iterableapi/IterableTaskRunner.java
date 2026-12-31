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
import java.util.HashMap;
import java.util.Map;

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
    private static final long RETRY_INTERVAL_MILLIS = RETRY_INTERVAL_SECONDS * 1000L;
    private static final long NO_RETRY = -1L;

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

    private static final class RetryState {
        long burstStartMillis = -1;
        long holdUntilMillis;
        int attempts;
        boolean burstOver;
        boolean warned;
    }

    // Keyed by task id and confined to the handler thread; in memory only, so a new process gets a fresh burst.
    private final Map<String, RetryState> retryStates = new HashMap<>();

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

    void clearRetryState() {
        if (disposed) {
            return;
        }
        handler.post(retryStates::clear);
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

    private void scheduleRetry(long delayMillis) {
        if (disposed) {
            return;
        }
        handler.removeMessages(OPERATION_PROCESS_TASKS);
        handler.sendEmptyMessageDelayed(OPERATION_PROCESS_TASKS, delayMillis);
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

        if (retryPolicy != null) {
            RetryState held = retryStates.get(task.id);
            long holdMillis = held == null ? 0 : held.holdUntilMillis - requestDispatcher.elapsedRealtimeMillis();
            if (holdMillis > 0) {
                scheduleRetry(holdMillis);
                return;
            }
            // A late retry fire (deep sleep), the end of a 429 hold, or a runNow (a new event, or the
            // new token after a 401 pause) can land past the deadline: end the burst but still send
            // now, so the task isn't held another 60 s. The warning waits for the response code.
            if (held != null && held.burstStartMillis >= 0 && !held.burstOver
                    && new IterableNetworkRetryClassifier(retryPolicy).isPastDeadline(
                            held.burstStartMillis, requestDispatcher.elapsedRealtimeMillis())) {
                held.burstOver = true;
            }
        }

        if (!taskStorage.markTaskProcessingIfAvailable(task.id)) {
            runNow();
            return;
        }

        if (!taskStorage.isCreatedInThisProcess(task.id) && isQueuedForAnotherUser(task)) {
            IterableLogger.w(TAG, "Deleting stored task " + task.id + " without sending it: it was queued for a different user in an earlier app session");
            taskStorage.deleteTask(task.id);
            runNow();
            return;
        }

        if (retryPolicy != null) {
            RetryState state = retryStates.get(task.id);
            if (state == null) {
                state = new RetryState();
                retryStates.put(task.id, state);
            }
            state.attempts++;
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
        long retryDelayMillis = RETRY_INTERVAL_MILLIS;

        if (response != null) {
            if (response.success) {
                result = TaskResult.SUCCESS;
            } else if (autoRetry && isJwtFailure(response)) {
                IterableLogger.d(
                        TAG,
                        "JWT auth failure on task " + task.id
                                + ". Retaining task and pausing processing."
                );
                refundAttempt(task);
                IterableApi.getInstance().getAuthManager().setAuthTokenInvalid();
                isPausedForAuth = true;
                releaseOrForget(task);
                callTaskCompletedListeners(task.id, TaskResult.RETRY, response);
                finishDisposeIfNeeded();
                return;
            } else if (retryPolicy != null) {
                retryDelayMillis = gatedRetryDelayMillis(task, response, retryPolicy);
                if (retryDelayMillis != NO_RETRY) {
                    result = TaskResult.RETRY;
                }
            } else if (!isPermanentFailure(response)) {
                result = TaskResult.RETRY;
            }
        }

        callTaskCompletedListeners(task.id, result, response);
        if (result == TaskResult.RETRY) {
            releaseOrForget(task);
            scheduleRetry(retryDelayMillis);
        } else {
            retryStates.remove(task.id);
            taskStorage.deleteTask(task.id);
            runNow();
        }
        finishDisposeIfNeeded();
    }

    // deleteAllTasks may have wiped the claimed row mid-request; deleteTask drops the id it kept.
    @WorkerThread
    private void releaseOrForget(@NonNull IterableTask task) {
        if (!taskStorage.updateIsProcessing(task.id, false)) {
            taskStorage.deleteTask(task.id);
        }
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

    @WorkerThread
    private long gatedRetryDelayMillis(@NonNull IterableTask task, @NonNull IterableApiResponse response,
                                       @NonNull IterableNetworkRetryPolicy retryPolicy) {
        IterableNetworkRetryClassifier.OfflineAction action = IterableNetworkRetryClassifier.classifyOffline(response);
        if (action == IterableNetworkRetryClassifier.OfflineAction.DELETE) {
            return NO_RETRY;
        }
        if (response.responseCode == 429) {
            refundAttempt(task);
            RetryState limited = retryStates.get(task.id);
            if (limited != null) {
                limited.holdUntilMillis = requestDispatcher.elapsedRealtimeMillis() + RETRY_INTERVAL_MILLIS;
            }
            return RETRY_INTERVAL_MILLIS;
        }
        RetryState state = retryStates.get(task.id);
        if (action == IterableNetworkRetryClassifier.OfflineAction.KEEP_BURST && state != null && !state.burstOver) {
            long now = requestDispatcher.elapsedRealtimeMillis();
            if (state.burstStartMillis < 0) {
                state.burstStartMillis = now;
                state.attempts = 1;
            }
            IterableNetworkRetryClassifier classifier = new IterableNetworkRetryClassifier(retryPolicy);
            if (classifier.shouldRetry(IterableNetworkRetryClassifier.Outcome.RETRIABLE, state.attempts,
                    state.burstStartMillis, now)) {
                return classifier.delayMillis();
            }
            state.burstOver = true;
        }
        if (state != null) {
            warnOnce(task, state, "response code " + response.responseCode);
        }
        return RETRY_INTERVAL_MILLIS;
    }

    @WorkerThread
    private void warnOnce(@NonNull IterableTask task, @NonNull RetryState state, @NonNull String detail) {
        if (state.warned) {
            return;
        }
        state.warned = true;
        String reason = state.burstOver ? "retry burst exhausted, retrying every 60 s"
                : "stays queued on the 60 s cadence without a retry burst";
        IterableLogger.w(TAG, "Offline task " + task.id + " (" + task.name + ") " + reason + ", " + detail);
    }

    @WorkerThread
    private void refundAttempt(@NonNull IterableTask task) {
        RetryState state = retryStates.get(task.id);
        if (state != null && state.attempts > 0) {
            state.attempts--;
        }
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
        retryStates.clear();
        networkThread.quitSafely();
    }
}
