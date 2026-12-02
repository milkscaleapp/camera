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
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object DriveUploader {
    private const val FOLDER_NAME = "Camera app vedios"
    private const val MIME_FOLDER = "application/vnd.google-apps.folder"

    fun upload(context: Context, file: File, accountName: String): Boolean {
        if (!file.exists() || !isOnline(context)) return false
        val token = GoogleAuthUtil.getToken(context, Account(accountName, "com.google"), "oauth2:https://www.googleapis.com/auth/drive.file")
        val folderId = findOrCreateFolder(token)
        val boundary = "----CameraApp" + System.currentTimeMillis()
        val conn = URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Authorization", "Bearer " + token)
        conn.setRequestProperty("Content-Type", "multipart/related; boundary=" + boundary)
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.outputStream.use { out ->
            out.write(("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n").toByteArray())
            out.write(JSONObject().put("name", file.name).put("mimeType", "video/mp4").put("parents", JSONArray().put(folderId)).toString().toByteArray())
            out.write(("\r\n--" + boundary + "\r\nContent-Type: video/mp4\r\n\r\n").toByteArray())
            file.inputStream().use { input -> input.copyTo(out) }
            out.write(("\r\n--" + boundary + "--\r\n").toByteArray())
        }
        val success = conn.responseCode in 200..299
        if (!success) Log.e("DriveUploader", "Drive upload failed: " + conn.responseCode)
        conn.disconnect()
        return success
    }

    private fun findOrCreateFolder(token: String): String {
        val query = "name='" + FOLDER_NAME + "' and mimeType='" + MIME_FOLDER + "' and trashed=false"
        val get = URL("https://www.googleapis.com/drive/v3/files?q=" + URLEncoder.encode(query, "UTF-8") + "&fields=files(id,name)&pageSize=10").openConnection() as HttpURLConnection
        get.setRequestProperty("Authorization", "Bearer " + token)
        val response = get.inputStream.bufferedReader().readText()
        get.disconnect()
        val files = JSONObject(response).optJSONArray("files")
        if (files != null && files.length() > 0) return files.getJSONObject(0).getString("id")
        val post = URL("https://www.googleapis.com/drive/v3/files?fields=id").openConnection() as HttpURLConnection
        post.requestMethod = "POST"
        post.doOutput = true
        post.setRequestProperty("Authorization", "Bearer " + token)
        post.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        post.outputStream.use { it.write(JSONObject().put("name", FOLDER_NAME).put("mimeType", MIME_FOLDER).toString().toByteArray()) }
        val result = JSONObject(post.inputStream.bufferedReader().readText()).getString("id")
        post.disconnect()
        return result
    }

    private fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}