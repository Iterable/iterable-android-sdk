package com.iterable.iterableapi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.annotation.WorkerThread
import androidx.core.app.NotificationCompat
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject

internal class IterableNotificationWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    companion object {
        private const val TAG = "IterableNotificationWorker"
        private const val FOREGROUND_NOTIFICATION_ID = 10101

        // Must never be the push channel id: Android won't raise a channel's importance after it is created.
        private const val FOREGROUND_CHANNEL_ID = "iterable_push_processing"

        // createNotificationChannel throws on an empty name, which would fail the work and drop the push.
        private const val FOREGROUND_CHANNEL_FALLBACK_NAME = "Push notification processing"

        const val KEY_NOTIFICATION_DATA_JSON = "notification_data_json"
        const val EXTRA_MESSAGE_ID = "iterable_message_id"

        @JvmStatic
        fun createInputData(extras: Bundle): Data {
            val jsonObject = JSONObject()
            for (key in extras.keySet()) {
                val value = extras.getString(key)
                if (value != null) {
                    jsonObject.put(key, value)
                }
            }

            return Data.Builder()
                .putString(KEY_NOTIFICATION_DATA_JSON, jsonObject.toString())
                .build()
        }
    }

    override fun getForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = applicationContext
                .getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val channel = NotificationChannel(
                FOREGROUND_CHANNEL_ID,
                applicationContext.getString(R.string.iterable_push_processing_channel_name)
                    .takeIf { it.isNotBlank() } ?: FOREGROUND_CHANNEL_FALLBACK_NAME,
                NotificationManager.IMPORTANCE_LOW
            )
            channel.setShowBadge(false)
            notificationManager?.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(applicationContext, FOREGROUND_CHANNEL_ID)
            .setSmallIcon(IterableNotificationHelper.getIconId(applicationContext))
            .setContentTitle(getAppName())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        return ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
    }

    private fun getAppName(): String {
        return applicationContext.applicationInfo
            .loadLabel(applicationContext.packageManager).toString()
    }

    @WorkerThread
    override fun doWork(): Result {
        IterableLogger.d(TAG, "Starting notification processing in Worker")

        try {
            val jsonString = inputData.getString(KEY_NOTIFICATION_DATA_JSON)

            if (jsonString == null || jsonString.isEmpty()) {
                IterableLogger.e(TAG, "No notification data provided to Worker")
                return Result.failure()
            }

            val extras = jsonToBundle(jsonString)

            if (extras.keySet().size == 0) {
                IterableLogger.e(TAG, "Deserialized bundle is empty")
                return Result.failure()
            }

            val notificationBuilder = IterableNotificationHelper.createNotification(
                applicationContext,
                extras
            )

            if (notificationBuilder == null) {
                IterableLogger.w(TAG, "Notification builder is null, skipping")
                return Result.success()
            }

            val messageId = notificationBuilder.iterableNotificationData?.messageId
            // Only on API 31+ does an expedited job with a network constraint bypass the standby/Doze network block.
            val canRetryImage = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !messageId.isNullOrEmpty()
            if (canRetryImage) {
                notificationBuilder.extras.putString(EXTRA_MESSAGE_ID, messageId)
            }

            IterableNotificationHelper.postNotificationOnDevice(
                applicationContext,
                notificationBuilder
            )

            IterableLogger.d(TAG, "Notification posted successfully")

            if (canRetryImage && notificationBuilder.imageDownloadFailed) {
                try {
                    IterableNotificationWorkScheduler(applicationContext).scheduleImageRetry(
                        extras, notificationBuilder.requestCode, System.currentTimeMillis()
                    )
                } catch (e: Exception) {
                    IterableLogger.e(TAG, "Failed to schedule notification image retry", e)
                }
            }
            return Result.success()

        } catch (e: Exception) {
            IterableLogger.e(TAG, "Error processing notification in Worker", e)
            return Result.retry()
        }
    }

    private fun jsonToBundle(jsonString: String): Bundle {
        val bundle = Bundle()
        try {
            val jsonObject = JSONObject(jsonString)
            val keys = jsonObject.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = jsonObject.getString(key)
                bundle.putString(key, value)
            }
        } catch (e: Exception) {
            IterableLogger.e(TAG, "Error parsing notification JSON: ${e.message}", e)
        }
        return bundle
    }
}
