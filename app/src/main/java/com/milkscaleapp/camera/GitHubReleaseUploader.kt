package com.milkscaleapp.camera

import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object GitHubReleaseUploader {
    private const val API = "https://api.github.com"
    private const val REPO = "milkscaleapp/camera"
    private const val RELEASE_TAG = "camera-videos"

    fun validateToken(token: String): Boolean {
        val conn = (URL("$API/repos/$REPO").openConnection() as HttpURLConnection)
        return try {
            conn.connectTimeout = 20000
            conn.readTimeout = 20000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (conn.responseCode !in 200..299) return false
            val json = JSONObject(readBody(conn))
            json.optJSONObject("permissions")?.optBoolean("push", false) == true
        } finally {
            conn.disconnect()
        }
    }

    fun listExistingVideoNames(token: String): List<String> {
        val conn = request("GET", "$API/repos/$REPO/releases/tags/$RELEASE_TAG", token)
        try {
            val code = conn.responseCode
            val body = readBody(conn)
            if (code == 404) return emptyList()
            if (code !in 200..299) throw IOException("GitHub video list HTTP $code: $body")
            val assets = JSONObject(body).optJSONArray("assets") ?: return emptyList()
            return (0 until assets.length()).mapNotNull { index ->
                assets.optJSONObject(index)?.optString("name")?.takeIf { !it.isNullOrBlank() }
            }
        } finally {
            conn.disconnect()
        }
    }

    fun upload(
        file: File,
        token: String,
        onProgress: (Int) -> Unit = {},
        shouldCancel: () -> Boolean = { false }
    ): String {
        if (!file.exists() || file.length() <= 0L) throw IOException("Video file missing or empty")
        if (file.length() >= 2L * 1024L * 1024L * 1024L) throw IOException("GitHub release assets must be smaller than 2 GB")
        if (shouldCancel()) throw UploadCancelledException()
        val release = getOrCreateRelease(token)
        val assets = release.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name") == file.name) {
                    val delete = request("DELETE", "$API/repos/$REPO/releases/assets/${asset.getLong("id")}", token)
                    try {
                        if (delete.responseCode !in 200..299 && delete.responseCode != 404) {
                            throw IOException("Could not replace existing GitHub video (HTTP ${delete.responseCode})")
                        }
                    } finally { delete.disconnect() }
                }
            }
        }
        if (shouldCancel()) throw UploadCancelledException()
        val uploadBase = release.optString("upload_url").substringBefore("{")
        if (uploadBase.isBlank()) throw IOException("GitHub did not return a release upload URL")
        val uploadUrl = "$uploadBase?name=" + URLEncoder.encode(file.name, "UTF-8")
        val conn = URL(uploadUrl).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 30000
            conn.readTimeout = 240000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            conn.setRequestProperty("Content-Type", "video/mp4")
            conn.setFixedLengthStreamingMode(file.length())
            var sent = 0L
            var last = -1
            BufferedOutputStream(conn.outputStream, 1024 * 1024).use { out ->
                BufferedInputStream(file.inputStream(), 1024 * 1024).use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        if (shouldCancel()) throw UploadCancelledException()
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        sent += count
                        val percent = ((sent * 100L) / file.length()).toInt().coerceIn(0, 99)
                        if (percent != last) { last = percent; onProgress(percent) }
                    }
                    out.flush()
                }
            }
            val code = conn.responseCode
            val body = readBody(conn)
            if (code !in 200..299) throw IOException("GitHub video upload HTTP $code: $body")
            onProgress(100)
            val asset = JSONObject(body)
            val url = asset.optString("browser_download_url")
            if (url.isBlank()) throw IOException("GitHub uploaded the video but returned no download URL")
            Log.i("GitHubReleaseUploader", "Published ${file.name}: $url")
            return url
        } finally {
            conn.disconnect()
        }
    }

    private fun getOrCreateRelease(token: String): JSONObject {
        val get = request("GET", "$API/repos/$REPO/releases/tags/$RELEASE_TAG", token)
        try {
            val code = get.responseCode
            val body = readBody(get)
            if (code in 200..299) return JSONObject(body)
            if (code != 404) throw IOException("GitHub release lookup HTTP $code: $body")
        } finally { get.disconnect() }

        val post = request("POST", "$API/repos/$REPO/releases", token)
        try {
            post.doOutput = true
            post.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            post.outputStream.use {
                it.write(JSONObject()
                    .put("tag_name", RELEASE_TAG)
                    .put("name", "Camera Videos")
                    .put("body", "Videos uploaded automatically by the Camera app.")
                    .put("draft", false)
                    .put("prerelease", false)
                    .toString().toByteArray(Charsets.UTF_8))
            }
            val code = post.responseCode
            val body = readBody(post)
            if (code !in 200..299) throw IOException("GitHub release create HTTP $code: $body")
            return JSONObject(body)
        } finally { post.disconnect() }
    }

    private fun request(method: String, url: String, token: String): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 30000
            readTimeout = 30000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }
}
