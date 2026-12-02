package com.milkscaleapp.camera

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executor

class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var toggle: Button
    private var capture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var segment = 0
    private val handler = Handler(Looper.getMainLooper())
    private val uiExecutor: Executor by lazy { ContextCompat.getMainExecutor(this) }
    private val rotateSegment = Runnable {
        if (recording != null) {
            recording?.stop()
            recording = null
            handler.postDelayed({ if (!isFinishing) startSegment() }, 700)
        }
    }

    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants[Manifest.permission.CAMERA] == true && grants[Manifest.permission.RECORD_AUDIO] == true) bindCamera()
        else status.text = "Camera and microphone permissions are required to record."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preview = PreviewView(this)
        status = TextView(this).apply { text = "Recording is off"; textSize = 16f; setPadding(16,12,16,12) }
        toggle = Button(this).apply { text = "Start recording"; setOnClickListener { if (recording == null) startSegment() else stopRecording() } }
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(preview, LinearLayout.LayoutParams(-1,0,1f)); addView(status); addView(toggle) }
        setContentView(layout)
        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this,it) == PackageManager.PERMISSION_GRANTED }) bindCamera()
        else permissionRequest.launch(needed)
    }

    private fun bindCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val previewUseCase = androidx.camera.core.Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.HD)).build()
            val videoCapture = VideoCapture.withOutput(recorder)
            capture = videoCapture
            try { provider.unbindAll(); provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, videoCapture) }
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
                    if (event.hasError()) status.text = "Recording error: ${event.error}" else status.text = "Saved: ${file.name}"
                    toggle.text = "Start recording"
                }
            }
        }
        handler.removeCallbacks(rotateSegment)
        handler.postDelayed(rotateSegment, 5 * 60 * 1000L)
    }

    private fun stopRecording() {
        handler.removeCallbacks(rotateSegment)
        recording?.stop()
        recording = null
        toggle.text = "Start recording"
        status.text = "Recording stopped"
    }

    override fun onDestroy() { stopRecording(); super.onDestroy() }
}
