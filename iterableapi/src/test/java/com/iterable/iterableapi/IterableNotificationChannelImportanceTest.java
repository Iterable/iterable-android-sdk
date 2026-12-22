package com.iterable.iterableapi;

import static junit.framework.Assert.assertEquals;
import static junit.framework.Assert.assertFalse;
import static junit.framework.Assert.assertNotNull;
import static junit.framework.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Bundle;

import androidx.work.Data;
import androidx.work.ForegroundInfo;
import androidx.work.testing.TestListenableWorkerBuilder;

import com.google.firebase.messaging.RemoteMessage;

import org.junit.Test;
import org.robolectric.annotation.Config;

// WorkManager calls getForegroundInfo() before doWork() for expedited work only below API 31.
@Config(sdk = {28, 30})
public class IterableNotificationChannelImportanceTest extends BaseTest {

    @Test
    public void imagePushFirst_workerForegroundInfo_leavesDefaultChannelAbsentOrHigh() throws Exception {
        ForegroundInfo foregroundInfo = newImagePushWorker().getForegroundInfo();

        String foregroundChannelId = foregroundInfo.getNotification().getChannelId();
        assertNotNull("The foreground notification's channel should exist",
                getNotificationManager().getNotificationChannel(foregroundChannelId));
        assertFalse("The foreground notification should not use the default channel",
                getContext().getPackageName().equals(foregroundChannelId));

        NotificationChannel channel = getDefaultChannel();
        if (channel != null) {
            assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.getImportance());
        }
    }

    @Test
    public void imagePushFirst_thenRegularPush_defaultChannelIsHigh() throws Exception {
        newImagePushWorker().getForegroundInfo();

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

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_HIGH);
    }

    @Test
    @Config(sdk = 25)
    public void belowApi26_workerForegroundInfo_createsNoChannel() throws Exception {
        newImagePushWorker().getForegroundInfo();

        assertTrue(shadowOf(getNotificationManager()).getNotificationChannels().isEmpty());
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
    public void guard_userLoweredChannel_pushesArrive_userImportanceKept() throws Exception {
        getNotificationManager().createNotificationChannel(new NotificationChannel(
                getContext().getPackageName(), "Renamed by user", NotificationManager.IMPORTANCE_LOW));

        runImagePushLikeWorkManagerBelowApi31();
        IterableFirebaseMessagingService.handleMessageReceived(getContext(), regularPush());

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_LOW);
    }

    private void runImagePushLikeWorkManagerBelowApi31() throws Exception {
        IterableNotificationWorker worker = newImagePushWorker();
        worker.getForegroundInfo();
        worker.doWork();
        assertTrue("The image push should have been posted",
                getNotificationManager().getActiveNotifications().length > 0);
    }

    private IterableNotificationWorker newImagePushWorker() throws Exception {
        Bundle extras = new Bundle();
        extras.putString(IterableConstants.ITERABLE_DATA_KEY,
                IterableTestUtils.getImagePushPayload(IterableTestUtils.getUnreachableUrl()));
        extras.putString(IterableConstants.ITERABLE_DATA_BODY, "Image push");
        Data inputData = IterableNotificationWorker.createInputData(extras);
        return TestListenableWorkerBuilder
                .from(getContext(), IterableNotificationWorker.class)
                .setInputData(inputData)
                .build();
    }

    private RemoteMessage regularPush() throws Exception {
        RemoteMessage.Builder builder = new RemoteMessage.Builder("test@gcm.googleapis.com");
        builder.addData(IterableConstants.ITERABLE_DATA_KEY,
                IterableTestUtils.getResourceString("push_payload_custom_action.json"));
        builder.addData(IterableConstants.ITERABLE_DATA_BODY, "Regular push");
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
