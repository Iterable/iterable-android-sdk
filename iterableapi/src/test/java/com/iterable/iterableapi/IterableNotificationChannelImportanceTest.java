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
import androidx.work.testing.TestListenableWorkerBuilder;

import com.google.firebase.messaging.RemoteMessage;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.annotation.Config;

import okhttp3.mockwebserver.MockWebServer;

// WorkManager calls getForegroundInfo() before doWork() for expedited work only below API 31.
@Config(sdk = {28, 30})
public class IterableNotificationChannelImportanceTest extends BaseTest {

    private MockWebServer server;

    @Before
    public void setUp() throws Exception {
        IterableTestUtils.resetIterableApi();
        IterableTestUtils.createIterableApiNew();

        server = new MockWebServer();
        IterableApi.overrideURLEndpointPath(server.url("").toString());
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            server.shutdown();
        }
    }

    @Test
    public void imagePushFirst_workerForegroundInfo_leavesDefaultChannelAbsentOrHigh() throws Exception {
        newImagePushWorker().getForegroundInfo();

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
                getContext().getPackageName(), "iterable channel", NotificationManager.IMPORTANCE_LOW));

        runImagePushLikeWorkManagerBelowApi31();
        IterableFirebaseMessagingService.handleMessageReceived(getContext(), regularPush());

        assertDefaultChannelImportance(NotificationManager.IMPORTANCE_LOW);
        assertFalse("The user's channel must not be deleted and recreated",
                shadowOf(getNotificationManager()).isChannelDeleted(getContext().getPackageName()));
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
