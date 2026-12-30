package com.iterable.iterableapi;

import static junit.framework.Assert.assertEquals;
import static junit.framework.Assert.assertFalse;
import static junit.framework.Assert.assertNotNull;
import static junit.framework.Assert.assertNull;
import static org.robolectric.Shadows.shadowOf;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;

import androidx.work.Data;
import androidx.work.ForegroundInfo;
import androidx.work.testing.TestListenableWorkerBuilder;

import com.google.firebase.messaging.RemoteMessage;

import org.junit.Test;
import org.robolectric.annotation.Config;

// WorkManager calls getForegroundInfo() before doWork() for expedited work only below API 31.
@Config(sdk = {26, 27, 28, 30})
public class IterableNotificationChannelImportanceTest extends BaseTest {

    private static final int IMAGE_PUSH_NOTIFICATION_ID = Math.abs("abc123imagepush".hashCode());
    private static final int REGULAR_PUSH_NOTIFICATION_ID = Math.abs("123456789abcdef".hashCode());

    @Test
    public void imagePushFirst_workerForegroundInfo_usesLowPlaceholderChannelAndLeavesDefaultChannelAbsent() throws Exception {
        ForegroundInfo foregroundInfo = newImagePushWorker(getContext()).getForegroundInfo();

        String foregroundChannelId = foregroundInfo.getNotification().getChannelId();
        assertFalse("The foreground notification should not use the default channel",
                getContext().getPackageName().equals(foregroundChannelId));
        NotificationChannel placeholder = getNotificationManager().getNotificationChannel(foregroundChannelId);
        assertNotNull("The foreground notification's channel should exist", placeholder);
        assertEquals(getContext().getString(R.string.iterable_push_processing_channel_name), placeholder.getName().toString());
        assertEquals(NotificationManager.IMPORTANCE_LOW, placeholder.getImportance());
        assertFalse(placeholder.canShowBadge());

        assertNull("Foreground preparation should not create the default channel", getDefaultChannel());
    }

    @Test
    public void channelNameOverride_placeholderChannelUsesOverriddenName() throws Exception {
        ForegroundInfo foregroundInfo = newImagePushWorker(withChannelNameOverride("Traitement")).getForegroundInfo();

        NotificationChannel placeholder = getNotificationManager()
                .getNotificationChannel(foregroundInfo.getNotification().getChannelId());
        assertEquals("Traitement", placeholder.getName().toString());
    }

    @Test
    public void blankChannelNameOverride_placeholderChannelUsesFallbackName() throws Exception {
        ForegroundInfo foregroundInfo = newImagePushWorker(withChannelNameOverride(" ")).getForegroundInfo();

        NotificationChannel placeholder = getNotificationManager()
                .getNotificationChannel(foregroundInfo.getNotification().getChannelId());
        assertEquals("Push notification processing", placeholder.getName().toString());
    }

    @Test
    public void imagePushFirst_thenRegularPush_defaultChannelIsHigh() throws Exception {
        newImagePushWorker(getContext()).getForegroundInfo();

        IterableFirebaseMessagingService.handleMessageReceived(getContext(), regularPush());

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_HIGH);
    }

    @Test
    public void imagePushFirst_fullWorkerRun_defaultChannelIsHigh() throws Exception {
        runImagePushLikeWorkManagerBelowApi31();

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_HIGH);
    }

    @Test
    public void imagePushFirst_badgingOff_defaultChannelIsHigh() throws Exception {
        Bundle metaData = new Bundle();
        metaData.putBoolean(IterableConstants.NOTIFICAION_BADGING, false);
        shadowOf(getContext().getPackageManager())
                .getInternalMutablePackageInfo(getContext().getPackageName())
                .applicationInfo.metaData = metaData;

        runImagePushLikeWorkManagerBelowApi31();

        assertFalse(getDefaultChannel().canShowBadge());
        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_HIGH);
    }

    @Test
    public void imagePushFirst_thenRemoteSoundNamedLikeProcessingChannel_soundPushIsOnHighChannel() throws Exception {
        IterableNotificationWorker worker = newImagePushWorker(getContext());
        String foregroundChannelId = worker.getForegroundInfo().getNotification().getChannelId();
        worker.doWork();

        IterableFirebaseMessagingService.handleMessageReceived(getContext(),
                regularPush("https://example.com/iterable_push_processing.wav"));

        StatusBarNotification posted = getActiveNotification(REGULAR_PUSH_NOTIFICATION_ID);
        assertNotNull("The sound push should have been posted", posted);
        String soundChannelId = posted.getNotification().getChannelId();
        assertFalse("The sound push should not use the processing channel", foregroundChannelId.equals(soundChannelId));
        assertEquals(NotificationManager.IMPORTANCE_HIGH,
                getNotificationManager().getNotificationChannel(soundChannelId).getImportance());
    }

    // API 25 has no channel API to query, so this only guards against touching NotificationChannel there.
    @Test
    @Config(sdk = 25)
    public void belowApi26_workerForegroundInfo_doesNotThrow() throws Exception {
        newImagePushWorker(getContext()).getForegroundInfo();
    }

    @Test
    public void guard_regularPushFirst_defaultChannelIsHigh() throws Exception {
        IterableFirebaseMessagingService.handleMessageReceived(getContext(), regularPush());

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_HIGH);
    }

    @Test
    public void guard_existingHighChannel_imagePush_importanceUnchanged() throws Exception {
        IterableFirebaseMessagingService.handleMessageReceived(getContext(), regularPush());
        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_HIGH);

        runImagePushLikeWorkManagerBelowApi31();

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_HIGH);
    }

    @Test
    public void guard_existingLowChannel_pushesArrive_importanceNotRaised() throws Exception {
        getNotificationManager().createNotificationChannel(new NotificationChannel(
                getContext().getPackageName(), "Renamed by user", NotificationManager.IMPORTANCE_LOW));

        runImagePushLikeWorkManagerBelowApi31();
        IterableFirebaseMessagingService.handleMessageReceived(getContext(), regularPush());

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_LOW);
    }

    private void runImagePushLikeWorkManagerBelowApi31() throws Exception {
        IterableNotificationWorker worker = newImagePushWorker(getContext());
        worker.getForegroundInfo();
        worker.doWork();
        StatusBarNotification imagePush = getActiveNotification(IMAGE_PUSH_NOTIFICATION_ID);
        assertNotNull("The image push should have been posted", imagePush);
        assertEquals(getContext().getPackageName(), imagePush.getNotification().getChannelId());
    }

    private StatusBarNotification getActiveNotification(int id) {
        for (StatusBarNotification notification : getNotificationManager().getActiveNotifications()) {
            if (notification.getId() == id) {
                return notification;
            }
        }
        return null;
    }

    private IterableNotificationWorker newImagePushWorker(Context context) throws Exception {
        Bundle extras = new Bundle();
        extras.putString(IterableConstants.ITERABLE_DATA_KEY,
                IterableTestUtils.getImagePushPayload(IterableTestUtils.getUnreachableUrl()));
        extras.putString(IterableConstants.ITERABLE_DATA_BODY, "Image push");
        Data inputData = IterableNotificationWorker.createInputData(extras);
        return TestListenableWorkerBuilder
                .from(context, IterableNotificationWorker.class)
                .setInputData(inputData)
                .build();
    }

    private Context withChannelNameOverride(String name) {
        Context base = getContext();
        Resources baseResources = base.getResources();
        Resources resources = new Resources(baseResources.getAssets(),
                baseResources.getDisplayMetrics(), baseResources.getConfiguration()) {
            @Override
            public String getString(int id) {
                return id == R.string.iterable_push_processing_channel_name ? name : super.getString(id);
            }
        };
        return new ContextWrapper(base) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public Resources getResources() {
                return resources;
            }
        };
    }

    private RemoteMessage regularPush() throws Exception {
        return regularPush(null);
    }

    private RemoteMessage regularPush(String sound) throws Exception {
        RemoteMessage.Builder builder = new RemoteMessage.Builder("test@gcm.googleapis.com");
        builder.addData(IterableConstants.ITERABLE_DATA_KEY,
                IterableTestUtils.getResourceString("push_payload_custom_action.json"));
        builder.addData(IterableConstants.ITERABLE_DATA_BODY, "Regular push");
        if (sound != null) {
            builder.addData(IterableConstants.ITERABLE_DATA_SOUND, sound);
        }
        return builder.build();
    }

    private void assertDefaultChannelImportance(int expected) {
        NotificationChannel channel = getDefaultChannel();
        assertNotNull("Default Iterable channel should exist", channel);
        assertEquals(expected, channel.getImportance());
    }

    private NotificationChannel getDefaultChannel() {
        return getNotificationManager().getNotificationChannel(getContext().getPackageName());
    }

    private NotificationManager getNotificationManager() {
        return (NotificationManager) getContext().getSystemService(Context.NOTIFICATION_SERVICE);
    }
}
