package com.milkscaleapp.camera

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.google.android.gms.auth.GoogleAuthException
import java.io.File
import java.io.IOException

class DriveUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0)

    override suspend fun doWork(): Result {
        val filePath = inputData.getString("filePath") ?: return Result.failure()
        val account = inputData.getString("account") ?: return Result.failure()
        val clip = File(filePath)
        val cancelPrefs = applicationContext.getSharedPreferences("upload_cancellations", Context.MODE_PRIVATE)
        if (cancelPrefs.getBoolean(id.toString(), false)) {
            clip.delete()
            cancelPrefs.edit().remove(id.toString()).apply()
            return Result.success()
        }
        if (!clip.exists()) {
            Log.e("DriveUploadWorker", "Pending clip missing: $filePath")
            return Result.failure()
        }
        return try {
            // Run as a data-sync foreground worker so large clips keep uploading reliably
            // while the camera records the next segment or the app is not on screen.
            setForeground(foregroundInfo(0))
            val ok = DriveUploader.upload(
                applicationContext, clip, account,
                onProgress = { percent ->
                    setProgressAsync(Data.Builder().putInt("progress", percent).build())
                    notifyProgress(percent)
                },
                shouldCancel = { cancelPrefs.getBoolean(id.toString(), false) }
            )
            if (ok) {
                if (!clip.delete()) Log.w("DriveUploadWorker", "Uploaded clip could not be deleted: $filePath")
                val prefs = applicationContext.getSharedPreferences("upload_counts", Context.MODE_PRIVATE)
                prefs.edit().putInt("uploaded", prefs.getInt("uploaded", 0) + 1).apply()
                Result.success()
            } else {
                Log.e("DriveUploadWorker", "DriveUploader returned false for $filePath")
                Result.retry()
            }
        } catch (e: UploadCancelledException) {
            Log.i("DriveUploadWorker", "Upload cancelled by user: $filePath")
            clip.delete()
            cancelPrefs.edit().remove(id.toString()).apply()
            Result.success()
        } catch (e: GoogleAuthException) {
            Log.e("DriveUploadWorker", "Google authorization failed; will retry", e)
            Result.retry()
        } catch (e: IOException) {
            Log.e("DriveUploadWorker", "Network or Drive upload failed; will retry", e)
            Result.retry()
        } catch (e: Exception) {
            Log.e("DriveUploadWorker", "Unexpected upload failure; will retry", e)
            Result.retry()
        }
    }

    private fun foregroundInfo(percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Drive video uploads", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val icon = applicationContext.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_sys_upload
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle("Uploading video to Google Drive")
            .setContentText("$percent% uploaded")
            .setProgress(100, percent.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun notifyProgress(percent: Int) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, foregroundInfo(percent).notification)
    }

    companion object {
        private const val CHANNEL_ID = "drive_video_uploads"
        private const val NOTIFICATION_ID = 7401
    }
}
