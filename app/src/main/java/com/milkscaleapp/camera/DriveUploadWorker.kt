package com.milkscaleapp.camera

import android.content.Context
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.auth.GoogleAuthException
import java.io.File
import java.io.IOException

class DriveUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val uriText = inputData.getString("uri") ?: return Result.failure()
        val account = inputData.getString("account") ?: return Result.failure()
        return try {
            val temp = File.createTempFile("camera-upload-", ".mp4", applicationContext.cacheDir)
            applicationContext.contentResolver.openInputStream(Uri.parse(uriText))?.use { input ->
                temp.outputStream().use { input.copyTo(it) }
            } ?: return Result.retry()
            val ok = try { DriveUploader.upload(applicationContext, temp, account) } finally { temp.delete() }
            if (ok) Result.success() else Result.retry()
        } catch (e: IOException) { Result.retry() }
        catch (e: GoogleAuthException) { Result.failure() }
        catch (e: Exception) { Result.retry() }
    }
}