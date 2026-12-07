package com.iterable.iterableapi;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import androidx.core.app.RemoteInput;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

class IterablePushNotificationUtil {
    private static volatile PendingAction pendingAction = null;
    private static final String TAG = "IterablePushNotificationUtil";
    private static final int MAX_HELD_PUSH_OPENS = 10;
    private static final long HELD_PUSH_OPEN_TTL_MS = 24 * 60 * 60 * 1000L;
    private static final List<HeldPushOpen> heldPushOpens = new ArrayList<>();
    private static int droppedOverLimit = 0;

    static void clearPendingAction() {
        pendingAction = null;
        synchronized (heldPushOpens) {
            heldPushOpens.clear();
            droppedOverLimit = 0;
        }
    }

    static boolean hasPendingAction() {
        return pendingAction != null;
    }

    static boolean processPendingAction(Context context) {
        sendHeldPushOpens();
        PendingAction action = pendingAction;
        if (action == null) {
            return false;
        }
        boolean initialized = IterableApi.sharedInstance._apiKey != null;
        IterableActionRunner.ActionDispatchResult result = dispatchPendingAction(context, action);
        // Handlers are only configured by initialize(), so before it a NOT_HANDLED action is kept for the init replay.
        boolean consumed = result != IterableActionRunner.ActionDispatchResult.NOT_HANDLED || initialized;
        synchronized (heldPushOpens) {
            if (consumed && pendingAction == action) {
                pendingAction = null;
            }
        }
        return result == IterableActionRunner.ActionDispatchResult.HANDLED;
    }

    private static IterableActionRunner.ActionDispatchResult dispatchPendingAction(Context context, PendingAction action) {
        // Automatic tracking
        IterableApi.sharedInstance.setPayloadData(action.intent);
        IterableApi.sharedInstance.setNotificationData(action.notificationData);
        if (action.openTracked.compareAndSet(false, true)) {
            trackPushOpenWhenIdentified(new HeldPushOpen(action.notificationData, action.dataFields));
        }

        return IterableActionRunner.dispatchAction(context, action.iterableAction, IterableActionSource.PUSH);
    }

    // Without an API key, a user, or an unexpired JWT in an authHandler app, the open gets a 401/400 that is never retried.
    private static boolean canSendPushOpen() {
        IterableApi api = IterableApi.sharedInstance;
        boolean hasUser = api.isInitialized() || (api._apiKey != null && api._userIdUnknown != null);
        return hasUser && (api.config.authHandler == null || IterableAuthManager.isUnexpired(api.getAuthToken()));
    }

    // Between a JWT login and the merge, opens carry the unknown user ID but the known user's JWT, which the server rejects.
    private static boolean jwtWouldRejectUnknownUserId() {
        IterableApi api = IterableApi.sharedInstance;
        return api.config.authHandler != null && api.getEmail() == null && api._userIdUnknown != null
                && api.getUserId() != null && !api._userIdUnknown.equals(api.getUserId());
    }

    private static void trackPushOpenWhenIdentified(HeldPushOpen open) {
        synchronized (heldPushOpens) {
            if (!canSendPushOpen()) {
                holdPushOpen(open);
                return;
            }
        }
        open.send();
    }

    private static void holdPushOpen(HeldPushOpen open) {
        if (heldPushOpens.size() >= MAX_HELD_PUSH_OPENS) {
            droppedOverLimit++;
            IterableLogger.w(TAG, "Dropping held push open, too many held: " + heldPushOpens.remove(0).messageId);
        }
        heldPushOpens.add(open);
        IterableLogger.d(TAG, "Holding push open until the SDK has an API key and a user: " + open.messageId);
    }

    private static void requeueHeldPushOpens(List<HeldPushOpen> unsent) {
        List<HeldPushOpen> heldDuringFlush = new ArrayList<>(heldPushOpens);
        heldPushOpens.clear();
        for (HeldPushOpen open : unsent) {
            holdPushOpen(open);
        }
        for (HeldPushOpen open : heldDuringFlush) {
            holdPushOpen(open);
        }
    }

    static void sendHeldPushOpens() {
        List<HeldPushOpen> held;
        int overLimit;
        synchronized (heldPushOpens) {
            if (heldPushOpens.isEmpty() || !canSendPushOpen()) {
                return;
            }
            held = new ArrayList<>(heldPushOpens);
            heldPushOpens.clear();
            overLimit = droppedOverLimit;
            droppedOverLimit = 0;
        }
        long now = IterableUtil.currentTimeMillis();
        int sent = 0;
        int expired = 0;
        int mismatched = 0;
        for (int i = 0; i < held.size(); i++) {
            HeldPushOpen open = held.get(i);
            if (now - open.heldAtMillis > HELD_PUSH_OPEN_TTL_MS) {
                expired++;
                IterableLogger.w(TAG, "Dropping held push open older than 24 hours: " + open.messageId);
                continue;
            }
            synchronized (heldPushOpens) {
                if (!canSendPushOpen()) {
                    requeueHeldPushOpens(held.subList(i, held.size()));
                    break;
                }
            }
            if (jwtWouldRejectUnknownUserId()) {
                mismatched++;
                IterableLogger.w(TAG, "Dropping held push open, the unknown user ID does not match the logged-in user's JWT: " + open.messageId);
                continue;
            }
            sent++;
            try {
                open.send();
            } catch (Exception e) {
                IterableLogger.e(TAG, "Failed to send held push open: " + open.messageId, e);
            }
        }
        String summary = "Flushed held push opens: " + sent + " sent, " + overLimit + " dropped over the limit of "
                + MAX_HELD_PUSH_OPENS + ", " + expired + " dropped after 24 hours, " + mismatched + " dropped for a JWT mismatch";
        if (overLimit + expired + mismatched > 0) {
            IterableLogger.w(TAG, summary);
        } else {
            IterableLogger.d(TAG, summary);
        }
    }

    static void handlePushAction(Context context, Intent intent) {
        if (intent.getExtras() == null) {
            IterableLogger.e(TAG, "handlePushAction: extras == null, can't handle push action");
            return;
        }

        // Initialize minimal context for push handling if SDK hasn't been fully initialized.
        // This ensures custom actions can be processed even when the app is in the background
        // and the SDK hasn't been initialized yet (e.g., openApp=false scenarios).
        IterableApi.initializeForPush(context);

        IterableNotificationData notificationData = new IterableNotificationData(intent.getExtras());
        String actionIdentifier = intent.getStringExtra(IterableConstants.ITERABLE_DATA_ACTION_IDENTIFIER);
        IterableAction action = null;
        JSONObject dataFields = new JSONObject();

        boolean openApp = true;

        if (actionIdentifier != null) {
            try {
                if (actionIdentifier.equals(IterableConstants.ITERABLE_ACTION_DEFAULT)) {
                    // Default action (click on a push)
                    dataFields.put(IterableConstants.ITERABLE_DATA_ACTION_IDENTIFIER, IterableConstants.ITERABLE_ACTION_DEFAULT);
                    action = notificationData.getDefaultAction();
                    if (action == null) {
                        action = getLegacyDefaultActionFromPayload(intent.getExtras());
                    }
                } else {
                    dataFields.put(IterableConstants.ITERABLE_DATA_ACTION_IDENTIFIER, actionIdentifier);
                    IterableNotificationData.Button button = notificationData.getActionButton(actionIdentifier);
                    action = button.action;
                    openApp = button.openApp;

                    if (button.buttonType.equals(IterableNotificationData.Button.BUTTON_TYPE_TEXT_INPUT)) {
                        Bundle results = RemoteInput.getResultsFromIntent(intent);
                        if (results != null) {
                            String userInput = results.getString(IterableConstants.USER_INPUT);
                            if (userInput != null) {
                                dataFields.putOpt(IterableConstants.KEY_USER_TEXT, userInput);
                                action.userInput = userInput;
                            }
                        }
                    }
                }
            } catch (JSONException e) {
                IterableLogger.e(TAG, "Encountered an exception while trying to handle the push action", e);
            }
        }
        synchronized (heldPushOpens) {
            pendingAction = new PendingAction(intent, notificationData, action, openApp, dataFields);
        }

        boolean handled = false;
        if (IterableApi.getInstance().getMainActivityContext() != null) {
            handled = processPendingAction(context);
        }

        // Open the launcher activity if the action was not handled by anything, and openApp is true
        if (openApp && !handled) {
            Intent launcherIntent = IterableNotificationHelper.getMainActivityIntent(context);
            launcherIntent.putExtras(intent.getExtras());
            launcherIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (launcherIntent.resolveActivity(context.getPackageManager()) != null) {
                context.startActivity(launcherIntent);
            }
        }
    }

    private static IterableAction getLegacyDefaultActionFromPayload(Bundle extras) {
        try {
            if (extras.containsKey(IterableConstants.ITERABLE_DATA_DEEP_LINK_URL)) {
                JSONObject actionJson = new JSONObject();
                actionJson.put("type", IterableAction.ACTION_TYPE_OPEN_URL);
                actionJson.put("data", extras.getString(IterableConstants.ITERABLE_DATA_DEEP_LINK_URL));
                return IterableAction.from(actionJson);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    private static class PendingAction {
        Intent intent;
        IterableNotificationData notificationData;
        IterableAction iterableAction;
        boolean openApp;
        JSONObject dataFields;
        final AtomicBoolean openTracked = new AtomicBoolean();

        PendingAction(Intent intent, IterableNotificationData notificationData, IterableAction iterableAction, boolean openApp, JSONObject dataFields) {
            this.intent = intent;
            this.notificationData = notificationData;
            this.iterableAction = iterableAction;
            this.openApp = openApp;
            this.dataFields = dataFields;
        }
    }

    private static class HeldPushOpen {
        final int campaignId;
        final int templateId;
        final String messageId;
        final JSONObject dataFields;
        final long heldAtMillis = IterableUtil.currentTimeMillis();

        HeldPushOpen(IterableNotificationData notificationData, JSONObject dataFields) {
            this.campaignId = notificationData.getCampaignId();
            this.templateId = notificationData.getTemplateId();
            this.messageId = notificationData.getMessageId();
            this.dataFields = dataFields;
        }

        void send() {
            IterableApi.sharedInstance.trackPushOpen(campaignId, templateId, messageId, dataFields);
        }
    }

    static void dismissNotificationPanel(Context context) {
        // On Android 12 and above, ACTION_CLOSE_SYSTEM_DIALOGS is deprecated and requires system permission
        // The notification shade will automatically close when launching an activity, so we don't need to do anything
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
            try {
                context.sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
            } catch (SecurityException e) {
                IterableLogger.w(TAG, e.getLocalizedMessage());
            }
        }
    }

    static void dismissNotification(Context context, Intent notificationIntent) {
        // Dismiss the notification
        int requestCode = notificationIntent.getIntExtra(IterableConstants.REQUEST_CODE, 0);
        NotificationManager mNotificationManager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        mNotificationManager.cancel(requestCode);
    }
}
