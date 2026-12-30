package com.milkscaleapp.camera

import android.accounts.Account
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.google.android.gms.auth.GoogleAuthUtil
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class DriveVideoFile(val id: String, val name: String, val size: String?, val modifiedTime: String?, val durationMillis: Long?)

class UploadCancelledException : Exception("Upload cancelled by user")
class UploadPausedException : Exception("Upload paused by user")

object DriveUploader {
    private const val TAG = "DriveUploader"
    private const val FOLDER_NAME = "Camera app videos"
    private const val MIME_FOLDER = "application/vnd.google-apps.folder"
    private const val DRIVE_SCOPE = "oauth2:https://www.googleapis.com/auth/drive.file"

    fun upload(
        context: Context,
        file: File,
        accountName: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        shouldCancel: () -> Boolean = { false },
        shouldPause: () -> Boolean = { false }
    ): Boolean {
        if (shouldCancel()) throw UploadCancelledException()
        if (shouldPause()) throw UploadPausedException()
        if (!file.exists() || file.length() == 0L) throw IOException("Video file missing or empty")
        if (!isOnline(context)) throw IOException("No validated internet connection")
        if (accountName.isBlank()) throw IOException("Google account email is missing")

        val token = GoogleAuthUtil.getToken(context, Account(accountName, "com.google"), DRIVE_SCOPE)
        val folderId = findOrCreateFolder(token)
        val boundary = "----CameraApp" + System.currentTimeMillis()
        val metadata = JSONObject().put("name", file.name).put("mimeType", "video/mp4")
            .put("parents", JSONArray().put(folderId)).toString().toByteArray(Charsets.UTF_8)
        val header = ("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n").toByteArray(Charsets.UTF_8)
        val fileHeader = ("\r\n--$boundary\r\nContent-Type: video/mp4\r\n\r\n").toByteArray(Charsets.UTF_8)
        val footer = ("\r\n--$boundary--\r\n").toByteArray(Charsets.UTF_8)
        val totalSize = file.length()
        val bodyLength = header.size.toLong() + metadata.size + fileHeader.size + totalSize + footer.size
        val connection = URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name")
            .openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 30000
            connection.readTimeout = 600000
            connection.useCaches = false
            connection.setFixedLengthStreamingMode(bodyLength)
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
            var sent = 0L
            var lastProgressAt = System.nanoTime()
            onProgress(0L, totalSize)
            // Buffer both disk reads and network writes. Progress callbacks are deliberately
            // throttled: WorkManager database writes + notification updates for every 256 KB
            // were adding avoidable overhead to large video uploads.
            BufferedOutputStream(connection.outputStream, 1024 * 1024).use { output ->
                output.write(header)
                output.write(metadata)
                output.write(fileHeader)
                val buffer = ByteArray(1024 * 1024)
                BufferedInputStream(file.inputStream(), 1024 * 1024).use { input ->
                    while (true) {
                        if (shouldCancel()) throw UploadCancelledException()
                        if (shouldPause()) throw UploadPausedException()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        sent += count
                        val now = System.nanoTime()
                        if (now - lastProgressAt >= 1_000_000_000L || sent == totalSize) {
                            onProgress(sent, totalSize)
                            lastProgressAt = now
                        }
                    }
                }
                output.write(footer)
                output.flush()
            }
            val code = connection.responseCode
            val body = responseBody(connection)
            if (code !in 200..299) throw IOException("Drive multipart upload HTTP $code: $body")
            if (sent != totalSize) throw IOException("Drive upload ended early ($sent/$totalSize bytes)")
            context.getSharedPreferences("drive_upload_sessions", Context.MODE_PRIVATE).edit().remove(file.name).apply()
            onProgress(totalSize, totalSize)
            Log.i(TAG, "Uploaded ${file.name} using original multipart Drive upload")
            return true
        } finally {
            connection.disconnect()
        }
    }

    private fun acknowledgedBytes(range: String?): Long {
        if (range.isNullOrBlank()) return 0L
        val match = Regex("bytes=0-(\\d+)").find(range.trim()) ?: return 0L
        return (match.groupValues[1].toLongOrNull() ?: -1L) + 1L
    }

    fun listUploadedFiles(context: Context, accountName: String): List<DriveVideoFile> {
        val token = GoogleAuthUtil.getToken(context, Account(accountName, "com.google"), DRIVE_SCOPE)
        val folderId = findOrCreateFolder(token)
        val result = mutableListOf<DriveVideoFile>()
        var pageToken: String? = null
        do {
            val query = "'$folderId' in parents and trashed=false and mimeType='video/mp4'"
            val url = StringBuilder("https://www.googleapis.com/drive/v3/files?q=")
                .append(URLEncoder.encode(query, "UTF-8"))
                .append("&fields=nextPageToken,files(id,name,size,modifiedTime,videoMediaMetadata(durationMillis))&pageSize=100&orderBy=name")
            if (pageToken != null) url.append("&pageToken=").append(URLEncoder.encode(pageToken, "UTF-8"))
            val conn = URL(url.toString()).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 20000
                conn.readTimeout = 30000
                conn.setRequestProperty("Authorization", "Bearer $token")
                val code = conn.responseCode
                val body = responseBody(conn)
                if (code !in 200..299) throw IOException("Drive list HTTP $code: $body")
                val json = JSONObject(body)
                val files = json.optJSONArray("files") ?: JSONArray()
                for (i in 0 until files.length()) {
                    val item = files.getJSONObject(i)
                    val name = item.optString("name")
                    if (name.isNotBlank()) result.add(
                        DriveVideoFile(item.optString("id"), name, item.optString("size").takeIf { it.isNotBlank() }, item.optString("modifiedTime").takeIf { it.isNotBlank() }, item.optJSONObject("videoMediaMetadata")?.optLong("durationMillis")?.takeIf { it > 0L })
                    )
                }
                pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
            } finally {
                conn.disconnect()
            }
        } while (pageToken != null)
        return result
    }

    private fun findOrCreateFolder(token: String): String {
        val query = "name='$FOLDER_NAME' and mimeType='$MIME_FOLDER' and trashed=false"
        val get = URL("https://www.googleapis.com/drive/v3/files?q=" + URLEncoder.encode(query, "UTF-8") + "&fields=files(id,name)&pageSize=100").openConnection() as HttpURLConnection
        val filesJson: JSONObject
        try {
            get.connectTimeout = 20000
            get.readTimeout = 30000
            get.setRequestProperty("Authorization", "Bearer $token")
            val code = get.responseCode
            val body = responseBody(get)
            if (code !in 200..299) throw IOException("Drive folder search HTTP $code: $body")
            filesJson = JSONObject(body)
        } finally {
            get.disconnect()
        }
        val files = filesJson.optJSONArray("files")
        if (files != null && files.length() > 0) return files.getJSONObject(0).getString("id")

        val post = URL("https://www.googleapis.com/drive/v3/files?fields=id,name").openConnection() as HttpURLConnection
        try {
            post.requestMethod = "POST"
            post.doOutput = true
            post.connectTimeout = 20000
            post.readTimeout = 30000
            post.setRequestProperty("Authorization", "Bearer $token")
            post.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            post.outputStream.use {
                it.write(JSONObject().put("name", FOLDER_NAME).put("mimeType", MIME_FOLDER).toString().toByteArray())
            }
            val code = post.responseCode
            val body = responseBody(post)
            if (code !in 200..299) throw IOException("Drive folder create HTTP $code: $body")
            return JSONObject(body).getString("id")
        } finally {
            post.disconnect()
        }
    }

    private fun responseBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
