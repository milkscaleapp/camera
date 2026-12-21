package com.milkscaleapp.camera

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.auth.GoogleAuthException
import java.io.File
import java.io.IOException

class DriveUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val filePath = inputData.getString("filePath") ?: return Result.failure()
        val account = inputData.getString("account") ?: return Result.failure()
        val clip = File(filePath)
        if (!clip.exists()) return Result.failure()
        return try {
            val ok = DriveUploader.upload(applicationContext, clip, account)
            if (ok) {
                clip.delete()
                val prefs = applicationContext.getSharedPreferences("upload_counts", Context.MODE_PRIVATE)
                prefs.edit().putInt("uploaded", prefs.getInt("uploaded", 0) + 1).apply()
                Result.success()
            } else Result.retry()
        } catch (e: IOException) { Result.retry() }
        catch (e: GoogleAuthException) { Result.failure() }
        catch (e: Exception) { Result.retry() }
    }
}