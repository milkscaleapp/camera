package com.milkscaleapp.camera

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import java.io.File
import java.util.concurrent.Executor

class MainActivity : AppCompatActivity() {
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var driveButton: Button
    private var capture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var segment = 0
    private var rotateAfterFinalize = false
    private val handler = Handler(Looper.getMainLooper())
    private val segmentTimer = Runnable {
        if (recording != null) { rotateAfterFinalize = true; recording?.stop() }
    }
    private val uiExecutor: Executor by lazy { ContextCompat.getMainExecutor(this) }

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.CAMERA] == true && it[Manifest.permission.RECORD_AUDIO] == true) bindCamera()
        else status.text = "Camera and microphone permissions are required to record."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = PreviewView(this)
        status = TextView(this).apply { text = "Recording is off"; textSize = 16f; setPadding(16,12,16,12) }
        toggle = Button(this).apply { text = "Start recording"; setOnClickListener { if (recording == null) startSegment() else stopRecording() } }
        driveButton = Button(this).apply {
            text = if (savedAccount() == null) "Connect Google Drive" else "Google Drive connected"
            setOnClickListener { connectDrive() }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(preview, LinearLayout.LayoutParams(-1,0,1f))
            addView(status); addView(toggle); addView(driveButton)
        }
        setContentView(layout)
        layout.requestApplyInsets()
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this,it) == PackageManager.PERMISSION_GRANTED }) bindCamera()
        else permissionRequest.launch(needed)
    }

    private fun savedAccount(): String? = getSharedPreferences("drive", MODE_PRIVATE).getString("account", null)

    private fun connectDrive() {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail().requestScopes(Scope("https://www.googleapis.com/auth/drive.file")).build()
        startActivityForResult(GoogleSignIn.getClient(this, options).signInIntent, 701)
    }

    @Deprecated("Legacy callback used by Google Sign-In")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 701) return
        try {
            val account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException::class.java)
            val email = account.email ?: throw IllegalStateException("Google account email unavailable")
            getSharedPreferences("drive", MODE_PRIVATE).edit().putString("account", email).apply()
            driveButton.text = "Google Drive connected"
            status.text = "Drive connected. New clips will upload when internet is available."
        } catch (e: Exception) { status.text = "Google Drive sign-in failed: " + (e.localizedMessage ?: "Please try again") }
    }

    private fun queueDriveUpload(uri: android.net.Uri) {
        val account = savedAccount() ?: return
        val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString("uri", uri.toString()).putString("account", account).build()).build()
        WorkManager.getInstance(this).enqueue(request)
    }

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val previewUseCase = androidx.camera.core.Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build()
            capture = VideoCapture.withOutput(recorder)
            try { provider.unbindAll(); provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, capture) }
            catch (e: Exception) { status.text = "Camera unavailable: ${e.localizedMessage}" }
        }, uiExecutor)
    }

    private fun startSegment() {
        val video = capture ?: run { Toast.makeText(this,"Camera is starting",Toast.LENGTH_SHORT).show(); return }
        val name = "Camera_${System.currentTimeMillis()}_${segment++}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera app videos")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val options = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        rotateAfterFinalize = false
        recording = video.output.prepareRecording(this, options).withAudioEnabled().start(uiExecutor) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    status.text = "● Recording — clips split every 3 minutes"
                    toggle.text = "Stop recording"
                    handler.removeCallbacks(segmentTimer)
                    handler.postDelayed(segmentTimer, 180000L)
                }
                is VideoRecordEvent.Finalize -> {
                    handler.removeCallbacks(segmentTimer)
                    recording = null
                    val uri = event.outputResults.outputUri
                    if (event.hasError()) status.text = "Recording error: ${event.error}"
                    else {
                        val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        contentResolver.update(uri, done, null, null)
                        copyToAppStorage(uri, name)
                        status.text = "Saved to Movies/Camera app videos"
                        queueDriveUpload(uri)
                    }
                    toggle.text = "Start recording"
                    if (rotateAfterFinalize && !isFinishing && !isDestroyed) { rotateAfterFinalize = false; startSegment() }
                }
            }
        }
    }

    private fun copyToAppStorage(uri: android.net.Uri, name: String) {
        try {
            val dir = File(getExternalFilesDir(null), "recordings").apply { mkdirs() }
            contentResolver.openInputStream(uri)?.use { input -> File(dir, name).outputStream().use { input.copyTo(it) } }
        } catch (e: Exception) { status.text = "Saved to phone; app copy failed: ${e.localizedMessage}" }
    }

    private fun stopRecording() {
        handler.removeCallbacks(segmentTimer); rotateAfterFinalize = false
        recording?.stop(); toggle.text = "Start recording"; status.text = "Stopping — saving current clip…"
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null); recording?.stop(); super.onDestroy()
    }
}