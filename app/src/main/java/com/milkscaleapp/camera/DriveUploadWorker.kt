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
        val account = inputData.getString("account").orEmpty()
        val clip = File(filePath)
        val cancelPrefs = applicationContext.getSharedPreferences("upload_cancellations", Context.MODE_PRIVATE)
        val stagePrefs = applicationContext.getSharedPreferences("upload_stages", Context.MODE_PRIVATE)
        val pausePrefs = applicationContext.getSharedPreferences("upload_pauses", Context.MODE_PRIVATE)
        val errorPrefs = applicationContext.getSharedPreferences("upload_errors", Context.MODE_PRIVATE)
        val driveKey = "drive_${clip.name}"
        val githubKey = "github_${clip.name}"
        if (cancelPrefs.getBoolean(id.toString(), false)) {
            clip.delete()
            stagePrefs.edit().remove(driveKey).remove(githubKey).apply()
            pausePrefs.edit().remove(clip.name).apply()
            cancelPrefs.edit().remove(id.toString()).apply()
            return Result.success()
        }
        if (!clip.exists()) {
            Log.e("DriveUploadWorker", "Pending clip missing: $filePath")
            return Result.failure()
        }
        return try {
            setForeground(foregroundInfo(0))
            val githubToken = GitHubTokenStore.get(applicationContext)
            if (account.isBlank() && githubToken.isNullOrBlank()) {
                throw IOException("Connect Google Drive or GitHub before uploading videos")
            }
            setProgressAsync(Data.Builder()
                .putInt("progress", 0)
                .putBoolean("drive_done", stagePrefs.getBoolean(driveKey, false) || account.isBlank())
                .putBoolean("github_done", stagePrefs.getBoolean(githubKey, false) || githubToken.isNullOrBlank())
                .build())

            if (account.isNotBlank() && !stagePrefs.getBoolean(driveKey, false)) {
                val ok = DriveUploader.upload(
                    applicationContext, clip, account,
                    onProgress = { bytesSent, bytesTotal ->
                        val percent = if (bytesTotal > 0L) ((bytesSent * 100L) / bytesTotal).toInt().coerceIn(0, 100) else 0
                        val shown = if (githubToken.isNullOrBlank()) percent else percent / 2
                        setProgressAsync(Data.Builder().putInt("progress", shown)
                            .putLong("bytes_sent", bytesSent)
                            .putLong("bytes_total", bytesTotal)
                            .putBoolean("drive_done", false)
                            .putBoolean("github_done", stagePrefs.getBoolean(githubKey, false) || githubToken.isNullOrBlank()).build())
                        notifyProgress(shown)
                    },
                    shouldCancel = { cancelPrefs.getBoolean(id.toString(), false) },
                    shouldPause = { pausePrefs.getBoolean(clip.name, false) }
                )
                if (!ok) throw IOException("Google Drive upload did not complete")
                stagePrefs.edit().putBoolean(driveKey, true).apply()
                setProgressAsync(Data.Builder().putInt("progress", if (githubToken.isNullOrBlank()) 100 else 50)
                    .putBoolean("drive_done", true)
                    .putBoolean("github_done", githubToken.isNullOrBlank() || stagePrefs.getBoolean(githubKey, false)).build())
            }

            if (!githubToken.isNullOrBlank() && !stagePrefs.getBoolean(githubKey, false)) {
                if (pausePrefs.getBoolean(clip.name, false)) throw UploadPausedException()
                if (cancelPrefs.getBoolean(id.toString(), false)) throw UploadCancelledException()
                if (cancelPrefs.getBoolean(id.toString(), false)) throw UploadCancelledException()
                GitHubReleaseUploader.upload(
                    clip, githubToken,
                    onProgress = { percent ->
                        val shown = if (account.isBlank()) percent else 50 + percent / 2
                        setProgressAsync(Data.Builder().putInt("progress", shown)
                            .putBoolean("drive_done", account.isBlank() || stagePrefs.getBoolean(driveKey, false))
                            .putBoolean("github_done", false).build())
                        notifyProgress(shown)
                    },
                    shouldCancel = { cancelPrefs.getBoolean(id.toString(), false) }
                )
                stagePrefs.edit().putBoolean(githubKey, true).apply()
                setProgressAsync(Data.Builder().putInt("progress", 100)
                    .putBoolean("drive_done", account.isBlank() || stagePrefs.getBoolean(driveKey, false))
                    .putBoolean("github_done", true).build())
            }

            if (!clip.delete()) Log.w("DriveUploadWorker", "Uploaded clip could not be deleted: $filePath")
            stagePrefs.edit().remove(driveKey).remove(githubKey).apply()
            pausePrefs.edit().remove(clip.name).apply()
            errorPrefs.edit().remove(clip.name).apply()
            postResultNotification(
                clip,
                "Video upload complete",
                if (account.isNotBlank() && !githubToken.isNullOrBlank()) "Saved to Google Drive and GitHub"
                else if (account.isNotBlank()) "Saved to Google Drive"
                else "Saved to GitHub",
                failed = false
            )
            Result.success()
        } catch (e: UploadPausedException) {
            // Finish this WorkManager chain slot so the next queued video can upload.
            // The local file and completed destination stages are retained for resume.
            Log.i("DriveUploadWorker", "Upload paused by user: $filePath")
            Result.success()
        } catch (e: UploadCancelledException) {
            Log.i("DriveUploadWorker", "Upload cancelled by user: $filePath")
            stagePrefs.edit().remove(driveKey).remove(githubKey).apply()
            pausePrefs.edit().remove(clip.name).apply()
            cancelPrefs.edit().remove(id.toString()).apply()
            Result.success()
        } catch (e: GoogleAuthException) {
            val detail = "Google authorization: " + (e.message ?: e.javaClass.simpleName)
            Log.e("DriveUploadWorker", "Google authorization failed (attempt ${runAttemptCount + 1})", e)
            errorPrefs.edit().putString(clip.name, detail).apply()
            if (runAttemptCount < 2) Result.retry() else {
                postResultNotification(clip, "Video upload failed", detail, failed = true)
                Result.success()
            }
        } catch (e: IOException) {
            val detail = e.message ?: "Drive upload failed"
            Log.e("DriveUploadWorker", "Upload failed (attempt ${runAttemptCount + 1})", e)
            errorPrefs.edit().putString(clip.name, detail).apply()
            if (runAttemptCount < 2) Result.retry() else {
                postResultNotification(clip, "Video upload failed", detail, failed = true)
                Result.success()
            }
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            Log.e("DriveUploadWorker", "Unexpected upload failure (attempt ${runAttemptCount + 1})", e)
            errorPrefs.edit().putString(clip.name, detail).apply()
            if (runAttemptCount < 2) Result.retry() else {
                postResultNotification(clip, "Video upload failed", detail, failed = true)
                Result.success()
            }
        }
    }

    private fun postResultNotification(clip: File, title: String, message: String, failed: Boolean) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(RESULT_CHANNEL_ID, "Upload results", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val icon = applicationContext.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_sys_upload_done
        val notification = NotificationCompat.Builder(applicationContext, RESULT_CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText("$message · ${clip.name}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$message\n${clip.name}"))
            .setAutoCancel(true)
            .setOngoing(false)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        manager.notify(RESULT_NOTIFICATION_BASE + (clip.name.hashCode() and 0x3fffffff), notification)
    }

    private fun foregroundInfo(percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Video uploads", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val icon = applicationContext.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_sys_upload
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle("Uploading video")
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
        private const val CHANNEL_ID = "camera_video_uploads"
        private const val NOTIFICATION_ID = 7401
        private const val RESULT_CHANNEL_ID = "camera_upload_results"
        private const val RESULT_NOTIFICATION_BASE = 18000
    }
}
