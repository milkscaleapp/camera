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
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object DriveUploader {
    private const val TAG = "DriveUploader"
    private const val FOLDER_NAME = "Camera app videos"
    private const val MIME_FOLDER = "application/vnd.google-apps.folder"
    private const val DRIVE_SCOPE = "oauth2:https://www.googleapis.com/auth/drive.file"

    fun upload(context: Context, file: File, accountName: String): Boolean {
        if (!file.exists() || file.length() == 0L) throw IOException("Video file missing or empty")
        if (!isOnline(context)) throw IOException("No internet connection")
        val token = GoogleAuthUtil.getToken(context, Account(accountName, "com.google"), DRIVE_SCOPE)
        val folderId = findOrCreateFolder(token)
        val boundary = "----CameraApp" + System.currentTimeMillis()
        val conn = URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,parents").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 30000
            conn.readTimeout = 120000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
            conn.setRequestProperty("Connection", "close")
            conn.outputStream.use { out ->
                out.write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray())
                out.write(JSONObject().put("name", file.name).put("mimeType", "video/mp4").put("parents", JSONArray().put(folderId)).toString().toByteArray())
                out.write("\r\n--$boundary\r\nContent-Type: video/mp4\r\n\r\n".toByteArray())
                file.inputStream().use { input -> input.copyTo(out, 256 * 1024) }
                out.write("\r\n--$boundary--\r\n".toByteArray())
                out.flush()
            }
            val code = conn.responseCode
            val body = responseBody(conn)
            if (code !in 200..299) {
                Log.e(TAG, "Drive upload HTTP $code: $body")
                throw IOException("Drive upload HTTP $code: $body")
            }
            Log.i(TAG, "Uploaded ${file.name}: $body")
            return true
        } finally {
            conn.disconnect()
        }
    }

    fun listUploadedFiles(context: Context, accountName: String): List<String> {
        val token = GoogleAuthUtil.getToken(context, Account(accountName, "com.google"), DRIVE_SCOPE)
        val folderId = findOrCreateFolder(token)
        val result = mutableListOf<String>()
        var pageToken: String? = null
        do {
            val query = "'$folderId' in parents and trashed=false and mimeType='video/mp4'"
            val url = StringBuilder("https://www.googleapis.com/drive/v3/files?q=")
                .append(URLEncoder.encode(query, "UTF-8"))
                .append("&fields=nextPageToken,files(id,name)&pageSize=100&orderBy=name")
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
                    val name = files.getJSONObject(i).optString("name")
                    if (name.isNotBlank()) result.add(name)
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
