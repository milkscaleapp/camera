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

        val token = GoogleAuthUtil.getToken(context, Account(accountName, "com.google"), DRIVE_SCOPE)
        val sessionPrefs = context.getSharedPreferences("drive_upload_sessions", Context.MODE_PRIVATE)
        val sessionKey = file.name
        val total = file.length()
        var sessionUrl = sessionPrefs.getString(sessionKey, null)
        var sent = 0L

        // Resume an earlier Drive session after pause, process death, or a retry.
        if (!sessionUrl.isNullOrBlank()) {
            try {
                val status = URL(sessionUrl).openConnection() as HttpURLConnection
                try {
                    status.requestMethod = "PUT"
                    status.doOutput = true
                    status.connectTimeout = 20000
                    status.readTimeout = 30000
                    status.setRequestProperty("Authorization", "Bearer $token")
                    status.setRequestProperty("Content-Length", "0")
                    status.setRequestProperty("Content-Range", "bytes */$total")
                    status.outputStream.use { }
                    val code = status.responseCode
                    val body = responseBody(status)
                    if (code == 308) {
                        sent = acknowledgedBytes(status.getHeaderField("Range"))
                    } else if (code in 200..299) {
                        sessionPrefs.edit().remove(sessionKey).apply()
                        onProgress(total, total)
                        return true
                    } else {
                        throw IOException("Drive resume check HTTP $code: $body")
                    }
                } finally {
                    status.disconnect()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Saved Drive session could not resume; starting a fresh session", e)
                sessionPrefs.edit().remove(sessionKey).apply()
                sessionUrl = null
                sent = 0L
            }
        }

        if (sessionUrl.isNullOrBlank()) {
            val folderId = findOrCreateFolder(token)
            val init = URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id,name,parents")
                .openConnection() as HttpURLConnection
            try {
                init.requestMethod = "POST"
                init.doOutput = true
                init.connectTimeout = 30000
                init.readTimeout = 30000
                init.setRequestProperty("Authorization", "Bearer $token")
                init.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                init.setRequestProperty("X-Upload-Content-Type", "video/mp4")
                init.setRequestProperty("X-Upload-Content-Length", total.toString())
                init.outputStream.use {
                    it.write(JSONObject().put("name", file.name).put("mimeType", "video/mp4")
                        .put("parents", JSONArray().put(folderId)).toString().toByteArray(Charsets.UTF_8))
                }
                val code = init.responseCode
                val body = responseBody(init)
                if (code !in 200..299) throw IOException("Drive upload session HTTP $code: $body")
                sessionUrl = init.getHeaderField("Location") ?: throw IOException("Drive did not return upload session")
                sessionPrefs.edit().putString(sessionKey, sessionUrl).apply()
            } finally {
                init.disconnect()
            }
        }

        // Google Drive requires resumable chunks to be multiples of 256 KiB.
        // 4 MiB chunks are more reliable on mobile data than large 8 MiB requests.
        val activeSessionUrl = sessionUrl ?: throw IOException("Drive upload session is unavailable")
        val chunkSize = 4 * 1024 * 1024
        java.io.RandomAccessFile(file, "r").use { input ->
            while (sent < total) {
                if (shouldCancel()) throw UploadCancelledException()
                if (shouldPause()) throw UploadPausedException()
                val wanted = minOf(chunkSize.toLong(), total - sent).toInt()
                val chunk = ByteArray(wanted)
                input.seek(sent)
                input.readFully(chunk)
                val endByte = sent + wanted - 1L
                val put = URL(activeSessionUrl).openConnection() as HttpURLConnection
                try {
                    put.requestMethod = "PUT"
                    put.doOutput = true
                    put.connectTimeout = 30000
                    put.readTimeout = 180000
                    put.useCaches = false
                    put.setFixedLengthStreamingMode(wanted)
                    put.setRequestProperty("Authorization", "Bearer $token")
                    put.setRequestProperty("Content-Type", "video/mp4")
                    put.setRequestProperty("Content-Range", "bytes $sent-$endByte/$total")
                    put.outputStream.use { output -> output.write(chunk); output.flush() }
                    val code = put.responseCode
                    val body = responseBody(put)
                    when {
                        code == 308 -> {
                            val acknowledged = acknowledgedBytes(put.getHeaderField("Range"))
                            if (acknowledged <= sent) {
                                throw IOException("Drive did not acknowledge upload chunk at byte $sent")
                            }
                            sent = acknowledged.coerceAtMost(total)
                        }
                        code in 200..299 && endByte + 1L == total -> {
                            sent = total
                            Log.i(TAG, "Drive upload completed for ${file.name}: $body")
                        }
                        else -> throw IOException("Drive upload HTTP $code at byte $sent: $body")
                    }
                } finally {
                    put.disconnect()
                }
                onProgress(sent, total)
            }
        }
        sessionPrefs.edit().remove(sessionKey).apply()
        Log.i(TAG, "Uploaded ${file.name} ($sent/$total bytes)")
        return true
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
