package com.iterable.iterableapi;

import com.iterable.iterableapi.util.DeviceInfoUtils;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;

import static android.os.Looper.getMainLooper;
import static junit.framework.Assert.assertEquals;
import static junit.framework.Assert.assertFalse;
import static junit.framework.Assert.assertNotNull;
import static junit.framework.Assert.assertNull;
import static junit.framework.Assert.assertSame;
import static junit.framework.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

public class IterableApiTest extends BaseTest {

    public static final String PACKAGE_NAME = "com.iterable.iterableapi.test";
    private MockWebServer server;
    private IterableApiClient originalApiClient;
    private IterableApiClient mockApiClient;
    private Executor pushRegistrationExecutor;

    @Before
    public void setUp() {
        server = new MockWebServer();
        IterableApi.overrideURLEndpointPath(server.url("").toString());

        pushRegistrationExecutor = mock(Executor.class);
        reInitIterableApi();
    }

    @After
    public void tearDown() throws IOException {
        server.shutdown();
        server = null;
    }

    private void reInitIterableApi() {
        IterableInAppManager inAppManagerMock = mock(IterableInAppManager.class);
        IterableEmbeddedManager embeddedManagerMock = mock(IterableEmbeddedManager.class);
        IterablePushRegistration pushRegistration =
                new IterablePushRegistration(pushRegistrationExecutor);

        IterableApi.sharedInstance = IterableTestUtils.newApiWithInlineRequests(
                inAppManagerMock, embeddedManagerMock, pushRegistration);

        originalApiClient = IterableApi.sharedInstance.apiClient;
        mockApiClient = spy(originalApiClient);
        IterableApi.sharedInstance.apiClient = mockApiClient;
    }

    @Test
    public void testSdkInitializedWithoutEmailOrUserId() throws Exception {
        IterableApi.initialize(getContext(), "apiKey");
        clearInvocations(mockApiClient);

        IterableApi.getInstance().setEmail(null);
        // Verify that none of the calls to the API result in a request
        IterableApi.getInstance().track("testEvent");
        IterableApi.getInstance().trackInAppOpen("12345");
        IterableApi.getInstance().inAppConsume("12345");
        IterableApi.getInstance().trackInAppClick("12345", "");
        IterableApi.getInstance().registerDeviceToken("12345");
        IterableApi.getInstance().disablePush();
        IterableApi.getInstance().updateUser(new JSONObject());
        IterableApi.getInstance().updateEmail("");
        IterableApi.getInstance().trackPurchase(10.0, new ArrayList<CommerceItem>());
        verifyNoMoreInteractions(mockApiClient);
    }

    @Test
    public void testEmailUserIdPersistence() throws Exception {
        IterableApi.initialize(getContext(), "apiKey");
        IterableApi.getInstance().setEmail("test@email.com");

        reInitIterableApi();
        IterableApi.initialize(getContext(), "apiKey");
        assertEquals("test@email.com", IterableApi.getInstance().getEmail());
        assertNull(IterableApi.getInstance().getUserId());

        IterableApi.getInstance().setUserId("testUserId");
        reInitIterableApi();
        IterableApi.initialize(getContext(), "apiKey");
        assertEquals("testUserId", IterableApi.getInstance().getUserId());
        assertNull(IterableApi.getInstance().getEmail());
    }

    @Test
    public void testAttributionInfoPersistence() throws Exception {
        IterableApi.initialize(getContext(), "apiKey");

        IterableAttributionInfo attributionInfo = new IterableAttributionInfo(1234, 4321, "message");
        IterableApi.getInstance().setAttributionInfo(attributionInfo);

        // 23 hours, not expired, still present
        doReturn(System.currentTimeMillis() + 3600 * 23 * 1000).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        IterableAttributionInfo storedAttributionInfo = IterableApi.getInstance().getAttributionInfo();
        assertNotNull(storedAttributionInfo);
        assertEquals(attributionInfo.campaignId, storedAttributionInfo.campaignId);
        assertEquals(attributionInfo.templateId, storedAttributionInfo.templateId);
        assertEquals(attributionInfo.messageId, storedAttributionInfo.messageId);

        // Just past 24 hours, expired, attributionInfo should be null
        doReturn(System.currentTimeMillis() + 3600 * 24 * 1000 + 1).when(utilsRule.iterableUtilSpy).currentTimeMillis();
        storedAttributionInfo = IterableApi.getInstance().getAttributionInfo();
        assertNull(storedAttributionInfo);
    }

    @Test
    public void testUpdateEmailPersistence() throws Exception {
        String oldEmail = "test@email.com";
        String newEmail = "new@email.com";

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        IterableApi.initialize(getContext(), "apiKey");
        IterableApi.getInstance().setEmail(oldEmail);
        assertEquals(oldEmail, IterableApi.getInstance().getEmail());

        IterableApi.getInstance().updateEmail(newEmail);
        shadowOf(getMainLooper()).idle();
        verify(mockApiClient).updateEmail(eq(newEmail), nullable(IterableHelper.SuccessHandler.class), nullable(IterableHelper.FailureHandler.class));
        server.takeRequest(1, TimeUnit.SECONDS);
        assertEquals("new@email.com", IterableApi.getInstance().getEmail());

        reInitIterableApi();
        IterableApi.initialize(getContext(), "apiKey");
        assertEquals("new@email.com", IterableApi.getInstance().getEmail());
    }

    @Test
    public void testSetEmailWithCallback() {
        IterableApi.initialize(getContext(), "apiKey");

        String email = "test@example.com";
        IterableApi.getInstance().setEmail(email, new IterableHelper.SuccessHandler() {
            @Override
            public void onSuccess(@NonNull JSONObject data) {
                assertTrue(true); // callback should be called with success
            }
        }, new IterableHelper.FailureHandler() {
            @Override
            public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
                assertTrue(false); // callback should be called with failure
            }
        });
    }

    @Test
    public void testSetUserIdWithCallback() {
        IterableApi.initialize(getContext(), "apiKey");

        String userId = "test_user_id";
        IterableApi.getInstance().setUserId(userId, new IterableHelper.SuccessHandler() {
            @Override
            public void onSuccess(@NonNull JSONObject data) {
                assertTrue(true); // callback should be called with success
            }
        }, new IterableHelper.FailureHandler() {
            @Override
            public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
                assertTrue(false); // callback should be called with failure
            }
        });
    }

    @Test
    public void testUpdateEmailWithOldEmail() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        IterableApi.initialize(getContext(), "apiKey");
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().updateEmail("new@email.com");

        RecordedRequest updateEmailRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(updateEmailRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_UPDATE_EMAIL, updateEmailRequest.getPath());
        JSONObject requestJson = new JSONObject(updateEmailRequest.getBody().readUtf8());
        assertEquals("test@email.com", requestJson.getString(IterableConstants.KEY_CURRENT_EMAIL));
        assertEquals("new@email.com", requestJson.getString(IterableConstants.KEY_NEW_EMAIL));
    }

    @Test
    public void testUpdateEmailWithUserId() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        IterableApi.initialize(getContext(), "apiKey");
        IterableApi.getInstance().setUserId("testUserId");
        IterableApi.getInstance().updateEmail("new@email.com");

        RecordedRequest updateEmailRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(updateEmailRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_UPDATE_EMAIL, updateEmailRequest.getPath());
        JSONObject requestJson = new JSONObject(updateEmailRequest.getBody().readUtf8());
        assertEquals("testUserId", requestJson.getString(IterableConstants.KEY_CURRENT_USERID));
        assertEquals("new@email.com", requestJson.getString(IterableConstants.KEY_NEW_EMAIL));
        assertNull(IterableApi.getInstance().getEmail());
        assertEquals("testUserId", IterableApi.getInstance().getUserId());
    }

    @Test
    public void testSetEmailWithAutomaticPushRegistration() throws Exception {
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());
        // Flush any pending looper callbacks from initialize, then reset mock
        shadowOf(getMainLooper()).idle();
        Mockito.reset(pushRegistrationExecutor);

        // Check that setEmail calls registerForPush
        IterableApi.getInstance().setEmail("test@email.com");
        assertEquals(
                IterablePushRegistrationData.PushRegistrationAction.ENABLE,
                captureScheduledPushRegistrationData().pushRegistrationAction
        );
        Mockito.reset(pushRegistrationExecutor);

        // Check that setEmail(null) disables the device
        IterableApi.getInstance().setEmail(null);
        assertEquals(
                IterablePushRegistrationData.PushRegistrationAction.DISABLE,
                captureScheduledPushRegistrationData().pushRegistrationAction
        );
    }

    @Test
    public void testSetEmailWithoutAutomaticPushRegistration() throws Exception {
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(false).build());

        // Check that setEmail doesn't call registerForPush or disablePush
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().setEmail(null);
        verify(pushRegistrationExecutor, never()).execute(any(Runnable.class));
    }

    @Test
    public void testSetUserIdWithAutomaticPushRegistration() throws Exception {
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());
        // Flush any pending looper callbacks from initialize, then reset mock
        shadowOf(getMainLooper()).idle();
        Mockito.reset(pushRegistrationExecutor);

        // Check that setUserId calls registerForPush
        IterableApi.getInstance().setUserId("userId");
        assertEquals(
                IterablePushRegistrationData.PushRegistrationAction.ENABLE,
                captureScheduledPushRegistrationData().pushRegistrationAction
        );
        Mockito.reset(pushRegistrationExecutor);

        // Check that setUserId(null) disables the device
        IterableApi.getInstance().setUserId(null);
        assertEquals(
                IterablePushRegistrationData.PushRegistrationAction.DISABLE,
                captureScheduledPushRegistrationData().pushRegistrationAction
        );
    }

    @Test
    public void testSetUserIdWithoutAutomaticPushRegistration() throws Exception {
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(false).build());

        // Check that setEmail calls registerForPush
        IterableApi.getInstance().setUserId("userId");
        IterableApi.getInstance().setUserId(null);
        verify(pushRegistrationExecutor, never()).execute(any(Runnable.class));
    }

    @Test
    public void testNoAutomaticPushRegistrationOnInit() throws Exception {
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());
        IterableApi.getInstance().setEmail("test@email.com");
        Mockito.reset(pushRegistrationExecutor);

        reInitIterableApi();
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());
        verify(pushRegistrationExecutor, never()).execute(any(Runnable.class));
    }

    @Test
    public void testAutomaticPushRegistrationOnInitAndForeground() throws Exception {
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());
        IterableApi.getInstance().setEmail("test@email.com");
        Mockito.reset(pushRegistrationExecutor);

        reInitIterableApi();
        IterableActivityMonitor.getInstance().unregisterLifecycleCallbacks(getContext());
        IterableActivityMonitor.instance = new IterableActivityMonitor();
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());
        ActivityController<Activity> activityController = Robolectric.buildActivity(Activity.class).create().start().resume();

        ArgumentCaptor<Runnable> capturedTask = ArgumentCaptor.forClass(Runnable.class);
        verify(pushRegistrationExecutor, atLeastOnce()).execute(capturedTask.capture());
        assertEquals(
                IterablePushRegistrationData.PushRegistrationAction.ENABLE,
                ((IterablePushRegistrationTask) capturedTask.getValue()).iterablePushRegistrationData.pushRegistrationAction
        );

        activityController.pause().stop().destroy();
        IterableActivityMonitor.getInstance().unregisterLifecycleCallbacks(getContext());
    }

    private IterablePushRegistrationData captureScheduledPushRegistrationData() {
        ArgumentCaptor<Runnable> capturedTask = ArgumentCaptor.forClass(Runnable.class);
        verify(pushRegistrationExecutor).execute(capturedTask.capture());
        return ((IterablePushRegistrationTask) capturedTask.getValue()).iterablePushRegistrationData;
    }

    @Test
    public void testPushRegistrationDeviceFields() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().registerDeviceToken("token");
        Thread.sleep(100);  // Since the network request is queued from a background thread, we need to wait
        shadowOf(getMainLooper()).idle();
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);

        JSONObject requestJson = new JSONObject(request.getBody().readUtf8());
        JSONObject dataFields = requestJson.getJSONObject("device").getJSONObject("dataFields");
        assertNotNull(dataFields.getString("deviceId"));
        assertEquals(UUID.randomUUID().toString().length(), dataFields.getString("deviceId").length());
        assertEquals(PACKAGE_NAME, dataFields.getString("appPackageName"));
        assertEquals("1.2.3", dataFields.getString("appVersion"));
        assertEquals("321", dataFields.getString("appBuild"));
        assertEquals(IterableConstants.ITBL_KEY_SDK_VERSION_NUMBER, dataFields.getString("iterableSdkVersion"));
        assertEquals(true, dataFields.getBoolean("notificationsEnabled"));

        // Verify mobile framework info
        JSONObject mobileFrameworkInfo = dataFields.getJSONObject("mobileFrameworkInfo");
        assertNotNull(mobileFrameworkInfo);
        assertEquals("native", mobileFrameworkInfo.getString("frameworkType"));
        assertEquals(IterableConstants.ITBL_KEY_SDK_VERSION_NUMBER, mobileFrameworkInfo.getString("iterableSdkVersion"));
    }

    @Test
    public void testPushRegistrationDeviceFieldsWithCustomFramework() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        IterableConfig config = new IterableConfig.Builder()
            .setAutoPushRegistration(false)
            .setMobileFrameworkInfo(new IterableAPIMobileFrameworkInfo(IterableAPIMobileFrameworkType.FLUTTER, "1.0.0"))
            .build();
        IterableApi.initialize(getContext(), "apiKey", config);
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().registerDeviceToken("token");
        Thread.sleep(100);  // Since the network request is queued from a background thread, we need to wait
        shadowOf(getMainLooper()).idle();
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);

        JSONObject requestJson = new JSONObject(request.getBody().readUtf8());
        JSONObject dataFields = requestJson.getJSONObject("device").getJSONObject("dataFields");
        JSONObject mobileFrameworkInfo = dataFields.getJSONObject("mobileFrameworkInfo");
        assertNotNull(mobileFrameworkInfo);
        assertEquals("flutter", mobileFrameworkInfo.getString("frameworkType"));
        assertEquals("1.0.0", mobileFrameworkInfo.getString("iterableSdkVersion"));
    }

    @Test
    public void testPushRegistrationWithUserId() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setUserId("testUserId");
        IterableApi.getInstance().registerDeviceToken("token");
        Thread.sleep(1000);  // Since the network request is queued from a background thread, we need to wait
        shadowOf(getMainLooper()).idle();

        RecordedRequest registerDeviceRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(registerDeviceRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_REGISTER_DEVICE_TOKEN, registerDeviceRequest.getPath());
        JSONObject requestJson = new JSONObject(registerDeviceRequest.getBody().readUtf8());
        assertEquals(requestJson.getBoolean(IterableConstants.KEY_PREFER_USER_ID), true);
    }

    @Test
    public void testInAppResetOnLogout() throws Exception {
        IterableApi.initialize(getContext(), "fake_key", new IterableConfig.Builder().setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());

        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().setEmail(null);
        verify(IterableApi.sharedInstance.getInAppManager(), times(2)).reset();
    }

    @Ignore("Fails on CI: likely IterableTaskStorage singleton state leakage between tests - needs investigation")
    @Test
    public void databaseClearOnLogout() throws Exception {
        IterableTaskStorage taskStorage = IterableTaskStorage.sharedInstance(getContext());
        taskStorage.createTask("Test", IterableTaskType.API, "data");
        assertFalse(taskStorage.getAllTaskIds().isEmpty());
        IterableApi.sharedInstance.apiClient.setOfflineProcessingEnabled(true);
        IterableApi.sharedInstance.setEmail("test@email.com");
        assertTrue(taskStorage.getAllTaskIds().isEmpty());
    }

    @Test
    public void testUpdateUserWithUserId() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setUserId("testUserId");
        IterableApi.getInstance().updateUser(new JSONObject("{\"key\": \"value\"}"));
        shadowOf(getMainLooper()).idle();

        RecordedRequest updateUserRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(updateUserRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_UPDATE_USER, updateUserRequest.getPath());
        JSONObject requestJson = new JSONObject(updateUserRequest.getBody().readUtf8());
        assertEquals(true, requestJson.getBoolean(IterableConstants.KEY_PREFER_USER_ID));
        assertEquals("value", requestJson.getJSONObject(IterableConstants.KEY_DATA_FIELDS).getString("key"));
        assertEquals(false, requestJson.getBoolean(IterableConstants.KEY_MERGE_NESTED_OBJECTS));
    }

    @Test
    public void testGetInAppMessages() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableHelper.IterableActionHandler handlerMock = mock(IterableHelper.IterableActionHandler.class);

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().getInAppMessages(10, handlerMock);
        shadowOf(getMainLooper()).idle();

        verify(handlerMock).execute(eq("{}"));

        RecordedRequest getInAppMessagesRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(getInAppMessagesRequest);
        Uri uri = Uri.parse(getInAppMessagesRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_GET_INAPP_MESSAGES, uri.getPath());
        assertEquals("10", uri.getQueryParameter(IterableConstants.ITERABLE_IN_APP_COUNT));
        assertEquals(DeviceInfoUtils.isFireTV(getContext().getPackageManager()) ? IterableConstants.ITBL_PLATFORM_OTT : IterableConstants.ITBL_PLATFORM_ANDROID, uri.getQueryParameter(IterableConstants.KEY_PLATFORM));

        assertEquals(IterableConstants.ITBL_KEY_SDK_VERSION_NUMBER, uri.getQueryParameter(IterableConstants.ITBL_KEY_SDK_VERSION));
        assertNotNull(uri.getQueryParameter(IterableConstants.ITBL_SYSTEM_VERSION));
        assertEquals(getContext().getPackageName(), uri.getQueryParameter(IterableConstants.KEY_PACKAGE_NAME));
    }

    @Test
    public void testInAppOpen() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().trackInAppOpen("testMessageId");
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppOpenRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppOpenRequest);
        Uri uri = Uri.parse(trackInAppOpenRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_INAPP_OPEN, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppOpenRequest.getBody().readUtf8());
        assertEquals("testMessageId", requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
    }

    @Test
    public void testTrackPushOpenDefaultsAppAlreadyRunningToFalse() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().trackPushOpen(1234, 4321, "testMessageId");
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackPushOpenRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackPushOpenRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_PUSH_OPEN, trackPushOpenRequest.getPath());
        JSONObject requestJson = new JSONObject(trackPushOpenRequest.getBody().readUtf8());
        assertEquals(1234, requestJson.getInt(IterableConstants.KEY_CAMPAIGN_ID));
        assertEquals(4321, requestJson.getInt(IterableConstants.KEY_TEMPLATE_ID));
        assertEquals("testMessageId", requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals(false, requestJson.getJSONObject(IterableConstants.KEY_DATA_FIELDS).getBoolean(IterableConstants.KEY_APP_ALREADY_RUNNING));
    }

    @Test
    public void testTrackPushOpenSendsAppAlreadyRunningAndPreservesDataFields() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().trackPushOpen(1234, 4321, "testMessageId", true, new JSONObject("{\"key\": \"value\"}"));
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackPushOpenRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackPushOpenRequest);
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_PUSH_OPEN, trackPushOpenRequest.getPath());
        JSONObject requestJson = new JSONObject(trackPushOpenRequest.getBody().readUtf8());
        JSONObject dataFields = requestJson.getJSONObject(IterableConstants.KEY_DATA_FIELDS);
        assertEquals(true, dataFields.getBoolean(IterableConstants.KEY_APP_ALREADY_RUNNING));
        assertEquals("value", dataFields.getString("key"));
    }

    @Test
    public void testInAppOpenExtended() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableInAppMessage message = InAppTestUtils.getTestInAppMessage();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().setInboxSessionId("SomeRandomSessionID");
        IterableApi.getInstance().trackInAppOpen(message, IterableInAppLocation.IN_APP);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppOpenRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppOpenRequest);
        Uri uri = Uri.parse(trackInAppOpenRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_INAPP_OPEN, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppOpenRequest.getBody().readUtf8());
        assertEquals(message.getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertNull(requestJson.optString(IterableConstants.KEY_INBOX_SESSION_ID, null));
        verifyMessageContext(requestJson);
        verifyDeviceInfo(requestJson);
    }

    @Test
    public void testInAppClick() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().trackInAppClick("testMessageId", "https://www.google.com");
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppClickRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppClickRequest);
        Uri uri = Uri.parse(trackInAppClickRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_INAPP_CLICK, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppClickRequest.getBody().readUtf8());
        assertEquals("testMessageId", requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals("https://www.google.com", requestJson.getString(IterableConstants.ITERABLE_IN_APP_CLICKED_URL));
    }

    @Test
    public void testInAppClose() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableInAppMessage message = InAppTestUtils.getTestInAppMessage();

        IterableApi.initialize(getContext(), "apiKey",
                new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");

        IterableApi.getInstance().setInboxSessionId("SomeRandomSessionID");
        IterableApi.getInstance()
                .trackInAppClose(message, "https://www.google.com", IterableInAppCloseAction.BACK, IterableInAppLocation.IN_APP);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppCloseRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppCloseRequest);
        Uri uri = Uri.parse(trackInAppCloseRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_INAPP_CLOSE, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppCloseRequest.getBody().readUtf8());
        assertEquals(message.getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals("https://www.google.com", requestJson.getString(IterableConstants.ITERABLE_IN_APP_CLICKED_URL));
        assertEquals("back", requestJson.getString(IterableConstants.ITERABLE_IN_APP_CLOSE_ACTION));
        assertNull(requestJson.optString(IterableConstants.KEY_INBOX_SESSION_ID, null));
        assertEquals(IterableInAppLocation.IN_APP.toString(), requestJson.optJSONObject(IterableConstants.KEY_MESSAGE_CONTEXT)
                .optString(IterableConstants.ITERABLE_IN_APP_LOCATION));

        verifyMessageContext(requestJson);
        verifyDeviceInfo(requestJson);

        //Making another request to check if inbox location is tracked
        IterableApi.getInstance()
                .trackInAppClose(message, "https://www.google.com", IterableInAppCloseAction.BACK, IterableInAppLocation.INBOX);
        shadowOf(getMainLooper()).idle();
        trackInAppCloseRequest = server.takeRequest(1, TimeUnit.SECONDS);
        requestJson = new JSONObject(trackInAppCloseRequest.getBody().readUtf8());
        assertEquals(IterableInAppLocation.INBOX.toString(), requestJson.optJSONObject(IterableConstants.KEY_MESSAGE_CONTEXT)
                .optString(IterableConstants.ITERABLE_IN_APP_LOCATION));
    }

    @Test
    public void testInAppClickExtended() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableInAppMessage message = InAppTestUtils.getTestInAppMessage();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");

        IterableApi.getInstance().setInboxSessionId("SomeRandomSessionID");
        IterableApi.getInstance().trackInAppClick(message, "https://www.google.com", IterableInAppLocation.IN_APP);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppClickRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppClickRequest);
        Uri uri = Uri.parse(trackInAppClickRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_INAPP_CLICK, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppClickRequest.getBody().readUtf8());
        assertEquals(message.getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals("https://www.google.com", requestJson.getString(IterableConstants.ITERABLE_IN_APP_CLICKED_URL));
        assertNull(requestJson.optString(IterableConstants.KEY_INBOX_SESSION_ID, null));
        verifyMessageContext(requestJson);
        verifyDeviceInfo(requestJson);
    }

    @Test
    public void testEmbeddedClick() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableEmbeddedMessage message = EmbeddedTestUtils.getTestEmbeddedMessage();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().trackEmbeddedClick(message, message.getElements().getButtons().get(0).getId(), message.getElements().getButtons().get(0).getAction().getData());
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackEmbeddedClickRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackEmbeddedClickRequest);
        Uri uri = Uri.parse(trackEmbeddedClickRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_EMBEDDED_CLICK, uri.getPath());
        JSONObject requestJson = new JSONObject(trackEmbeddedClickRequest.getBody().readUtf8());
        assertEquals(message.getMetadata().getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals(message.getElements().getButtons().get(0).getId(), requestJson.getString(IterableConstants.ITERABLE_EMBEDDED_MESSAGE_BUTTON_IDENTIFIER));
        assertEquals(message.getElements().getButtons().get(0).getAction().getData(), requestJson.getString(IterableConstants.ITERABLE_EMBEDDED_MESSAGE_BUTTON_TARGET_URL));
        verifyDeviceInfo(requestJson);
    }

    @Test
    public void testInAppDelivery() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableInAppMessage message = InAppTestUtils.getTestInAppMessage();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().trackInAppDelivery(message);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppClickRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppClickRequest);
        Uri uri = Uri.parse(trackInAppClickRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_INAPP_DELIVERY, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppClickRequest.getBody().readUtf8());
        assertEquals(message.getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        verifyMessageContext(requestJson);
        verifyDeviceInfo(requestJson);
    }

    @Test
    public void testEmbeddedMessageReceived() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableEmbeddedMessage message = EmbeddedTestUtils.getTestEmbeddedMessage();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().trackEmbeddedMessageReceived(message);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackEmbeddedDeliveredRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackEmbeddedDeliveredRequest);
        Uri uri = Uri.parse(trackEmbeddedDeliveredRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_EMBEDDED_RECEIVED, uri.getPath());
        JSONObject requestJson = new JSONObject(trackEmbeddedDeliveredRequest.getBody().readUtf8());
        assertEquals(message.getMetadata().getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        verifyDeviceInfo(requestJson);
    }

    @Test
    public void testInboxSession() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableInAppMessage message = InAppTestUtils.getTestInAppMessage();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");

        // Set up test data
        Date sessionStartTime = new Date();
        List<IterableInboxSession.Impression> impressions = new ArrayList<>();
        impressions.add(new IterableInboxSession.Impression(
                "messageId1",
                true,
                2,
                5.5f
        ));
        impressions.add(new IterableInboxSession.Impression(
                "messageId2",
                false,
                1,
                2.0f
        ));
        IterableInboxSession session = new IterableInboxSession(
                sessionStartTime,
                new Date(sessionStartTime.getTime() + 3600),
                10,
                5,
                8,
                3,
                impressions);
        IterableApi.getInstance().setInboxSessionId(session.sessionId);
        IterableApi.getInstance().trackInboxSession(session);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInboxSessionRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInboxSessionRequest);
        Uri uri = Uri.parse(trackInboxSessionRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_INBOX_SESSION, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInboxSessionRequest.getBody().readUtf8());

        // Check top-level fields
        assertEquals(sessionStartTime.getTime(), requestJson.getLong(IterableConstants.ITERABLE_INBOX_SESSION_START));
        assertEquals(sessionStartTime.getTime() + 3600, requestJson.getLong(IterableConstants.ITERABLE_INBOX_SESSION_END));
        assertEquals(10, requestJson.getInt(IterableConstants.ITERABLE_INBOX_START_TOTAL_MESSAGE_COUNT));
        assertEquals(5, requestJson.getInt(IterableConstants.ITERABLE_INBOX_START_UNREAD_MESSAGE_COUNT));
        assertEquals(8, requestJson.getInt(IterableConstants.ITERABLE_INBOX_END_TOTAL_MESSAGE_COUNT));
        assertEquals(3, requestJson.getInt(IterableConstants.ITERABLE_INBOX_END_UNREAD_MESSAGE_COUNT));
        assertEquals(session.sessionId, requestJson.getString(IterableConstants.KEY_INBOX_SESSION_ID));
        verifyDeviceInfo(requestJson);

        // Check impression data
        JSONArray impressionsJsonArray = requestJson.getJSONArray(IterableConstants.ITERABLE_INBOX_IMPRESSIONS);
        assertEquals(2, impressionsJsonArray.length());
        assertEquals("messageId1", impressionsJsonArray.getJSONObject(0).getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals(true, impressionsJsonArray.getJSONObject(0).getBoolean(IterableConstants.ITERABLE_IN_APP_SILENT_INBOX));
        assertEquals(2, impressionsJsonArray.getJSONObject(0).getInt(IterableConstants.ITERABLE_INBOX_IMP_DISPLAY_COUNT));
        assertEquals(5.5, impressionsJsonArray.getJSONObject(0).getDouble(IterableConstants.ITERABLE_INBOX_IMP_DISPLAY_DURATION));
    }

    @Test
    public void testEmbeddedSession() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");

        // Set up test data
        Date sessionStartTime = new Date();
        List<IterableEmbeddedImpression> impressions = new ArrayList<>();
        impressions.add(new IterableEmbeddedImpression(
                "messageId1",
                0,
                1,
                2.0f
        ));
        impressions.add(new IterableEmbeddedImpression(
                "messageId2",
                0,
                3,
                6.5f
        ));

        IterableEmbeddedSession session = new IterableEmbeddedSession(
                sessionStartTime,
                new Date(sessionStartTime.getTime() + 3600),
                impressions);

        IterableApi.getInstance().trackEmbeddedSession(session);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackEmbeddedSessionRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackEmbeddedSessionRequest);
        Uri uri = Uri.parse(trackEmbeddedSessionRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_TRACK_EMBEDDED_SESSION, uri.getPath());
        JSONObject requestJson = new JSONObject(trackEmbeddedSessionRequest.getBody().readUtf8());

        // Check top-level fields
        verifyDeviceInfo(requestJson);

        // Check session data
        JSONObject sessionJson = requestJson.getJSONObject(IterableConstants.ITERABLE_EMBEDDED_SESSION);
        assertEquals(session.getId(), sessionJson.getString(IterableConstants.KEY_EMBEDDED_SESSION_ID));
        assertEquals(sessionStartTime.getTime(), sessionJson.getLong(IterableConstants.ITERABLE_EMBEDDED_SESSION_START));
        assertEquals(sessionStartTime.getTime() + 3600, sessionJson.getLong(IterableConstants.ITERABLE_EMBEDDED_SESSION_END));

        // Check impression data
        JSONArray impressionsJsonArray = requestJson.getJSONArray(IterableConstants.ITERABLE_EMBEDDED_IMPRESSIONS);
        assertEquals(2, impressionsJsonArray.length());
        assertEquals("messageId1", impressionsJsonArray.getJSONObject(0).getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals(0, impressionsJsonArray.getJSONObject(0).getLong(IterableConstants.ITERABLE_EMBEDDED_MESSAGE_PLACEMENT_ID));
        assertEquals(1, impressionsJsonArray.getJSONObject(0).getInt(IterableConstants.ITERABLE_EMBEDDED_IMP_DISPLAY_COUNT));
        assertEquals(2.0, impressionsJsonArray.getJSONObject(0).getDouble(IterableConstants.ITERABLE_EMBEDDED_IMP_DISPLAY_DURATION));
    }

    private void verifyMessageContext(JSONObject requestJson) throws JSONException {
        JSONObject messageContext = requestJson.getJSONObject(IterableConstants.KEY_MESSAGE_CONTEXT);
        assertNotNull(messageContext);
        assertEquals(false, messageContext.getBoolean(IterableConstants.ITERABLE_IN_APP_SAVE_TO_INBOX));
        assertEquals(false, messageContext.getBoolean(IterableConstants.ITERABLE_IN_APP_SILENT_INBOX));
    }

    private void verifyDeviceInfo(JSONObject requestJson) throws JSONException {
        JSONObject deviceInfo = requestJson.getJSONObject(IterableConstants.KEY_DEVICE_INFO);
        assertNotNull(deviceInfo);
        assertNotNull(deviceInfo.getString(IterableConstants.DEVICE_ID));
        assertEquals(IterableConstants.ITBL_PLATFORM_ANDROID, deviceInfo.getString(IterableConstants.KEY_PLATFORM));
        assertEquals(PACKAGE_NAME, deviceInfo.getString(IterableConstants.DEVICE_APP_PACKAGE_NAME));
    }

    @Test
    public void testTrackInAppDelete() throws Exception {

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableInAppMessage message = InAppTestUtils.getTestInAppMessage();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");

        //Explicitly updating sessionId in IterableAPI as it is done when IterableInboxFragment initializes session manager
        IterableApi.getInstance().setInboxSessionId("SomeRandomSessionID");
        IterableApi.getInstance().inAppConsume(message, IterableInAppDeleteActionType.INBOX_SWIPE, IterableInAppLocation.INBOX);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppConsumeRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppConsumeRequest);
        Uri uri = Uri.parse(trackInAppConsumeRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_INAPP_CONSUME, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppConsumeRequest.getBody().readUtf8());
        assertEquals(message.getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertEquals("inbox-swipe", requestJson.getString(IterableConstants.ITERABLE_IN_APP_DELETE_ACTION));
        assertEquals("SomeRandomSessionID", requestJson.getString(IterableConstants.KEY_INBOX_SESSION_ID));
        verifyMessageContext(requestJson);
        verifyDeviceInfo(requestJson);
    }

    @Test
    public void testTrackInAppDeleteWithNullParameters() throws Exception {

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableInAppMessage message = InAppTestUtils.getTestInAppMessage();
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().setInboxSessionId("SomeRandomSessionID");
        IterableApi.getInstance().inAppConsume(message, null, null);
        shadowOf(getMainLooper()).idle();

        RecordedRequest trackInAppConsumeRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppConsumeRequest);
        Uri uri = Uri.parse(trackInAppConsumeRequest.getRequestUrl().toString());
        assertEquals("/" + IterableConstants.ENDPOINT_INAPP_CONSUME, uri.getPath());
        JSONObject requestJson = new JSONObject(trackInAppConsumeRequest.getBody().readUtf8());
        assertEquals(message.getMessageId(), requestJson.getString(IterableConstants.KEY_MESSAGE_ID));
        assertNull(requestJson.optString(IterableConstants.KEY_INBOX_SESSION_ID, null));
    }


    @Test
    public void testFetchRemoteConfigurationCalledWhenInForeground() throws Exception {

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\n" +
                "            \"offlineMode\": false,\n" +
                "            \"" + IterableConstants.KEY_OFFLINE_MODE + "\": true,\n" +
                "            \"someOtherKey1\": \"someOtherValue1\"\n" +
                "        }"));
        IterableActivityMonitor.getInstance().unregisterLifecycleCallbacks(getContext());
        IterableActivityMonitor.instance = new IterableActivityMonitor();

        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        verify(mockApiClient).setOfflineProcessingEnabled(false);
        clearInvocations(mockApiClient);
        Robolectric.buildActivity(Activity.class).create().start().resume();
        shadowOf(getMainLooper()).idle();
        RecordedRequest trackInAppConsumeRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(trackInAppConsumeRequest);
        assertTrue(trackInAppConsumeRequest.getRequestUrl().toString().contains("/getRemoteConfiguration"));
        verify(mockApiClient).setOfflineProcessingEnabled(true);

        IterableActivityMonitor.getInstance().unregisterLifecycleCallbacks(getContext());
        IterableActivityMonitor.instance = new IterableActivityMonitor();
    }

    private void initWithStoredRemoteConfig(boolean offlineMode, boolean autoRetry) {
        getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_SAVED_CONFIGURATION, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(IterableConstants.SHARED_PREFS_OFFLINE_MODE_KEY, offlineMode)
                .putBoolean(IterableConstants.SHARED_PREFS_AUTO_RETRY_KEY, autoRetry)
                .commit();
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        clearInvocations(mockApiClient);
    }

    private void fetchRemoteConfiguration(MockResponse response) throws InterruptedException {
        server.enqueue(response);
        IterableApi.getInstance().fetchRemoteConfiguration();
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertTrue(request.getRequestUrl().toString().contains("/getRemoteConfiguration"));
        shadowOf(getMainLooper()).idle();
    }

    private boolean storedAutoRetry() {
        return getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_SAVED_CONFIGURATION, Context.MODE_PRIVATE)
                .getBoolean(IterableConstants.SHARED_PREFS_AUTO_RETRY_KEY, false);
    }

    private boolean storedOfflineMode() {
        return getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_SAVED_CONFIGURATION, Context.MODE_PRIVATE)
                .getBoolean(IterableConstants.SHARED_PREFS_OFFLINE_MODE_KEY, false);
    }

    // Intended difference from iOS, which ignores the whole response when a field is missing.
    @Test
    public void testRemoteConfigurationWithoutOfflineModeStillAppliesAutoRetry() throws Exception {
        initWithStoredRemoteConfig(true, false);

        fetchRemoteConfiguration(new MockResponse().setResponseCode(200)
                .setBody("{\"" + IterableConstants.KEY_AUTO_RETRY + "\": true}"));

        assertTrue(IterableApi.getInstance().remoteRetryConfig.isAutoRetryEnabled());
        assertTrue(storedAutoRetry());
        assertTrue(storedOfflineMode());
        verify(mockApiClient, never()).setOfflineProcessingEnabled(anyBoolean());
    }

    @Test
    public void testRemoteConfigurationWithMissingOrNullAutoRetryDisablesAutoRetry() throws Exception {
        String offlineModeFalse = "\"" + IterableConstants.KEY_OFFLINE_MODE + "\": false";
        for (String body : new String[]{
                "{" + offlineModeFalse + "}",
                "{" + offlineModeFalse + ", \"" + IterableConstants.KEY_AUTO_RETRY + "\": null}"}) {
            reInitIterableApi();
            initWithStoredRemoteConfig(true, true);
            assertTrue(body, IterableApi.getInstance().remoteRetryConfig.isAutoRetryEnabled());

            fetchRemoteConfiguration(new MockResponse().setResponseCode(200).setBody(body));

            assertFalse(body, IterableApi.getInstance().remoteRetryConfig.isAutoRetryEnabled());
            assertFalse(body, storedAutoRetry());
            assertFalse(body, storedOfflineMode());
            verify(mockApiClient).setOfflineProcessingEnabled(false);
        }
    }

    // Intended difference from iOS, which ignores the whole response when a field has the wrong type.
    @Test
    public void testRemoteConfigurationWithWrongTypeAutoRetryKeepsTheStoredValue() throws Exception {
        assertWrongTypeAutoRetryKeepsStored(true, "\"false\"");
        assertWrongTypeAutoRetryKeepsStored(true, "0");
        assertWrongTypeAutoRetryKeepsStored(false, "\"true\"");
        assertWrongTypeAutoRetryKeepsStored(false, "1");
    }

    private void assertWrongTypeAutoRetryKeepsStored(boolean stored, String autoRetry) throws InterruptedException {
        reInitIterableApi();
        initWithStoredRemoteConfig(false, stored);

        fetchRemoteConfiguration(new MockResponse().setResponseCode(200)
                .setBody("{\"" + IterableConstants.KEY_OFFLINE_MODE + "\": false, \""
                        + IterableConstants.KEY_AUTO_RETRY + "\": " + autoRetry + "}"));

        assertEquals(autoRetry, stored, IterableApi.getInstance().remoteRetryConfig.isAutoRetryEnabled());
        assertEquals(autoRetry, stored, storedAutoRetry());
        verify(mockApiClient).setOfflineProcessingEnabled(false);
    }

    @Test
    public void testFailedRemoteConfigurationFetchKeepsStoredAutoRetry() throws Exception {
        initWithStoredRemoteConfig(true, true);

        fetchRemoteConfiguration(new MockResponse().setResponseCode(401)
                .setBody("{\"code\": \"BadApiKey\", \"msg\": \"Invalid API key\", \""
                        + IterableConstants.KEY_OFFLINE_MODE + "\": false, \""
                        + IterableConstants.KEY_AUTO_RETRY + "\": false}"));

        assertTrue(IterableApi.getInstance().remoteRetryConfig.isAutoRetryEnabled());
        assertTrue(storedAutoRetry());
        assertTrue(storedOfflineMode());
        verify(mockApiClient, never()).setOfflineProcessingEnabled(anyBoolean());
    }

    @Test
    public void testRemoteConfigurationAppliedAfterJwtRefreshRetry() throws Exception {
        initWithStoredRemoteConfig(false, false);
        ReflectionHelpers.setField(IterableApi.getInstance(), "authManager",
                new ImmediateRefreshAuthManager(IterableApi.getInstance()));
        server.enqueue(jwtErrorResponse());
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"" + IterableConstants.KEY_AUTO_RETRY + "\": true}"));

        IterableApi.getInstance().fetchRemoteConfiguration();
        assertNotNull(server.takeRequest(1, TimeUnit.SECONDS));
        RecordedRequest retried = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(retried);
        assertTrue(retried.getRequestUrl().toString().contains("/getRemoteConfiguration"));
        assertEquals(IterableConstants.HEADER_SDK_AUTH_FORMAT + ImmediateRefreshAuthManager.FRESH_TOKEN,
                retried.getHeader(IterableConstants.HEADER_SDK_AUTHORIZATION));
        shadowOf(getMainLooper()).idle();

        assertTrue(IterableApi.getInstance().remoteRetryConfig.isAutoRetryEnabled());
        assertTrue(storedAutoRetry());
    }

    @Test
    public void testUpdateEmailHandlersIgnoreJwtRefreshRetryResult() throws Exception {
        initWithEmailAndImmediateRefresh();
        server.enqueue(jwtErrorResponse());
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        IterableHelper.SuccessHandler success = mock(IterableHelper.SuccessHandler.class);
        IterableHelper.FailureHandler failure = mock(IterableHelper.FailureHandler.class);

        IterableApi.getInstance().updateEmail("new@email.com", success, failure);
        assertNotNull(server.takeRequest(1, TimeUnit.SECONDS));
        RecordedRequest retried = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(retried);
        assertTrue(retried.getRequestUrl().toString().contains("/" + IterableConstants.ENDPOINT_UPDATE_EMAIL));
        shadowOf(getMainLooper()).idle();

        verify(failure, times(1)).onFailure(any(), any());
        verify(success, never()).onSuccess(any());
    }

    private void initWithEmailAndImmediateRefresh() throws InterruptedException {
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder().setAutoPushRegistration(false).build());
        IterableApi.getInstance().setEmail("test@email.com");
        shadowOf(getMainLooper()).idle();
        while (server.takeRequest(100, TimeUnit.MILLISECONDS) != null) { }
        ReflectionHelpers.setField(IterableApi.getInstance(), "authManager",
                new ImmediateRefreshAuthManager(IterableApi.getInstance()));
    }

    private static MockResponse jwtErrorResponse() {
        return new MockResponse().setResponseCode(401)
                .setBody("{\"code\": \"" + IterableNetworkRetryClassifier.ERROR_CODE_INVALID_JWT_PAYLOAD
                        + "\", \"msg\": \"JWT token is expired\"}");
    }

    @Test
    public void testPendingPushOpenOnLateInitUsesSavedAutoRetry() throws Exception {
        IterableApi.initialize(getContext(), "apiKey");
        IterableApi.getInstance().setEmail("test@email.com");
        getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_SAVED_CONFIGURATION, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(IterableConstants.SHARED_PREFS_AUTO_RETRY_KEY, true)
                .commit();
        IterableRequestDispatcher dispatcher = mock(IterableRequestDispatcher.class);
        // A fresh, uninitialized instance, like a cold start where the push open arrives before initialize.
        IterableApi.sharedInstance = new IterableApi(mock(IterableInAppManager.class),
                mock(IterableEmbeddedManager.class), new IterablePushRegistration(pushRegistrationExecutor));
        IterableApi.sharedInstance.setRequestDispatcher(dispatcher);
        IterableActionRunner.IterableActionRunnerImpl originalActionRunner = IterableActionRunner.instance;
        IterableActionRunner.instance = mock(IterableActionRunner.IterableActionRunnerImpl.class);
        when(IterableActionRunner.instance.dispatchAction(any(), any(), any()))
                .thenReturn(IterableActionRunner.ActionDispatchResult.NOT_HANDLED);

        try {
            Intent intent = new Intent(IterableConstants.ACTION_PUSH_ACTION);
            intent.putExtra(IterableConstants.ITERABLE_DATA_KEY, IterableTestUtils.getResourceString("push_payload_custom_action.json"));
            intent.putExtra(IterableConstants.ITERABLE_DATA_ACTION_IDENTIFIER, IterableConstants.ITERABLE_ACTION_DEFAULT);
            new IterablePushActionReceiver().onReceive(getContext(), intent);
            assertTrue(IterablePushNotificationUtil.hasPendingAction());
            clearInvocations(dispatcher);

            IterableNetworkRetryPolicy policy = new IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).build();
            // The late init sends the pending push open, so the saved autoRetry has to be loaded before it.
            IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder()
                    .setAutoPushRegistration(false)
                    .setNetworkRetryPolicy(policy)
                    .build());

            ArgumentCaptor<IterableApiRequest> captor = ArgumentCaptor.forClass(IterableApiRequest.class);
            verify(dispatcher, atLeastOnce()).execute(captor.capture());
            IterableApiRequest firstPushOpen = null;
            for (IterableApiRequest request : captor.getAllValues()) {
                if (IterableConstants.ENDPOINT_TRACK_PUSH_OPEN.equals(request.resourcePath)) {
                    firstPushOpen = request;
                    break;
                }
            }
            assertNotNull(firstPushOpen);
            assertSame(policy, firstPushOpen.getNetworkRetryPolicy());
        } finally {
            IterableActionRunner.instance = originalActionRunner;
        }
    }

    // Request tests replace the client via setRequestDispatcher, so this checks the constructor's wiring too.
    @Test
    public void testApiClientSharesRetryConfigAndPolicyWithApi() {
        IterableApi api = new IterableApi();
        IterableNetworkRetryPolicy policy = new IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).build();
        api.config = new IterableConfig.Builder().setNetworkRetryPolicy(policy).build();
        assertSame(api.remoteRetryConfig, api.apiClient.getRemoteRetryConfig());
        assertSame(policy, api.apiClient.getNetworkRetryPolicy());

        api.setRequestDispatcher(mock(IterableRequestDispatcher.class));
        assertSame(api.remoteRetryConfig, api.apiClient.getRemoteRetryConfig());
        assertSame(policy, api.apiClient.getNetworkRetryPolicy());
    }

    @Test
    public void testOnlineRequestsGetNetworkRetryPolicyWhenRemoteAutoRetryIsOn() {
        IterableRequestDispatcher dispatcher = mock(IterableRequestDispatcher.class);
        IterableApi.sharedInstance.setRequestDispatcher(dispatcher);
        IterableNetworkRetryPolicy policy = new IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).build();
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder()
                .setAutoPushRegistration(false)
                .setNetworkRetryPolicy(policy)
                .build());
        IterableApi.getInstance().setEmail("test@email.com");
        IterableApi.getInstance().remoteRetryConfig.setAutoRetryEnabled(true);
        clearInvocations(dispatcher);

        IterableApi.getInstance().track("retriedEvent");

        ArgumentCaptor<IterableApiRequest> captor = ArgumentCaptor.forClass(IterableApiRequest.class);
        verify(dispatcher).execute(captor.capture());
        assertEquals(IterableConstants.ENDPOINT_TRACK, captor.getValue().resourcePath);
        assertSame(policy, captor.getValue().getNetworkRetryPolicy());
    }

    // A fresh holder anywhere here silently turns remote autoRetry off for stored requests.
    @Test
    public void testRemoteRetryConfigReachesTheOfflineProcessorAndTaskRunner() {
        IterableNetworkRetryPolicy policy = new IterableNetworkRetryPolicy.Builder().setRetryEnabled(true).build();
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder()
                .setAutoPushRegistration(false).setNetworkRetryPolicy(policy).build());
        IterableApi api = IterableApi.getInstance();
        api.apiClient.setOfflineProcessingEnabled(true);

        OfflineRequestProcessor processor = ReflectionHelpers.getField(api.apiClient, "offlineRequestProcessor");
        try {
            IterableTaskRunner taskRunner = ReflectionHelpers.getField(processor, "taskRunner");
            assertSame(api.remoteRetryConfig, ReflectionHelpers.getField(processor, "remoteRetryConfig"));
            assertSame(api.remoteRetryConfig, ReflectionHelpers.getField(taskRunner, "remoteRetryConfig"));
            IterableApiClient.NetworkRetryPolicyProvider policyProvider =
                    ReflectionHelpers.getField(processor, "networkRetryPolicyProvider");
            assertSame("offline processor should use the config's network retry policy",
                    policy, policyProvider.getNetworkRetryPolicy());
        } finally {
            processor.dispose();
        }
    }

    //region Consent Logging Tests - Direct Unit Tests
    //---------------------------------------------------------------------------------------

    @Test
    public void testTrackConsentForUser_WithValidConditions() throws Exception {
        // Setup: Configure for consent logging
        IterableIdentityResolution identityResolution = new IterableIdentityResolution(true, true);
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(true)
            .setIdentityResolution(identityResolution)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);

        // Set up conditions for consent logging
        IterableApi.getInstance().setVisitorUsageTracked(true);
        IterableApi.getInstance().setEmail("test@example.com");

        // Mock the API client to verify trackConsent is called
        IterableApiClient mockClient = mock(IterableApiClient.class);
        IterableApi.getInstance().apiClient = mockClient;

        // Execute: Call trackConsentForUser directly
        IterableApi.getInstance().trackConsentForUser("test@example.com", null, true);

        // Verify: trackConsent was called on the API client
        verify(mockClient).trackConsent(
            nullable(String.class),
            eq("test@example.com"),
            any(Long.class),
            eq(true)
        );
    }

    @Test
    public void testTrackConsentForUser_DoesNotCallWhenUnknownUserActivationDisabled() throws Exception {
        // Setup: Configure WITHOUT unknown user activation
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(false)  // Disabled!
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);

        // Set up other conditions
        IterableApi.getInstance().setVisitorUsageTracked(true);
        IterableApi.getInstance().setEmail("test@example.com");

        // Mock the API client
        IterableApiClient mockClient = mock(IterableApiClient.class);
        IterableApi.getInstance().apiClient = mockClient;

        // Execute: Call trackConsentForUser
        IterableApi.getInstance().trackConsentForUser("test@example.com", null, true);

        // Verify: trackConsent was NOT called (unknown user activation disabled)
        verify(mockClient, never()).trackConsent(any(), any(), any(Long.class), any(Boolean.class));
    }

    @Test
    public void testTrackConsentForUser_DoesNotCallWhenVisitorUsageNotTracked() throws Exception {
        // Setup: Configure for consent logging
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(true)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);

        // Set visitor usage NOT tracked
        IterableApi.getInstance().setVisitorUsageTracked(false);
        IterableApi.getInstance().setEmail("test@example.com");

        // Mock the API client
        IterableApiClient mockClient = mock(IterableApiClient.class);
        IterableApi.getInstance().apiClient = mockClient;

        // Execute: Call trackConsentForUser
        IterableApi.getInstance().trackConsentForUser("test@example.com", null, true);

        // Verify: trackConsent was NOT called (visitor usage not tracked)
        verify(mockClient, never()).trackConsent(any(), any(), any(Long.class), any(Boolean.class));
    }

    @Test
    public void testConsentLoggingConditions_AllTrue() throws Exception {
        // Setup: All conditions should be true
        IterableIdentityResolution identityResolution = new IterableIdentityResolution(true, true);
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(true)
            .setIdentityResolution(identityResolution)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);
        IterableApi.getInstance().setVisitorUsageTracked(true);

        // Clear consent logged flag
        SharedPreferences sharedPref = getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_FILE, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = sharedPref.edit();
        editor.remove(IterableConstants.SHARED_PREFS_CONSENT_LOGGED);
        editor.apply();

        IterableApi api = IterableApi.getInstance();

        // Verify all conditions are met
        assertTrue("enableUnknownUserActivation should be true", api.config.enableUnknownUserActivation);
        assertTrue("getVisitorUsageTracked should be true", api.getVisitorUsageTracked());
        assertTrue("getReplayOnVisitorToKnown should be true", api.config.identityResolution.getReplayOnVisitorToKnown());
        assertFalse("getConsentLogged should be false",
            sharedPref.getBoolean(IterableConstants.SHARED_PREFS_CONSENT_LOGGED, false));
    }

    @Test
    public void testConsentLoggingConditions_ConsentAlreadyLogged() throws Exception {
        // Setup
        IterableIdentityResolution identityResolution = new IterableIdentityResolution(true, true);
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(true)
            .setIdentityResolution(identityResolution)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);
        IterableApi.getInstance().setVisitorUsageTracked(true);

        // Set consent already logged
        SharedPreferences sharedPref = getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_FILE, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = sharedPref.edit();
        editor.putBoolean(IterableConstants.SHARED_PREFS_CONSENT_LOGGED, true);
        editor.apply();

        // Verify consent is already logged
        assertTrue("getConsentLogged should be true",
            sharedPref.getBoolean(IterableConstants.SHARED_PREFS_CONSENT_LOGGED, false));
    }

    @Test
    public void testRegisterDeviceTokenSuccessCallback_CreatesWrappedHandler() throws Exception {
        // Setup
        IterableIdentityResolution identityResolution = new IterableIdentityResolution(true, true);
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(true)
            .setIdentityResolution(identityResolution)
            .setAutoPushRegistration(false)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);
        IterableApi.getInstance().setVisitorUsageTracked(true);

        // Create a mock success handler
        IterableHelper.SuccessHandler originalHandler = mock(IterableHelper.SuccessHandler.class);

        // Set up user with success handler
        IterableApi.getInstance().setEmail("test@example.com", originalHandler, null);

        // Spy on the API client to capture the success handler passed to registerDeviceToken
        IterableApiClient mockClient = spy(IterableApi.getInstance().apiClient);
        IterableApi.getInstance().apiClient = mockClient;

        // Execute: Call registerDeviceToken
        IterableApi.getInstance().registerDeviceToken("test_token");

        // Wait for async thread
        Thread.sleep(100);
        shadowOf(getMainLooper()).idle();

        // Verify: registerDeviceToken was called with a success handler
        ArgumentCaptor<IterableHelper.SuccessHandler> successCaptor = ArgumentCaptor.forClass(IterableHelper.SuccessHandler.class);
        verify(mockClient, timeout(1000)).registerDeviceToken(
            eq("test@example.com"),
            nullable(String.class),
            nullable(String.class),
            any(String.class),
            eq("test_token"),
            nullable(JSONObject.class),
            any(),
            successCaptor.capture(),
            nullable(IterableHelper.FailureHandler.class)
        );

        // The captured handler should not be null (a wrapper was created)
        assertNotNull("Success handler should not be null", successCaptor.getValue());
    }

    @Test
    public void testRegisterDeviceTokenSuccessCallback_WithoutOriginalHandler() throws Exception {
        // Setup
        IterableIdentityResolution identityResolution = new IterableIdentityResolution(true, true);
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(true)
            .setIdentityResolution(identityResolution)
            .setAutoPushRegistration(false)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);
        IterableApi.getInstance().setVisitorUsageTracked(true);
        IterableApi.getInstance().setUserId("test_user_123");

        // Spy on the API client to capture the success handler passed to registerDeviceToken
        IterableApiClient mockClient = spy(IterableApi.getInstance().apiClient);
        IterableApi.getInstance().apiClient = mockClient;

        // Execute: Call registerDeviceToken without setting an explicit success handler
        IterableApi.getInstance().registerDeviceToken("test_token");

        // Wait for async thread
        Thread.sleep(100);
        shadowOf(getMainLooper()).idle();

        // Verify: registerDeviceToken was called with a success handler (the wrapper)
        ArgumentCaptor<IterableHelper.SuccessHandler> successCaptor = ArgumentCaptor.forClass(IterableHelper.SuccessHandler.class);
        verify(mockClient, timeout(1000)).registerDeviceToken(
            nullable(String.class),
            eq("test_user_123"),
            nullable(String.class),
            any(String.class),
            eq("test_token"),
            nullable(JSONObject.class),
            any(),
            successCaptor.capture(),
            nullable(IterableHelper.FailureHandler.class)
        );

        // The captured handler should not be null (wrapper was created for consent logging)
        assertNotNull("Success handler should not be null", successCaptor.getValue());
    }

    @Test
    public void testRegisterDeviceTokenIntegration_ConsentLoggingTriggered() throws Exception {
        // Setup: Mock server responses
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));  // for registerDeviceToken
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));  // for trackConsent

        // Setup: Configure for consent logging
        IterableIdentityResolution identityResolution = new IterableIdentityResolution(true, true);
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(true)
            .setIdentityResolution(identityResolution)
            .setAutoPushRegistration(false)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);

        // Set up conditions for consent logging
        IterableApi.getInstance().setVisitorUsageTracked(true);

        // Create a success handler and set user
        IterableHelper.SuccessHandler successHandler = mock(IterableHelper.SuccessHandler.class);
        IterableApi.getInstance().setEmail("test@example.com", successHandler, null);

        // Execute: Register device token
        IterableApi.getInstance().registerDeviceToken("test_token");

        // Wait for async operations
        Thread.sleep(200);
        shadowOf(getMainLooper()).idle();

        // Verify: At least 2 requests were made (registerDeviceToken + consent, potentially others for auth)
        assertTrue("Should have made at least 2 requests", server.getRequestCount() >= 2);

        // Verify: consent request was made (check all requests for it)
        boolean foundRegisterRequest = false;
        boolean foundConsentRequest = false;

        for (int i = 0; i < server.getRequestCount(); i++) {
            RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
            if (request != null) {
                if (request.getPath().contains("registerDeviceToken")) {
                    foundRegisterRequest = true;
                } else if (request.getPath().contains("unknownuser/consent")) {
                    foundConsentRequest = true;
                }
            }
        }

        assertTrue("Should have made registerDeviceToken request", foundRegisterRequest);
        assertTrue("Should have made consent request", foundConsentRequest);

        // Verify: Original success handler was called at least once
        verify(successHandler, atLeastOnce()).onSuccess(any(JSONObject.class));
    }

    @Test
    public void testRegisterDeviceTokenIntegration_ConsentLoggingNotTriggeredWhenDisabled() throws Exception {
        // Setup: Mock server response
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));  // for registerDeviceToken only

        // Setup: Configure WITHOUT consent logging (unknown user activation disabled)
        IterableConfig config = new IterableConfig.Builder()
            .setEnableUnknownUserActivation(false)  // Disabled
            .setAutoPushRegistration(false)
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);

        // Set up other conditions
        IterableApi.getInstance().setVisitorUsageTracked(true);
        IterableHelper.SuccessHandler successHandler = mock(IterableHelper.SuccessHandler.class);
        IterableApi.getInstance().setEmail("test@example.com", successHandler, null);

        // Execute: Register device token
        IterableApi.getInstance().registerDeviceToken("test_token");

        // Wait for async operations
        Thread.sleep(200);
        shadowOf(getMainLooper()).idle();

        // Verify: At least one request was made but no consent
        assertTrue("Should have made at least 1 request", server.getRequestCount() >= 1);

        // Verify: No consent request was made (check all requests)
        boolean foundRegisterRequest = false;
        boolean foundConsentRequest = false;

        for (int i = 0; i < server.getRequestCount(); i++) {
            RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
            if (request != null) {
                if (request.getPath().contains("registerDeviceToken")) {
                    foundRegisterRequest = true;
                } else if (request.getPath().contains("unknownuser/consent")) {
                    foundConsentRequest = true;
                }
            }
        }

        assertTrue("Should have made registerDeviceToken request", foundRegisterRequest);
        assertFalse("Should NOT have made consent request", foundConsentRequest);

        // Verify: Original success handler was called at least once
        verify(successHandler, atLeastOnce()).onSuccess(any(JSONObject.class));
    }

    //endregion

    @Test
    public void testSetEmailWithCallbackAndManualRegisterDeviceToken_NoDoubleCallback() throws Exception {
        // Setup: Mock server responses
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        IterableConfig config = new IterableConfig.Builder()
            .setAutoPushRegistration(false)
            .setPushIntegrationName("testIntegration")
            .build();

        IterableApi.initialize(getContext(), "apiKey", config);

        IterableHelper.SuccessHandler successHandler = mock(IterableHelper.SuccessHandler.class);

        IterableApi.getInstance().setEmail("test@example.com", successHandler, null);

        verify(successHandler, times(1)).onSuccess(any(JSONObject.class));

        IterableApi.getInstance().registerDeviceToken("test_token");

        Thread.sleep(200);
        shadowOf(getMainLooper()).idle();

        verify(successHandler, times(1)).onSuccess(any(JSONObject.class));

        RecordedRequest registerRequest = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull("Should have made registerDeviceToken request", registerRequest);
        assertTrue("Should be registerDeviceToken endpoint", registerRequest.getPath().contains("registerDeviceToken"));
    }

    //endregion

    //region Typed failures for setEmail/setUserId and local failures

    private static class TypedRecorder implements IterableHelper.FailureResultHandler {
        final List<IterableResponseObject.Failure> typed = new ArrayList<>();
        final List<String> legacy = new ArrayList<>();
        final List<Thread> threads = new ArrayList<>();

        @Override
        public void onFailure(@NonNull String reason, @Nullable JSONObject data) {
            legacy.add(reason);
        }

        @Override
        public void onFailureResult(@NonNull IterableResponseObject.Failure failure) {
            typed.add(failure);
            threads.add(Thread.currentThread());
        }

        IterableResponseObject.Failure single() {
            assertTrue("legacy method called: " + legacy, legacy.isEmpty());
            assertEquals(typed.toString(), 1, typed.size());
            return typed.get(0);
        }

        void assertSingleLocalFailure(String reason) {
            IterableResponseObject.Failure failure = single();
            assertEquals(IterableResponseObject.TerminalFailure.class, failure.getClass());
            assertEquals(IterableResponseObject.Category.SDK, failure.getCategory());
            assertEquals(reason, failure.getReason());
            assertNull(failure.getHttpStatusCode());
            assertNull(failure.getResponseJson());
            assertFalse(((IterableResponseObject.TerminalFailure) failure).isRetriesExhausted());
        }
    }

    private static final String BAD_PARAMS = "{\"msg\":\"Bad params\",\"code\":\"BadParams\"}";

    private void failPushRegistrationAfterLogin(boolean useEmail, IterableHelper.FailureHandler handler) throws Exception {
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder()
                .setPushIntegrationName("pushIntegration").setAutoPushRegistration(true).build());
        shadowOf(getMainLooper()).idle();
        if (useEmail) {
            IterableApi.getInstance().setEmail("test@email.com", null, handler);
        } else {
            IterableApi.getInstance().setUserId("userId", null, handler);
        }
        failPushRegistration("token");
    }

    private void failPushRegistration(String deviceToken) throws Exception {
        server.enqueue(new MockResponse().setResponseCode(400).setBody(BAD_PARAMS));
        IterableApi.getInstance().registerDeviceToken(deviceToken);
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertTrue(request.getPath().contains(IterableConstants.ENDPOINT_REGISTER_DEVICE_TOKEN));
        awaitPushExecutor();
        shadowOf(getMainLooper()).idle();
    }

    private static void awaitPushExecutor() throws InterruptedException {
        CountDownLatch drained = new CountDownLatch(1);
        IterableExecutors.push().execute(drained::countDown);
        assertTrue(drained.await(1, TimeUnit.SECONDS));
    }

    private boolean consentLogged() {
        return getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_FILE, Context.MODE_PRIVATE)
                .getBoolean(IterableConstants.SHARED_PREFS_CONSENT_LOGGED, false);
    }

    @Test
    public void testSetEmailAndSetUserIdPushRegistrationFailureIsTyped() throws Exception {
        for (boolean useEmail : new boolean[]{true, false}) {
            reInitIterableApi();
            TypedRecorder recorder = new TypedRecorder();
            failPushRegistrationAfterLogin(useEmail, recorder);
            IterableResponseObject.Failure failure = recorder.single();
            assertEquals(IterableResponseObject.TerminalFailure.class, failure.getClass());
            assertEquals(IterableResponseObject.Category.CLIENT_ERROR, failure.getCategory());
            assertEquals(Integer.valueOf(400), failure.getHttpStatusCode());
            assertEquals("Bad params", failure.getReason());
            assertEquals(getMainLooper().getThread(), recorder.threads.get(0));

            failPushRegistration("token2");
            assertEquals(recorder.typed.toString(), 1, recorder.typed.size());
        }
    }

    @Test
    public void testPushRegistrationFailureAfterLoginLogsVisitorConsent() throws Exception {
        SharedPreferences prefs = getContext().getSharedPreferences(IterableConstants.SHARED_PREFS_FILE, Context.MODE_PRIVATE);
        Map<String, ?> saved = new HashMap<>(prefs.getAll());
        try {
            for (boolean withHandler : new boolean[]{true, false}) {
                reInitIterableApi();
                server.setDispatcher(new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) {
                        if (request.getPath().contains(IterableConstants.ENDPOINT_REGISTER_DEVICE_TOKEN)) {
                            return new MockResponse().setResponseCode(400).setBody(BAD_PARAMS);
                        }
                        return new MockResponse().setResponseCode(200).setBody("{}");
                    }
                });
                prefs.edit().clear().commit();
                IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder()
                        .setPushIntegrationName("pushIntegration").setAutoPushRegistration(false)
                        .setEnableUnknownUserActivation(true)
                        .setIdentityResolution(new IterableIdentityResolution(true, true)).build());
                IterableApi.getInstance().setVisitorUsageTracked(true);
                TypedRecorder recorder = new TypedRecorder();
                IterableApi.getInstance().setEmail("test@email.com", null, withHandler ? recorder : null);
                shadowOf(getMainLooper()).idle();
                assertFalse(consentLogged());
                IterableApi.getInstance().registerDeviceToken("token");
                RecordedRequest request;
                do {
                    request = server.takeRequest(1, TimeUnit.SECONDS);
                    assertNotNull(request);
                } while (!request.getPath().contains(IterableConstants.ENDPOINT_REGISTER_DEVICE_TOKEN));
                awaitPushExecutor();
                shadowOf(getMainLooper()).idle();
                assertTrue("consent logged, handler=" + withHandler, consentLogged());
                if (withHandler) {
                    recorder.single();
                }
            }
        } finally {
            restorePrefs(prefs, saved);
        }
    }

    @SuppressWarnings("unchecked")
    private static void restorePrefs(SharedPreferences prefs, Map<String, ?> saved) {
        SharedPreferences.Editor editor = prefs.edit().clear();
        for (Map.Entry<String, ?> entry : saved.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Boolean) {
                editor.putBoolean(entry.getKey(), (Boolean) value);
            } else if (value instanceof Integer) {
                editor.putInt(entry.getKey(), (Integer) value);
            } else if (value instanceof Long) {
                editor.putLong(entry.getKey(), (Long) value);
            } else if (value instanceof Float) {
                editor.putFloat(entry.getKey(), (Float) value);
            } else if (value instanceof String) {
                editor.putString(entry.getKey(), (String) value);
            } else if (value instanceof Set) {
                editor.putStringSet(entry.getKey(), (Set<String>) value);
            }
        }
        editor.commit();
    }

    @Test
    public void testSetEmailAndSetUserIdPushRegistrationFailureLegacyArgs() throws Exception {
        for (boolean useEmail : new boolean[]{true, false}) {
            reInitIterableApi();
            List<String> reasons = new ArrayList<>();
            List<String> bodies = new ArrayList<>();
            List<Thread> threads = new ArrayList<>();
            failPushRegistrationAfterLogin(useEmail, (reason, data) -> {
                reasons.add(reason);
                bodies.add(String.valueOf(data));
                threads.add(Thread.currentThread());
            });
            assertEquals(1, reasons.size());
            assertEquals("Bad params", reasons.get(0));
            assertEquals("{\"msg\":\"Bad params\",\"code\":\"BadParams\",\"httpStatusCode\":400}", bodies.get(0));
            assertEquals(getMainLooper().getThread(), threads.get(0));
        }
    }

    @Test
    public void testSetEmailWithJwtAndNoTokenDeliversTypedLocalFailure() throws Exception {
        IterableAuthHandler authHandler = mock(IterableAuthHandler.class);
        IterableApi.initialize(getContext(), "apiKey", new IterableConfig.Builder()
                .setAuthHandler(authHandler).setAutoPushRegistration(false).build());
        TypedRecorder recorder = new TypedRecorder();
        // A token at login keeps the auth handler from being asked, so no auth retry timer outlives the test.
        IterableApi.getInstance().setEmail("test@email.com", "token", null, recorder);
        IterableApi.getInstance().setAuthToken(null, true);
        shadowOf(getMainLooper()).idle();
        recorder.assertSingleLocalFailure("JWT authentication is enabled but no valid authToken is available");
        verifyNoMoreInteractions(authHandler);
        assertNull(IterableApi.getInstance().getAuthManager().scheduledRefreshTask);
    }

    @Test
    public void testUpdateEmailBeforeLoginDeliversTypedLocalFailure() throws Exception {
        IterableApi.initialize(getContext(), "apiKey");
        TypedRecorder recorder = new TypedRecorder();
        IterableApi.getInstance().updateEmail("new@email.com", null, recorder);
        recorder.assertSingleLocalFailure("The Iterable SDK must be initialized with email or userId before calling updateEmail");

        List<String> legacy = new ArrayList<>();
        IterableApi.getInstance().updateEmail("new@email.com", null, (reason, data) -> legacy.add(reason + "|" + data));
        assertEquals(1, legacy.size());
        assertEquals("The Iterable SDK must be initialized with email or userId before calling updateEmail|null", legacy.get(0));
    }

    @Test
    public void testInAppConsumeUnknownMessageDeliversTypedLocalFailure() throws Exception {
        IterableApi.initialize(getContext(), "apiKey");
        IterableApi.getInstance().setEmail("test@email.com");
        TypedRecorder recorder = new TypedRecorder();
        IterableApi.getInstance().inAppConsume("unknownMessageId", null, recorder);
        recorder.assertSingleLocalFailure("inAppConsume: message is null");
    }

    @Test
    public void testEmptyInAppManagerDeliversTypedLocalFailure() {
        EmptyInAppManager manager = new EmptyInAppManager();
        TypedRecorder setRead = new TypedRecorder();
        manager.setRead(mock(IterableInAppMessage.class), true, null, setRead);
        setRead.assertSingleLocalFailure("Iterable SDK is not initialized");
        TypedRecorder remove = new TypedRecorder();
        manager.removeMessage(mock(IterableInAppMessage.class), null, null, null, remove);
        remove.assertSingleLocalFailure("Iterable SDK is not initialized");
    }

    //endregion

}
