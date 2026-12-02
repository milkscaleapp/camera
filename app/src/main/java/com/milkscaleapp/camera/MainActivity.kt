package com.milkscaleapp.camera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    private val handler = Handler(Looper.getMainLooper())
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
            addView(preview, LinearLayout.LayoutParams(-1,0,1f))
            addView(status); addView(toggle); addView(driveButton)
        }
        setContentView(layout)
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this,it) == PackageManager.PERMISSION_GRANTED }) bindCamera()
        else permissionRequest.launch(needed)
    }

    private fun savedAccount(): String? = getSharedPreferences("drive", MODE_PRIVATE).getString("account", null)

    private fun connectDrive() {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope("https://www.googleapis.com/auth/drive.file"))
            .build()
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
            status.text = "Drive connected. Uploads will resume when internet is available."
            File(getExternalFilesDir(null), "recordings").listFiles()?.filter { it.isFile && it.extension == "mp4" }?.forEach { queueDriveUpload(it) }
        } catch (e: Exception) {
            status.text = "Google Drive sign-in failed: " + (e.localizedMessage ?: "Please try again")
        }
    }

    private fun queueDriveUpload(file: File) {
        val account = savedAccount() ?: return
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
            .setConstraints(constraints)
            .setInputData(Data.Builder().putString("path", file.absolutePath).putString("account", account).build())
            .build()
        WorkManager.getInstance(this).enqueue(request)
    }

    private fun bindCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val previewUseCase = androidx.camera.core.Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build()
            capture = VideoCapture.withOutput(recorder)
            try { provider.unbindAll(); provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, capture) }
            catch (e: Exception) { status.text = "Camera unavailable: ${e.localizedMessage}" }
        }, uiExecutor)
    }

    private fun startSegment() {
        val video = capture ?: run { Toast.makeText(this,"Camera is starting",Toast.LENGTH_SHORT).show(); return }
        val dir = File(getExternalFilesDir(null), "recordings").apply { mkdirs() }
        val file = File(dir, "Camera_${System.currentTimeMillis()}_${segment++}.mp4")
        val options = FileOutputOptions.Builder(file).build()
        recording = video.output.prepareRecording(this, options).withAudioEnabled().start(uiExecutor) { event ->
            when (event) {
                is VideoRecordEvent.Start -> { status.text = "● Recording — clips split every 5 minutes"; toggle.text = "Stop recording" }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    if (event.hasError()) status.text = "Recording error: ${event.error}"
                    else { status.text = "Saved locally: ${file.name}"; queueDriveUpload(file) }
                    toggle.text = "Start recording"
                }
            }
        }
        handler.postDelayed({ if (recording != null) { recording?.stop(); recording = null; handler.postDelayed({ if (!isFinishing) startSegment() }, 500) } }, 5 * 60 * 1000L)
    }

    private fun stopRecording() {
        handler.removeCallbacksAndMessages(null)
        recording?.stop()
        recording = null
        toggle.text = "Start recording"
        status.text = "Recording stopped"
    }

    override fun onDestroy() { stopRecording(); super.onDestroy() }
}