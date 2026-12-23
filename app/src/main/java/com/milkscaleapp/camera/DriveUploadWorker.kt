package com.milkscaleapp.camera

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.google.android.gms.auth.GoogleAuthException
import java.io.File
import java.io.IOException

class DriveUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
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
            val ok = DriveUploader.upload(
                applicationContext, clip, account,
                onProgress = { percent ->
                    setProgressAsync(Data.Builder().putInt("progress", percent).build())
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
}
