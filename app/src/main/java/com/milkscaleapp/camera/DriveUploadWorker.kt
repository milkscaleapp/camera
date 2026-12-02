package com.milkscaleapp.camera

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.android.gms.auth.GoogleAuthException
import java.io.File
import java.io.IOException

class DriveUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val path = inputData.getString("path") ?: return Result.failure()
        val account = inputData.getString("account") ?: return Result.failure()
        return try {
            if (DriveUploader.upload(applicationContext, File(path), account)) Result.success() else Result.retry()
        } catch (e: IOException) {
            Result.retry()
        } catch (e: GoogleAuthException) {
            Result.failure()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}