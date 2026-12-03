package com.milkscaleapp.camera

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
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
    private val driveScope = Scope("https://www.googleapis.com/auth/drive.file")
    private val uiExecutor: Executor by lazy { ContextCompat.getMainExecutor(this) }

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.CAMERA] == true && it[Manifest.permission.RECORD_AUDIO] == true) bindCamera()
        else status.text = "Camera and microphone permissions are required to record."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        preview = PreviewView(this).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
        status = TextView(this).apply {
            text = "Ready • Recording is off"
            textSize = 14f
            setTextColor(android.graphics.Color.rgb(45, 55, 72))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            maxLines = 2
        }
        toggle = Button(this).apply {
            text = "Start recording"
            minHeight = dp(50)
            isAllCaps = false
            setOnClickListener { if (recording == null) startSegment() else stopRecording() }
        }
        driveButton = Button(this).apply {
            text = driveButtonText()
            minHeight = dp(48)
            isAllCaps = false
            setOnClickListener { connectDrive() }
        }
        val title = TextView(this).apply {
            text = "CAMERA"
            textSize = 20f
            setTextColor(android.graphics.Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setBackgroundColor(android.graphics.Color.rgb(20, 42, 74))
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(10))
            setBackgroundColor(android.graphics.Color.rgb(245, 247, 251))
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(toggle, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(4)
            })
            addView(driveButton, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(6)
            })
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(title, LinearLayout.LayoutParams(-1, -2))
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(controls, LinearLayout.LayoutParams(-1, -2))
        }
        ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(layout)
        ViewCompat.requestApplyInsets(layout)
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this,it) == PackageManager.PERMISSION_GRANTED }) bindCamera()
        else permissionRequest.launch(needed)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun driveButtonText(): String =
        if (savedAccount() == null) "Connect Google Drive" else "Google Drive connected"

    private fun savedAccount(): String? = getSharedPreferences("drive", MODE_PRIVATE).getString("account", null)

    private fun connectDrive() {
        driveButton.isEnabled = false
        driveButton.text = "Opening Google sign-in…"
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail().requestScopes(driveScope).build()
        try {
            startActivityForResult(GoogleSignIn.getClient(this, options).signInIntent, 701)
        } catch (e: Exception) {
            driveButton.isEnabled = true
            driveButton.text = driveButtonText()
            status.text = "Could not open Google sign-in. Check Google Play services."
        }
    }

    @Deprecated("Legacy callback used for Google Sign-In")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 701) return
        driveButton.isEnabled = true
        try {
            val account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException::class.java)
            val email = account.email ?: throw IllegalStateException("Google account email unavailable")
            if (!GoogleSignIn.hasPermissions(account, driveScope)) {
                status.text = "Google Drive permission was not granted. Tap Connect Google Drive and allow access."
                driveButton.text = "Connect Google Drive"
                return
            }
            getSharedPreferences("drive", MODE_PRIVATE).edit().putString("account", email).apply()
            driveButton.text = "Google Drive connected"
            status.text = "Drive connected. New clips will upload when internet is available."
        } catch (e: ApiException) {
            driveButton.text = "Connect Google Drive"
            status.text = "Google sign-in cancelled or failed (code ${e.statusCode}). Tap to try again."
        } catch (e: Exception) {
            driveButton.text = "Connect Google Drive"
            status.text = "Google Drive connection failed: " + (e.localizedMessage ?: "Please try again")
        }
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
                    status.text = "● Recording in progress • automatic 3-minute clips"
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
                        status.text = if (savedAccount() == null) "Saved on phone. Connect Google Drive to upload clips."
                            else "Saved on phone; Drive upload queued."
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