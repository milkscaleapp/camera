package com.milkscaleapp.camera

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps a sequential offline copy of every public video asset in the Camera GitHub release.
 * Files live in app-private filesDir/offline_videos and are available without network access.
 */
class OfflineVideoSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val folder = File(applicationContext.filesDir, "offline_videos")
        if (!folder.exists() && !folder.mkdirs()) return@withContext Result.retry()

        try {
            val assets = fetchVideoAssets()
            if (assets.isEmpty()) {
                setProgressAsync(Data.Builder().putInt("progress", 100).putInt("done", 0).putInt("total", 0).build())
                return@withContext Result.success()
            }

            val totalBytes = assets.sumOf { it.second }
            var completedBytes = 0L
            var done = 0
            for ((name, size, downloadUrl) in assets) {
                if (isStopped) return@withContext Result.failure()
                val safeName = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
                val target = File(folder, safeName)
                if (target.isFile && target.length() == size && size > 0L) {
                    done++
                    completedBytes += size
                    publishProgress(safeName, 100, done, assets.size, completedBytes, totalBytes)
                    continue
                }

                val temp = File(folder, "$safeName.part")
                if (temp.exists()) temp.delete()
                val connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30000
                    readTimeout = 60000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Camera-Android-App")
                    setRequestProperty("Accept", "application/octet-stream")
                }
                try {
                    val code = connection.responseCode
                    if (code !in 200..299) throw java.io.IOException("Download failed: HTTP $code")
                    val expected = connection.contentLengthLong.takeIf { it > 0L } ?: size
                    var received = 0L
                    connection.inputStream.buffered(256 * 1024).use { input ->
                        FileOutputStream(temp).buffered(256 * 1024).use { output ->
                            val buffer = ByteArray(256 * 1024)
                            while (true) {
                                if (isStopped) throw InterruptedException("Download cancelled")
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                received += count
                                val percent = if (expected > 0L) ((received * 100L) / expected).toInt().coerceIn(0, 99) else 0
                                publishProgress(safeName, percent, done, assets.size, completedBytes + received, totalBytes)
                            }
                            output.flush()
                        }
                    }
                    if (size > 0L && temp.length() != size) throw java.io.IOException("Incomplete video download: $safeName")
                    if (target.exists() && !target.delete()) throw java.io.IOException("Could not replace $safeName")
                    if (!temp.renameTo(target)) {
                        temp.copyTo(target, overwrite = true)
                        temp.delete()
                    }
                    done++
                    completedBytes += target.length()
                    publishProgress(safeName, 100, done, assets.size, completedBytes, totalBytes)
                } finally {
                    connection.disconnect()
                    if (temp.exists()) temp.delete()
                }
            }
            setProgressAsync(Data.Builder().putString("currentName", "").putInt("progress", 100)
                .putInt("done", done).putInt("total", assets.size)
                .putLong("downloadedBytes", totalBytes).putLong("totalBytes", totalBytes).build())
            Result.success()
        } catch (e: InterruptedException) {
            Result.failure()
        } catch (e: Exception) {
            android.util.Log.e("OfflineVideoSync", "Offline video sync failed", e)
            Result.retry()
        }
    }

    private fun publishProgress(name: String, percent: Int, done: Int, total: Int, downloaded: Long, totalBytes: Long) {
        setProgressAsync(Data.Builder()
            .putString("currentName", name)
            .putInt("progress", percent)
            .putInt("done", done)
            .putInt("total", total)
            .putLong("downloadedBytes", downloaded)
            .putLong("totalBytes", totalBytes)
            .build())
    }

    private fun fetchVideoAssets(): List<Triple<String, Long, String>> {
        val result = mutableListOf<Triple<String, Long, String>>()
        var page = 1
        val seen = mutableSetOf<String>()
        while (page <= 10) {
            val connection = (URL("https://api.github.com/repos/milkscaleapp/camera/releases?per_page=100&page=$page")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 30000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Camera-Android-App")
            }
            val array: JSONArray
            try {
                if (connection.responseCode !in 200..299) throw java.io.IOException("GitHub API HTTP ${connection.responseCode}")
                array = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
            } finally {
                connection.disconnect()
            }
            for (i in 0 until array.length()) {
                val release = array.getJSONObject(i)
                val assets = release.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val asset = assets.getJSONObject(j)
                    val name = asset.optString("name")
                    val url = asset.optString("browser_download_url")
                    val size = asset.optLong("size", 0L)
                    if (name.matches(Regex("(?i).+\\.(mp4|m4v|mov|webm)")) && url.startsWith("https://") && size > 0L && seen.add(name)) {
                        result.add(Triple(name, size, url))
                    }
                }
            }
            if (array.length() < 100) break
            page++
        }
        return result
    }
}
