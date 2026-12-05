package com.milkscaleapp.camera

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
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
import kotlin.math.abs

class MainActivity : AppCompatActivity() {
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var toggle: Button
    private lateinit var driveButton: Button
    private lateinit var torchButton: Button
    private lateinit var zoomSlider: SeekBar
    private lateinit var exposureSlider: SeekBar
    private lateinit var zoomLabel: TextView
    private lateinit var gestureLabel: TextView
    private var videoQuality: Quality = Quality.FHD
    private var capture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var camera: Camera? = null
    private var cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    private var completedParts = 0
    private var rotateAfterFinalize = false
    private var torchOn = false
    private var recordingStartedAt = 0L
    private var brightnessBeforeGesture = 0.5f
    private var touchStartY = 0f
    private var brightnessGesture = false
    private val gestureHide = Runnable { gestureLabel.visibility = android.view.View.GONE }
    private val handler = Handler(Looper.getMainLooper())
    private val segmentTimer = Runnable { if (recording != null) { rotateAfterFinalize = true; recording?.stop() } }
    private val uiTicker = object : Runnable {
        override fun run() {
            if (recording != null) {
                val elapsed = ((System.currentTimeMillis() - recordingStartedAt) / 1000).coerceAtLeast(0)
                status.text = "● REC  ${formatTime(elapsed)}   •   Parts saved: $completedParts"
            } else {
                status.text = "Ready • Parts saved: $completedParts"
            }
            handler.postDelayed(this, 1000)
        }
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
            text = "Ready • Parts saved: 0"; textSize = 14f
            setTextColor(android.graphics.Color.rgb(45,55,72)); setPadding(dp(12),dp(8),dp(12),dp(8)); maxLines = 2
        }
        toggle = Button(this).apply {
            text = "Start recording"; minHeight = dp(48); isAllCaps = false
            setOnClickListener { if (recording == null) startSegment() else stopRecording() }
        }
        driveButton = Button(this).apply {
            text = "☁"; textSize = 20f; minWidth = dp(40); minHeight = dp(40); isAllCaps = false
            contentDescription = "Connect Google Drive"
            visibility = if (savedAccount() == null) android.view.View.VISIBLE else android.view.View.GONE
            setTextColor(android.graphics.Color.WHITE); backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setOnClickListener { connectDrive() }
        }
        torchButton = Button(this).apply { visibility = android.view.View.GONE }
        zoomSlider = SeekBar(this).apply {
            max = 100; progress = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val c = camera ?: return
                    val z = c.cameraInfo.zoomState.value ?: return
                    val ratio = z.minZoomRatio + (z.maxZoomRatio-z.minZoomRatio) * progress / 100f
                    c.cameraControl.setZoomRatio(ratio)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        exposureSlider = SeekBar(this).apply {
            max = 100; progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val c = camera ?: return
                    val range = c.cameraInfo.exposureState.exposureCompensationRange
                    val value = range.lower + (range.upper - range.lower) * progress / 100
                    c.cameraControl.setExposureCompensationIndex(value)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        val black = android.graphics.Color.BLACK
        val white = android.graphics.Color.WHITE
        val muted = android.graphics.Color.rgb(190,190,190)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(18),dp(12),dp(18),dp(12)); setBackgroundColor(black)
        }
        val flash = TextView(this).apply {
            text = "⚡"; textSize=22f; setTextColor(white); gravity=android.view.Gravity.CENTER
            setPadding(dp(8),dp(4),dp(8),dp(4)); contentDescription = "Torch off"
            setOnClickListener {
                val c = camera ?: return@setOnClickListener
                if (!c.cameraInfo.hasFlashUnit()) { status.text = "This camera has no flash"; return@setOnClickListener }
                torchOn = !torchOn; c.cameraControl.enableTorch(torchOn)
                contentDescription = if (torchOn) "Torch on" else "Torch off"
                background = if (torchOn) android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setStroke(dp(1),white) } else null
            }
        }
        val statusTop = TextView(this).apply { text=""; setTextColor(white); textSize=12f; gravity=android.view.Gravity.CENTER; layoutParams=LinearLayout.LayoutParams(0,dp(38),1f) }
        top.addView(flash); top.addView(statusTop); top.addView(driveButton, LinearLayout.LayoutParams(dp(40),dp(40)))
        gestureLabel = TextView(this).apply { text=""; textSize=18f; setTextColor(white); gravity=android.view.Gravity.CENTER; visibility=android.view.View.GONE }
        val status = this.status
        status.setTextColor(white); status.setBackgroundColor(black); status.gravity=android.view.Gravity.CENTER
        zoomLabel = TextView(this).apply { text="1x"; textSize=14f; setTextColor(white); gravity=android.view.Gravity.CENTER; setPadding(dp(12),dp(6),dp(12),dp(6)) }
        val zoomRow = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER_VERTICAL; setPadding(dp(12),0,dp(12),0); setBackgroundColor(black) }
        zoomRow.addView(zoomLabel,LinearLayout.LayoutParams(dp(52),dp(38)))
        zoomRow.addView(zoomSlider,LinearLayout.LayoutParams(0,dp(38),1f))
        val exposureRow = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER_VERTICAL; setPadding(dp(12),0,dp(12),0); setBackgroundColor(black) }
        val exposureLabel = TextView(this).apply { text="EV"; textSize=14f; setTextColor(white); gravity=android.view.Gravity.CENTER; setPadding(dp(12),dp(6),dp(12),dp(6)) }
        exposureRow.addView(exposureLabel,LinearLayout.LayoutParams(dp(52),dp(38)))
        exposureRow.addView(exposureSlider,LinearLayout.LayoutParams(0,dp(38),1f))
        val modeRow = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER; setBackgroundColor(black) }
        val bottom = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(black); setPadding(dp(14),dp(4),dp(14),dp(12)) }
        val actionRow = LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=android.view.Gravity.CENTER; setPadding(0,dp(8),0,dp(8)) }
        val gallery = TextView(this).apply { text="🏞️"; textSize=38f; setTextColor(white); gravity=android.view.Gravity.CENTER; contentDescription="Gallery"; setOnClickListener { val i=Intent(Intent.ACTION_VIEW,MediaStore.Video.Media.EXTERNAL_CONTENT_URI); startActivity(i) } }
        toggle.text=""; toggle.textSize=22f; toggle.setTextColor(android.graphics.Color.RED); toggle.backgroundTintList=android.content.res.ColorStateList.valueOf(android.graphics.Color.RED); toggle.minWidth=dp(78); toggle.minHeight=dp(78); toggle.background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(android.graphics.Color.RED); setStroke(dp(5),android.graphics.Color.WHITE) }
        val flip = TextView(this).apply { text="⟳"; textSize=30f; setTextColor(white); gravity=android.view.Gravity.CENTER; setOnClickListener {
            if (recording != null) { status.text="Stop recording before switching cameras."; return@setOnClickListener }
            cameraSelector = if (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            torchOn = false
            bindCamera()
        } }
        actionRow.addView(gallery,LinearLayout.LayoutParams(0,dp(78),1f)); actionRow.addView(toggle,LinearLayout.LayoutParams(dp(88),dp(78))); actionRow.addView(flip,LinearLayout.LayoutParams(0,dp(78),1f))
        bottom.addView(actionRow); bottom.addView(status)
        val layout = LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL; setBackgroundColor(black)
            addView(top,LinearLayout.LayoutParams(-1,dp(64)))
            addView(preview,LinearLayout.LayoutParams(-1,0,1f))
            addView(gestureLabel,LinearLayout.LayoutParams(-1,dp(32)))
            addView(zoomRow,LinearLayout.LayoutParams(-1,dp(42)))
            
            addView(bottom,LinearLayout.LayoutParams(-1,-2))
        }
        ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left,bars.top,bars.right,bars.bottom); insets
        }
        preview.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> { touchStartY = event.y; brightnessBeforeGesture = window.attributes.screenBrightness.let { if (it < 0) 0.5f else it }; brightnessGesture = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val delta = touchStartY-event.y
                    if (abs(delta) > dp(12)) brightnessGesture = true
                    if (brightnessGesture) {
                        val attrs = window.attributes
                        attrs.screenBrightness = (brightnessBeforeGesture + delta / preview.height.toFloat()).coerceIn(0.05f,1f)
                        window.attributes = attrs
                        gestureLabel.text = "${(attrs.screenBrightness * 100).toInt()}%"; gestureLabel.visibility = android.view.View.VISIBLE
                        handler.removeCallbacks(gestureHide); handler.postDelayed(gestureHide,700)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!brightnessGesture) {
                        val point = preview.meteringPointFactory.createPoint(event.x, event.y)
                        val action = FocusMeteringAction.Builder(point).setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS).build()
                        camera?.cameraControl?.startFocusAndMetering(action)
                    }
                    true
                }
                else -> true
            }
        }
        setContentView(layout); ViewCompat.requestApplyInsets(layout)
        handler.post(uiTicker)
        val needed = arrayOf(Manifest.permission.CAMERA,Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this,it)==PackageManager.PERMISSION_GRANTED }) bindCamera()
        else permissionRequest.launch(needed)
    }

    private fun dp(v:Int)=(v*resources.displayMetrics.density).toInt()
    private fun formatTime(seconds:Long):String = "%02d:%02d:%02d".format(seconds/3600,(seconds%3600)/60,seconds%60)
    private fun savedAccount():String?=getSharedPreferences("drive",MODE_PRIVATE).getString("account",null)

    private fun connectDrive() {
        driveButton.isEnabled=false; driveButton.text="Opening sign-in…"
        val options=GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestEmail().requestScopes(driveScope).build()
        try { startActivityForResult(GoogleSignIn.getClient(this,options).signInIntent,701) }
        catch(e:Exception){ driveButton.isEnabled=true; driveButton.text="Connect Google Drive"; status.text="Could not open Google sign-in." }
    }

    @Deprecated("Legacy callback used for Google Sign-In")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data); if(requestCode!=701)return
        driveButton.isEnabled=true
        try {
            val account=GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException::class.java)
            val email=account.email ?: throw IllegalStateException("Google account email unavailable")
            if(!GoogleSignIn.hasPermissions(account,driveScope)){ driveButton.text="Connect Google Drive"; status.text="Drive permission not granted."; return }
            getSharedPreferences("drive",MODE_PRIVATE).edit().putString("account",email).apply()
            driveButton.visibility=android.view.View.GONE
        } catch(e:ApiException){ driveButton.text="Connect Google Drive"; status.text="Google sign-in failed (code ${e.statusCode})." }
        catch(e:Exception){ driveButton.text="Connect Google Drive"; status.text="Google Drive connection failed." }
    }

    private fun queueDriveUpload(uri:android.net.Uri) {
        val account=savedAccount() ?: return
        val request=OneTimeWorkRequestBuilder<DriveUploadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(Data.Builder().putString("uri",uri.toString()).putString("account",account).build()).build()
        WorkManager.getInstance(this).enqueue(request)
    }

    private fun bindCamera() {
        val future=ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider=future.get()
            val previewUseCase=androidx.camera.core.Preview.Builder().build().also{it.setSurfaceProvider(preview.surfaceProvider)}
            val recorder=Recorder.Builder().setQualitySelector(QualitySelector.from(videoQuality, FallbackStrategy.lowerQualityOrHigherThan(videoQuality))).build()
            capture=VideoCapture.withOutput(recorder)
            try {
                provider.unbindAll()
                camera=provider.bindToLifecycle(this,cameraSelector,previewUseCase,capture)
                zoomSlider.progress=0
            } catch(e:Exception){ status.text="Camera unavailable: ${e.localizedMessage}" }
        },uiExecutor)
    }

    private fun startSegment() {
        val video=capture ?: run { Toast.makeText(this,"Camera is starting",Toast.LENGTH_SHORT).show(); return }
        val name="Camera_${System.currentTimeMillis()}_${completedParts+1}.mp4"
        val values=ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME,name); put(MediaStore.Video.Media.MIME_TYPE,"video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH,"Movies/Camera app videos"); put(MediaStore.Video.Media.IS_PENDING,1)
        }
        val options=MediaStoreOutputOptions.Builder(contentResolver,MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(values).build()
        rotateAfterFinalize=false
        recording=video.output.prepareRecording(this,options).withAudioEnabled().start(uiExecutor){event->
            when(event){
                is VideoRecordEvent.Start->{ recordingStartedAt=System.currentTimeMillis(); toggle.text="•"; toggle.textSize=24f; toggle.setTextColor(android.graphics.Color.RED); toggle.background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(android.graphics.Color.WHITE); setStroke(dp(5),android.graphics.Color.WHITE) }; handler.removeCallbacks(segmentTimer); handler.postDelayed(segmentTimer,180000L) }
                is VideoRecordEvent.Finalize->{
                    handler.removeCallbacks(segmentTimer); recording=null
                    val uri=event.outputResults.outputUri
                    if(event.hasError()) status.text="Recording error: ${event.error}"
                    else {
                        contentResolver.update(uri,ContentValues().apply{put(MediaStore.Video.Media.IS_PENDING,0)},null,null)
                        copyToAppStorage(uri,name); completedParts++; queueDriveUpload(uri)
                    }
                    toggle.text=""; toggle.background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(android.graphics.Color.RED); setStroke(dp(5),android.graphics.Color.WHITE) }
                    if(rotateAfterFinalize && !isFinishing && !isDestroyed){ rotateAfterFinalize=false; startSegment() }
                }
            }
        }
    }

    private fun copyToAppStorage(uri:android.net.Uri,name:String) {
        try { val dir=File(getExternalFilesDir(null),"recordings").apply{mkdirs()}; contentResolver.openInputStream(uri)?.use{input->File(dir,name).outputStream().use{input.copyTo(it)}} }
        catch(e:Exception){ status.text="Phone copy failed: ${e.localizedMessage}" }
    }

    private fun stopRecording(){ handler.removeCallbacks(segmentTimer); rotateAfterFinalize=false; recording?.stop(); toggle.text=""; toggle.background=android.graphics.drawable.GradientDrawable().apply { shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(android.graphics.Color.RED); setStroke(dp(5),android.graphics.Color.WHITE) } }
    override fun onDestroy(){ handler.removeCallbacksAndMessages(null); recording?.stop(); super.onDestroy() }
}
