package com.milkscaleapp.camera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.MediaStore
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.hardware.camera2.CaptureRequest
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.FocusMeteringAction
import android.widget.LinearLayout
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import android.accounts.Account
import com.google.android.gms.auth.GoogleAuthUtil
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.CameraEffect
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import android.util.Rational
import android.content.res.Configuration
import androidx.camera.media3.effect.Media3Effect
import androidx.media3.common.Effect
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.RgbFilter
import androidx.media3.effect.Contrast
import androidx.media3.effect.GaussianBlur
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.io.File

class MainActivity : AppCompatActivity() {
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var record: TextView
    private lateinit var drive: TextView
    private lateinit var github: TextView
    private lateinit var offlineButton: TextView
    private lateinit var internetStatus: TextView
    private var connectivityManager: ConnectivityManager? = null
    private val internetNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshInternetStatus()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = refreshInternetStatus()
        override fun onLost(network: Network) = refreshInternetStatus()
    }
    private lateinit var flash: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var switchButton: TextView
    private lateinit var topActionGroup: LinearLayout
    private lateinit var topActionStrip: LinearLayout
    private lateinit var phoneBase: android.view.View
    private lateinit var githubBase: android.view.View
    private lateinit var driveBase: android.view.View
    private var selectedTopAction: TextView? = null
    private var camera: Camera? = null
    private var video: VideoCapture<Recorder>? = null
    private var media3Effect: Media3Effect? = null
    private var selectedToneName: String = "Auto"
    @Volatile private var faceDetectedForBeauty: Boolean = false
    private val faceAnalysisExecutor = Executors.newSingleThreadExecutor()
    private val faceDetector: FaceDetector by lazy {
        FaceDetection.getClient(FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .enableTracking()
            .build())
    }
    private var recording: Recording? = null
    private var selector = CameraSelector.DEFAULT_BACK_CAMERA
    private var torch = false
    private var torchToneGenerator: ToneGenerator? = null
    private var started = 0L
    private var accumulatedDurationMs = 0L
    private var nextVideoSequence = 0
    private var continueAfterSegment = false
    private var segmentStartPending = false
    private var switchPending = false
    private var appLeaving = false
    private val handler = Handler(Looper.getMainLooper())
    private val scope = Scope("https://www.googleapis.com/auth/drive.file")
    private val executor by lazy { ContextCompat.getMainExecutor(this) }
    // Rotate each 3-minute part automatically; the recording session continues.
    private val autoStop = Runnable {
        if (recording != null) {
            continueAfterSegment = true
            recording?.stop()
        }
    }
    private val clock = object : Runnable {
        override fun run() {
            if (recording != null) {
                val sec = ((accumulatedDurationMs + System.currentTimeMillis() - started) / 1000).coerceAtLeast(0)
                zoomLabel.text = "%02d:%02d".format(sec / 60, sec % 60)
                updateZoomLabel()
                handler.postDelayed(this, 1000)
            }
        }
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val audioGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (cameraGranted && audioGranted) bindCamera()
        else status.text = "Camera and microphone permission are required."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(0, dp(0), 0, dp(12))
        }
        // Keep controls clear of Android's system bars on edge-to-edge screens.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, bars.top, 0, bars.bottom + dp(12))
            insets
        }
        val brand = label("Camera", 18f).apply { setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(dp(12), 0, dp(6), 0) }
        drive = action("") {
            safelyRunTopAction("Google Drive") {
                markTopAction(drive, R.drawable.ic_fa_cloud_upload)
                val signed = GoogleSignIn.getLastSignedInAccount(this@MainActivity)
                if (signed?.email != null && GoogleSignIn.hasPermissions(signed, scope)) showUploadQueue("drive") else connectDrive()
            }
        }.apply { contentDescription = "Google Drive videos"; setFontAwesomeIcon(this, R.drawable.ic_fa_cloud_upload) }
        offlineButton = action("") { safelyRunTopAction("Phone videos") { markTopAction(offlineButton, R.drawable.ic_fa_mobile); showUploadQueue("phone") } }.apply {
            contentDescription = "Phone Documents videos"
            setFontAwesomeIcon(this, R.drawable.ic_fa_mobile)
        }
        github = action("") { safelyRunTopAction("GitHub") {
            markTopAction(github, R.drawable.ic_fa_folder_open)
            if (!GitHubTokenStore.get(this@MainActivity).isNullOrBlank()) showUploadQueue("github") else showGitHubConnection()
        } }.apply {
            contentDescription = "GitHub shared video library"
            setFontAwesomeIcon(this, R.drawable.ic_fa_folder_open)
        }
        internetStatus = label("⚠", 19f).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(235, 65, 55))
            contentDescription = "No internet connection"
            visibility = android.view.View.GONE
        }
        flash = action("") { toggleFlash() }.apply { contentDescription = "Toggle flash"; setFontAwesomeIcon(this, R.drawable.ic_fa_bolt) }
        topActionGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(iconWithGreenBase(offlineButton), LinearLayout.LayoutParams(dp(42), dp(42)))
            addView(iconWithGreenBase(github), LinearLayout.LayoutParams(dp(42), dp(42)))
            addView(iconWithGreenBase(drive), LinearLayout.LayoutParams(dp(42), dp(42)))
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(brand.apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(0, dp(42), 1f))
            addView(internetStatus, LinearLayout.LayoutParams(dp(26), dp(42)))
            addView(topActionGroup, LinearLayout.LayoutParams(-2, dp(42)))
        }
        topActionStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, dp(3))
            setBackgroundColor(Color.rgb(16, 42, 76))
            addView(actionRow, LinearLayout.LayoutParams(-1, dp(42)))
            addView(android.view.View(this@MainActivity).apply { setBackgroundColor(Color.rgb(45,130,255)) }, LinearLayout.LayoutParams(-1, dp(2)))
        }
        topActionStrip.isLongClickable = true
        topActionStrip.setOnLongClickListener { toggleTopActions(); true }
        root.addView(topActionStrip, LinearLayout.LayoutParams(-1, -2))
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        preview.clipToOutline = false
        preview.background = null
        // One-finger horizontal swipe controls zoom; a short tap triggers autofocus.
        zoomLabel = label("00:00", 14f).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 0)
            background = null
            contentDescription = "Recording timer"
        }
        var gestureStartX = 0f
        var gestureStartY = 0f
        var gestureStartZoom = 1f
        var gestureStartExposure = 0
        var activeGesture = 0 // 0=none, 1=zoom, 2=exposure
        preview.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureStartX = event.x
                    gestureStartY = event.y
                    gestureStartZoom = camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
                    gestureStartExposure = camera?.cameraInfo?.exposureState?.exposureCompensationIndex ?: 0
                    activeGesture = 0
                }
                MotionEvent.ACTION_POINTER_DOWN -> activeGesture = 0
                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount == 1) {
                        val dx = event.x - gestureStartX
                        val dy = event.y - gestureStartY
                        if (activeGesture == 0 && (kotlin.math.abs(dx) > dp(10) || kotlin.math.abs(dy) > dp(10))) {
                            activeGesture = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) 1 else 2
                        }
                        if (activeGesture == 1) {
                            val limits = camera?.cameraInfo?.zoomState?.value
                            if (limits != null) {
                                val factor = Math.pow(2.0, (dx / view.width.coerceAtLeast(1)) * 2.0).toFloat()
                                val targetZoom = (gestureStartZoom * factor).coerceIn(limits.minZoomRatio, limits.maxZoomRatio)
                                updateZoomLabel(zoomOverride = targetZoom)
                                camera?.cameraControl?.setZoomRatio(targetZoom)
                            }
                        } else if (activeGesture == 2) {
                            val exposure = camera?.cameraInfo?.exposureState
                            if (exposure != null && exposure.isExposureCompensationSupported) {
                                val range = exposure.exposureCompensationRange
                                // Dragging upward increases exposure (brighter image); downward reduces it.
                                // Use a more responsive travel distance so the change is visible on a phone screen.
                                val stepDistance = dp(10).coerceAtLeast(1).toFloat()
                                val steps = kotlin.math.round(-dy / stepDistance).toInt()
                                val target = (gestureStartExposure + steps).coerceIn(range.lower, range.upper)
                                val control = camera?.cameraControl
                                if (control != null) {
                                    updateZoomLabel(exposureIndexOverride = target)
                                    requestExposureIndex(target)
                                }
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (activeGesture == 0 && kotlin.math.abs(event.x - gestureStartX) < dp(12) && kotlin.math.abs(event.y - gestureStartY) < dp(12)) {
                        try {
                            val point = preview.meteringPointFactory.createPoint(event.x, event.y)
                            camera?.cameraControl?.startFocusAndMetering(
                                FocusMeteringAction.Builder(point).setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS).build()
                            )
                        } catch (e: Exception) { android.util.Log.w("CameraApp", "Tap autofocus unavailable", e) }
                    }
                    activeGesture = 0
                }
                MotionEvent.ACTION_CANCEL -> activeGesture = 0
            }
            true
        }
        val previewParams = LinearLayout.LayoutParams(-1, 0, 1f)
        val previewFrame = FrameLayout(this).apply {
            addView(preview, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(previewFrame, previewParams)
        status = label("", 13f).apply {
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
        }
        // Record stays at the exact screen center. Torch is immediately beside
        // the camera-switch control, vertically centered on the same control row.
        val controls = FrameLayout(this).apply { minimumHeight = dp(68) }
        record = TextView(this).apply {
            text = "■"; textSize = 22f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            background = circle(Color.rgb(175, 20, 30), dp(3))
            contentDescription = "Stop recording"
            setOnClickListener {
                if (recording != null) stopRecording() else startSegment()
            }
            visibility = android.view.View.VISIBLE
        }
        switchButton = action("") {}.apply {
            gravity = Gravity.CENTER
            background = null
            setFontAwesomeIcon(this, R.drawable.ic_fa_camera_rotate, iconSizeDp = 31)
            contentDescription = "Switch front/back camera"
            isClickable = true
            isFocusable = true
            setOnClickListener {
                selector = if (selector == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                if (recording != null) {
                    switchPending = true
                    continueAfterSegment = true
                    handler.removeCallbacks(autoStop)
                    recording?.stop()
                    status.text = "Switching camera…"
                } else {
                    bindCamera()
                }
            }
        }
        (record.parent as? android.view.ViewGroup)?.removeView(record)
        (switchButton.parent as? android.view.ViewGroup)?.removeView(switchButton)
        controls.addView(record, FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER))
        val filterButton = action("◉") { showToneFilters() }.apply {
            gravity = Gravity.CENTER
            textSize = 25f
            setTextColor(Color.WHITE)
            background = null
            contentDescription = "Video color filters"
        }
        controls.addView(filterButton, FrameLayout.LayoutParams(dp(52), dp(68), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(8)
        })
        flash.apply {
            setPadding(0, 0, 0, 0)
            background = null
            setFontAwesomeIcon(this, R.drawable.ic_fa_bolt, Color.WHITE, iconSizeDp = 22)
        }
        flash.gravity = Gravity.CENTER
        flash.includeFontPadding = false
        switchButton.gravity = Gravity.CENTER
        controls.addView(switchButton, FrameLayout.LayoutParams(dp(52), dp(68), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(8)
        })
        val metricRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), 0, dp(5), 0)
            setBackgroundColor(Color.BLACK)
            val metricValues = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val zoomValue = metricText("1.0x")
                zoomMetricValue = zoomValue
                addView(zoomValue, LinearLayout.LayoutParams(-2, -1))
                addView(label(" • ", 12f).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setTextColor(Color.WHITE)
                }, LinearLayout.LayoutParams(-2, -1))
                val exposureValue = metricText("0.0")
                exposureMetricValue = exposureValue
                addView(exposureValue, LinearLayout.LayoutParams(-2, -1))
            }
            addView(metricValues, LinearLayout.LayoutParams(0, -1, 1f))
            flash.apply {
                setPadding(0, 0, 0, 0)
                background = null
                setFontAwesomeIcon(this, R.drawable.ic_fa_bolt, Color.WHITE, iconSizeDp = 24)
                contentDescription = "Toggle torch"
            }
            addView(flash, LinearLayout.LayoutParams(dp(42), dp(36)))
        }
        val timerRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            zoomLabel.apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(3), dp(12), dp(3))
                background = null
                // Position is calculated after layout from the actual record-button center.
                translationX = 0f
            }
            addView(zoomLabel, LinearLayout.LayoutParams(-2, -2))
        }
        val lowerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(android.view.View(this@MainActivity).apply {
                setBackgroundColor(Color.rgb(45,130,255))
            }, LinearLayout.LayoutParams(-1, dp(2)))
            addView(metricRow, LinearLayout.LayoutParams(-1, dp(36)))
            addView(status)
            addView(timerRow, LinearLayout.LayoutParams(-1, dp(34)))
            addView(controls)
        }
        root.addView(lowerPanel, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
        // Keep the timer's center exactly above the record button, independent of screen width.
        controls.post {
            zoomLabel.translationX = record.left + record.width / 2f - controls.width / 2f
        }
        val videoPermission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
        val requiredPermissions = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, videoPermission)
        if (Build.VERSION.SDK_INT >= 33) requiredPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        val required = requiredPermissions.toTypedArray()
        if (required.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) bindCamera()
        else permissions.launch(required)
        updateDriveLabel()
        updateGitHubLabel()
        observeUploadQueue()
        // Shared Library videos are no longer copied into phone storage.
        WorkManager.getInstance(this).cancelUniqueWork("offline_video_sync")
        File(filesDir, "offline_videos").deleteRecursively()
        updateOfflineButton()
        restoreTopActionsVisibility()
        updateConnectionIndicators()
        registerInternetStatus()
    }


    private fun safelyRunTopAction(label: String, action: () -> Unit) {
        try {
            if (isFinishing || isDestroyed) return
            action()
        } catch (t: Throwable) {
            android.util.Log.e("CameraApp", "$label button failed", t)
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, "$label could not open: " + (t.message ?: t.javaClass.simpleName), Toast.LENGTH_LONG).show()
            }
        }
    }

    // Update only the two affected icon drawables. Avoid rebuilding the entire
    // top-action group while a click is being dispatched.
    private fun markTopAction(view: TextView, iconRes: Int) {
        val previous = selectedTopAction
        if (previous != null && previous !== view) {
            val previousRes = when (previous) {
                offlineButton -> R.drawable.ic_fa_mobile
                github -> R.drawable.ic_fa_folder_open
                drive -> R.drawable.ic_fa_cloud_upload
                else -> R.drawable.ic_fa_bolt
            }
            setFontAwesomeIcon(previous, previousRes, Color.WHITE)
        }
        selectedTopAction = view
        setFontAwesomeIcon(view, iconRes, Color.rgb(111, 177, 255))
    }

    private fun toggleTopActions() {
        if (!::topActionGroup.isInitialized) return
        val hiding = topActionGroup.visibility == android.view.View.VISIBLE
        if (hiding) {
            topActionGroup.animate().alpha(0f).setDuration(220L)
                .withEndAction { topActionGroup.visibility = android.view.View.GONE }.start()
        } else {
            topActionGroup.visibility = android.view.View.VISIBLE
            topActionGroup.alpha = 0f
            topActionGroup.animate().alpha(1f).setDuration(260L).start()
        }
        getSharedPreferences("camera_ui", MODE_PRIVATE).edit().putBoolean("top_actions_hidden", hiding).apply()
    }

    private fun restoreTopActionsVisibility() {
        if (!::topActionGroup.isInitialized) return
        val hidden = getSharedPreferences("camera_ui", MODE_PRIVATE).getBoolean("top_actions_hidden", false)
        topActionGroup.visibility = if (hidden) android.view.View.GONE else android.view.View.VISIBLE
        topActionGroup.alpha = 1f
    }

    private var exposureRequestRunning = false
    private var pendingExposureRequest: Int? = null

    // Serialize CameraX exposure changes. During a fast finger drag, keep only
    // the newest requested value instead of racing several sensor updates.
    private fun requestExposureIndex(index: Int) {
        pendingExposureRequest = index
        dispatchExposureRequest()
    }

    private fun dispatchExposureRequest() {
        if (exposureRequestRunning) return
        val target = pendingExposureRequest ?: return
        pendingExposureRequest = null
        val control = camera?.cameraControl ?: return
        exposureRequestRunning = true
        val update = control.setExposureCompensationIndex(target)
        update.addListener({
            val failure = try {
                update.get()
                null
            } catch (e: Exception) {
                e
            }
            runOnUiThread {
                exposureRequestRunning = false
                if (failure != null) {
                    android.util.Log.e("CameraApp", "Exposure adjustment failed for index $target", failure)
                    if (pendingExposureRequest == null) {
                        updateZoomLabel()
                        Toast.makeText(this, "Camera could not change brightness", Toast.LENGTH_SHORT).show()
                    }
                } else if (pendingExposureRequest == null) {
                    updateZoomLabel()
                }
                if (pendingExposureRequest != null) dispatchExposureRequest()
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(this))
    }

    private fun updateZoomLabel(exposureIndexOverride: Int? = null, zoomOverride: Float? = null) {
        if (recording == null) zoomLabel.text = "00:00"
        val zoom = zoomOverride ?: camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f
        zoomMetricValue?.text = "%.1fx".format(zoom)
        val exposure = camera?.cameraInfo?.exposureState
        val index = exposureIndexOverride ?: exposure?.exposureCompensationIndex ?: 0
        val step = exposure?.exposureCompensationStep
        val evStops = if (step != null && step.denominator != 0) {
            index * step.numerator.toFloat() / step.denominator.toFloat()
        } else 0f
        // Display the exposure value without a decorative plus icon.
        exposureMetricValue?.text = if (kotlin.math.abs(evStops) < 0.005f) "0.0"
            else "%.1f".format(evStops)
    }

    private var zoomMetricValue: TextView? = null
    private var exposureMetricValue: TextView? = null

    private fun metricText(initialValue: String): TextView = label(initialValue, 13f).apply {
        gravity = Gravity.CENTER_VERTICAL
        setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setPadding(0, 0, dp(2), 0)
    }

    private fun setFontAwesomeIcon(view: TextView, resource: Int, tint: Int? = null, iconSizeDp: Int = 22) {
        val icon = androidx.core.content.ContextCompat.getDrawable(this, resource)?.mutate() ?: return
        icon.setTint(tint ?: if (selectedTopAction === view) Color.rgb(111, 177, 255) else Color.WHITE)
        val side = dp(iconSizeDp)
        icon.setBounds(0, 0, side, side)
        view.text = ""
        view.setCompoundDrawables(null, icon, null, null)
        view.compoundDrawablePadding = 0
        view.gravity = Gravity.CENTER
    }

    private fun selectTopAction(view: TextView, selected: Boolean = true) {
        selectedTopAction = if (selected) view else null
        listOf(flash, offlineButton, github, drive).forEach { button ->
            val active = selected && button === view
            // Keep the icon area visually clean: selection changes only the icon tint.
            button.background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
            }
            val iconRes = when (button) {
                flash -> R.drawable.ic_fa_bolt
                offlineButton -> R.drawable.ic_fa_mobile
                github -> R.drawable.ic_fa_folder_open
                else -> R.drawable.ic_fa_cloud_upload
            }
            setFontAwesomeIcon(button, iconRes)
        }
    }

    private fun label(text: String, size: Float) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(Color.WHITE)
    }
    private fun action(text: String, onClick: () -> Unit) = label(text, 14f).apply {
        gravity = Gravity.CENTER; setPadding(dp(5), dp(5), dp(5), dp(5))
        background = GradientDrawable().apply { setColor(Color.TRANSPARENT); cornerRadius = dp(6).toFloat() }
        isClickable = true; isFocusable = true; setOnClickListener { onClick() }
    }

    private fun iconWithGreenBase(button: android.view.View): FrameLayout = FrameLayout(this).apply {
        addView(button, FrameLayout.LayoutParams(-1, -1))
        val indicator = android.view.View(this@MainActivity).apply {
            background = GradientDrawable().apply { setColor(Color.RED); cornerRadius = dp(8).toFloat() }
        }
        when (button) {
            offlineButton -> phoneBase = indicator
            github -> githubBase = indicator
            drive -> driveBase = indicator
        }
        val params = FrameLayout.LayoutParams(dp(22), dp(3), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        params.bottomMargin = dp(7)
        addView(indicator, params)
    }

    private fun updateConnectionIndicators() {
        if (::phoneBase.isInitialized) {
            val p = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
            phoneBase.background = GradientDrawable().apply {
                setColor(if (ContextCompat.checkSelfPermission(this@MainActivity, p) == PackageManager.PERMISSION_GRANTED) Color.rgb(65,220,130) else Color.RED)
                cornerRadius = dp(8).toFloat()
            }
        }
        if (::githubBase.isInitialized) githubBase.background = GradientDrawable().apply {
            setColor(if (!GitHubTokenStore.get(this@MainActivity).isNullOrBlank()) Color.rgb(65,220,130) else Color.RED)
            cornerRadius = dp(8).toFloat()
        }
        if (::driveBase.isInitialized) {
            val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)
            val ok = account?.email != null && GoogleSignIn.hasPermissions(account, scope)
            driveBase.background = GradientDrawable().apply {
                setColor(if (ok) Color.rgb(65,220,130) else Color.RED)
                cornerRadius = dp(8).toFloat()
            }
        }
    }
    private fun circle(color: Int, stroke: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(color); setStroke(stroke, Color.WHITE)
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toggleFlash() {
        val c = camera ?: return
        if (!c.cameraInfo.hasFlashUnit()) Toast.makeText(this, "Flash unavailable", Toast.LENGTH_SHORT).show()
        else {
            torch = !torch
            c.cameraControl.enableTorch(torch)
            selectTopAction(flash, torch)
            playTorchSound(torch)
        }
    }

    private fun playTorchSound(enabled: Boolean) {
        try {
            if (torchToneGenerator == null) {
                // Full-volume, short confirmation tone; only the torch button uses it.
                torchToneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
            }
            val tone = if (enabled) ToneGenerator.TONE_PROP_BEEP2 else ToneGenerator.TONE_PROP_ACK
            torchToneGenerator?.startTone(tone, 190)
        } catch (e: RuntimeException) {
            android.util.Log.w("CameraApp", "Torch sound unavailable", e)
        }
    }

    private fun updateGitHubLabel() {
        if (::github.isInitialized) {
            val connected = !GitHubTokenStore.get(this@MainActivity).isNullOrBlank()
            setFontAwesomeIcon(github, R.drawable.ic_fa_folder_open)
            github.contentDescription = if (connected) "GitHub video backup connected" else "Connect GitHub video backup"
            updateConnectionIndicators()
        }
    }

    private fun showGitHubConnection() {
        if (!GitHubTokenStore.get(this@MainActivity).isNullOrBlank()) {
            AlertDialog.Builder(this)
                .setTitle("GitHub video backup")
                .setMessage("GitHub is connected. You can change the token or disconnect the account.")
                .setPositiveButton("Change token") { _, _ -> promptGitHubToken() }
                .setNeutralButton("Disconnect") { _, _ ->
                    GitHubTokenStore.clear(this)
                    updateGitHubLabel()
                    Toast.makeText(this, "GitHub disconnected", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        } else {
            promptGitHubToken()
        }
    }

    private fun promptGitHubToken() {
        val field = android.widget.EditText(this).apply {
            hint = "github_pat_…"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field, LinearLayout.LayoutParams(-1, dp(52)))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Connect GitHub")
            .setMessage("Create a fine-grained token, select only the milkscaleapp/camera repository, and grant Contents permission with Read and write access. The token is stored encrypted on this phone.")
            .setView(box)
            .setPositiveButton("Connect", null)
            .setNeutralButton("Create token") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/settings/personal-access-tokens/new")))
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val token = field.text.toString().trim()
                if (token.isBlank()) {
                    field.error = "GitHub token required"
                    return@setOnClickListener
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                Thread {
                    val valid = try { GitHubReleaseUploader.validateToken(token) } catch (_: Exception) { false }
                    runOnUiThread {
                        if (valid) {
                            GitHubTokenStore.save(this, token)
                            updateGitHubLabel()
                            dialog.dismiss()
                            Toast.makeText(this, "GitHub connected. New videos will upload to GitHub Releases.", Toast.LENGTH_LONG).show()
                            if (video != null && recording == null) startSegment()
                        } else {
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            field.error = "Token invalid or camera repository access missing"
                        }
                    }
                }.start()
            }
        }
        dialog.show()
    }

    private fun connectDrive() {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).requestEmail().requestScopes(scope).build()
        startActivityForResult(GoogleSignIn.getClient(this, options).signInIntent, 701)
    }
    @Deprecated("Google Sign-In callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 701) return
        try {
            val account = GoogleSignIn.getSignedInAccountFromIntent(data).getResult(ApiException::class.java)
            if (account.email == null || !GoogleSignIn.hasPermissions(account, scope)) status.text = "Drive permission was not granted."
            else {
                updateDriveLabel()
                Toast.makeText(this, "Google Drive connected", Toast.LENGTH_SHORT).show()
                if (video != null && recording == null) startSegment()
            }
        } catch (_: Exception) { status.text = "Google Drive connection cancelled or failed." }
    }
    private fun observeUploadQueue() {
        WorkManager.getInstance(this).getWorkInfosByTagLiveData("drive_upload").observe(this) { infos ->
            latestUploadInfos = infos
            if (uploadQueueDialogIsShowing() && uploadQueueModeQueue && uploadQueueSection == "drive") renderUploadQueue(infos,"drive")
        }
    }

    private fun registerInternetStatus() {
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        refreshInternetStatus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                connectivityManager?.registerDefaultNetworkCallback(internetNetworkCallback)
            } catch (_: Exception) { refreshInternetStatus() }
        }
    }

    private fun refreshInternetStatus() {
        val cm = connectivityManager ?: return
        val network = cm.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        runOnUiThread {
            internetStatus.visibility = if (online) android.view.View.GONE else android.view.View.VISIBLE
            internetStatus.contentDescription = if (online) "Internet connected" else "No internet connection"
        }
    }

    private fun updateDriveLabel() {
        val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)
        val connected = account?.email != null && GoogleSignIn.hasPermissions(account, scope)
        drive.visibility = android.view.View.VISIBLE
        setFontAwesomeIcon(drive, R.drawable.ic_fa_cloud_upload)
        // Keep the opening screen clean; connection state is shown by the icon indicator.
        if (recording == null) status.text = ""
        updateConnectionIndicators()
    }

    private var selectedToneStrength: Float = 0.78f

    @OptIn(UnstableApi::class)
    private fun effectsForTone(name: String, intensity: Float = selectedToneStrength): List<Effect> {
        val amount = intensity.coerceIn(0f, 1f)
        val hsl = { saturation: Float, lightness: Float ->
            HslAdjustment.Builder().adjustSaturation(saturation * amount).adjustLightness(lightness * amount).build()
        }
        val rgb = { red: Float, green: Float, blue: Float ->
            RgbAdjustment.Builder()
                .setRedScale(1f + (red - 1f) * amount)
                .setGreenScale(1f + (green - 1f) * amount)
                .setBlueScale(1f + (blue - 1f) * amount)
                .build()
        }
        return when (name) {
            "Auto" -> listOf(hsl(5f, 0.8f), Contrast(0.035f * amount))
            "Natural" -> listOf(hsl(7f, 1.5f), Contrast(0.04f * amount))
            "Vivid" -> listOf(hsl(26f, 1f), Contrast(0.13f * amount))
            "Warm" -> listOf(rgb(1.07f, 1.02f, 0.92f), hsl(5f, 1f))
            "Cool" -> listOf(rgb(0.93f, 1.01f, 1.09f), hsl(4f, 0f))
            "Golden" -> listOf(rgb(1.10f, 1.04f, 0.86f), hsl(9f, 2f), Contrast(0.06f * amount))
            "Cinematic" -> listOf(hsl(-13f, -1f), rgb(1.03f, 1.00f, 1.06f), Contrast(0.18f * amount))
            "Vintage" -> listOf(rgb(1.10f, 1.00f, 0.82f), hsl(-8f, 3f), Contrast(-0.05f * amount))
            "Black & White" -> listOf(RgbFilter.createGrayscaleFilter(), Contrast(0.12f * amount))
            "Negative" -> listOf(RgbFilter.createInvertedFilter())
            // Face detection gates this subtle soft-focus look. Gaussian blur is applied
            // to the whole frame by Media3; it is not a skin-only segmentation mask.
            "Beauty" -> if (faceDetectedForBeauty && amount > 0f)
                listOf(GaussianBlur(0.25f + 0.45f * amount), hsl(3f, 0.7f), Contrast(0.025f * amount))
                else emptyList()
            else -> emptyList()
        }
    }

    @OptIn(UnstableApi::class)
    private fun applySelectedTone() {
        try {
            media3Effect?.setEffects(effectsForTone(selectedToneName))
        } catch (error: Exception) {
            selectedToneName = "Original"
            selectedToneStrength = 0.78f
            media3Effect?.setEffects(emptyList())
            Toast.makeText(this, "Filter unavailable on this camera", Toast.LENGTH_LONG).show()
            android.util.Log.e("CameraApp", "Could not apply camera filter", error)
        }
    }

    @OptIn(UnstableApi::class)
    private fun showToneFilters() {
        val names = arrayOf("Auto", "Original", "Beauty", "Natural", "Vivid", "Warm", "Cool", "Golden", "Cinematic", "Vintage", "Black & White", "Negative")
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val strengthTitle = label("Filter strength  " + (selectedToneStrength * 100).toInt() + "%", 13f).apply {
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(4), 0, dp(2))
        }
        val strength = android.widget.SeekBar(this).apply {
            max = 100
            progress = (selectedToneStrength * 100).toInt()
        }
        panel.addView(strengthTitle)
        panel.addView(strength, LinearLayout.LayoutParams(-1, dp(42)))
        val grid = android.widget.GridLayout(this).apply {
            columnCount = 2
            useDefaultMargins = false
            alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Live video filters")
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(panel)
                addView(grid)
            })
            .setPositiveButton("Done", null)
            .setNegativeButton("Reset", null)
            .create()

        fun refreshChoices() {
            grid.removeAllViews()
            names.forEach { name ->
                val selected = name == selectedToneName
                val choice = TextView(this).apply {
                    text = (if (selected) "✓  " else "") + name
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(if (selected) Color.WHITE else Color.rgb(35, 40, 48))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(if (selected) Color.rgb(35, 112, 220) else Color.rgb(238, 241, 246))
                        if (selected) setStroke(dp(1), Color.rgb(35, 112, 220))
                    }
                    isClickable = true
                    isFocusable = true
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                    setOnClickListener {
                        selectedToneName = name
                        applySelectedTone()
                        refreshChoices()
                    }
                }
                val params = android.widget.GridLayout.LayoutParams().apply {
                    width = 0
                    height = dp(44)
                    columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
                grid.addView(choice, params)
            }
        }
        strength.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                selectedToneStrength = progress / 100f
                strengthTitle.text = "Filter strength  " + progress + "%"
                applySelectedTone()
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) = Unit
        })
        refreshChoices()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                selectedToneName = "Original"
                selectedToneStrength = 0.78f
                strength.progress = 78
                applySelectedTone()
                refreshChoices()
            }
        }
        dialog.show()
    }

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val previewBuilder = Preview.Builder()
            Camera2Interop.Extender(previewBuilder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                // Ask Camera2 for its higher-quality edge and noise processing when supported.
                .setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                .setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            val previewUseCase = previewBuilder.build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val recorder = Recorder.Builder()
                // Prioritize 1080p on both lenses; CameraX falls back when a lens cannot provide it.
                .setQualitySelector(
                    QualitySelector.fromOrderedList(
                        listOf(Quality.FHD, Quality.HD, Quality.SD),
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)
                    )
                )
                // Higher Full-HD bitrate to reduce visible macroblocking and square compression artifacts.
                // 8 Mbps is a quality/size compromise for 1080p H.264; actual sensor/encoder limits still apply.
                .setTargetVideoEncodingBitRate(8_000_000)
                .build()
            val videoBuilder = VideoCapture.Builder(recorder)
            // Apply continuous focus, automatic exposure and white balance to the actual
            // recording stream as well as the preview stream.
            Camera2Interop.Extender(videoBuilder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                // Request the same high-quality edge and noise processing for the encoded video stream.
                .setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                .setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            video = videoBuilder.build()
            try {
                provider.unbindAll()
                // Do not derive the recording crop from the tall on-screen preview panel.
                // Use a standard portrait/landscape video frame so the preview UI height
                // cannot silently crop Full-HD recording down to a narrow 2:3 image.
                val displayRotation = preview.display?.rotation ?: windowManager.defaultDisplay.rotation
                val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                val videoAspectRatio = if (portrait) Rational(9, 16) else Rational(16, 9)
                val viewPort = ViewPort.Builder(videoAspectRatio, displayRotation)
                    .setScaleType(ViewPort.FILL_CENTER)
                    .build()
                val effect = media3Effect ?: Media3Effect(
                    this,
                    CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
                    executor
                ) { error ->
                    android.util.Log.e("CameraApp", "GPU video filter failed", error)
                    runOnUiThread { Toast.makeText(this, "Video filter could not start", Toast.LENGTH_SHORT).show() }
                }.also { media3Effect = it }
                effect.setEffects(effectsForTone(selectedToneName))
                val groupBuilder = UseCaseGroup.Builder()
                    .setViewPort(viewPort)
                    .addUseCase(previewUseCase)
                    .addUseCase(video!!)
                    .addEffect(effect)

                // Face analysis is only needed by Beauty. Keeping a 480x360 analysis
                // stream active for every other filter wastes camera bandwidth and GPU time.
                if (selectedToneName == "Beauty") {
                    val faceAnalysis = ImageAnalysis.Builder()
                        .setTargetResolution(android.util.Size(480, 360))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    faceAnalysis.setAnalyzer(faceAnalysisExecutor) { imageProxy ->
                        val mediaImage = imageProxy.image
                        if (mediaImage == null || selectedToneName != "Beauty") {
                            imageProxy.close()
                        } else {
                            val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                            faceDetector.process(input)
                                .addOnSuccessListener(faceAnalysisExecutor) { faces ->
                                    val detected = faces.isNotEmpty()
                                    if (faceDetectedForBeauty != detected) {
                                        faceDetectedForBeauty = detected
                                        runOnUiThread { if (selectedToneName == "Beauty") applySelectedTone() }
                                    }
                                }
                                .addOnFailureListener(faceAnalysisExecutor) { error ->
                                    android.util.Log.w("CameraApp", "Face detection failed", error)
                                }
                                .addOnCompleteListener(faceAnalysisExecutor) { imageProxy.close() }
                        }
                    }
                    groupBuilder.addUseCase(faceAnalysis)
                }
                camera = provider.bindToLifecycle(this, selector, groupBuilder.build())
                android.util.Log.i(
                    "CameraApp",
                    "Bound " + (if (selector == CameraSelector.DEFAULT_FRONT_CAMERA) "front" else "back") +
                        " camera; video resolution=" + video?.resolutionInfo?.resolution + ", viewport=" + videoAspectRatio
                )
                torch = false
                updateZoomLabel()
                val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)
                val driveReady = account?.email != null && GoogleSignIn.hasPermissions(account, scope)
                val githubReady = !GitHubTokenStore.get(this@MainActivity).isNullOrBlank()
                if ((driveReady || githubReady) && recording == null) {
                    startSegment()
                } else {
                    status.text = ""
                }
            } catch (_: Exception) { status.text = "Camera could not start. Check permissions." }
        }, executor)
    }

    private fun startSegment() {
        if (segmentStartPending || recording != null) return
        appLeaving = false
        val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)
        val driveReady = account?.email != null && GoogleSignIn.hasPermissions(account, scope)
        val githubToken = GitHubTokenStore.get(this@MainActivity)
        val githubReady = !githubToken.isNullOrBlank()
        if (!driveReady && !githubReady) {
            status.text = "Connect Google Drive or GitHub before recording."; return
        }
        val capture = video ?: run { status.text = "Camera is starting…"; return }
        // Start the camera immediately using the locally saved sequence. Remote
        // Drive/GitHub scans happen in parallel and only adjust the next clip number.
        segmentStartPending = true
        val countPrefs = getSharedPreferences("upload_counts", MODE_PRIVATE)
        val needsInitialScan = nextVideoSequence == 0
        val savedNext = (countPrefs.getInt("file_sequence", 0) + 1).coerceAtLeast(1)
        val sequence = if (nextVideoSequence > 0) nextVideoSequence else savedNext
        nextVideoSequence = sequence + 1
        countPrefs.edit().putInt("file_sequence", sequence).apply()
        segmentStartPending = false
        beginSegmentRecording(capture, account, sequence)
        if (needsInitialScan) {
            Thread {
                var highest = 0
                try { highest = maxOf(highest, highestPhoneVideoNumber()) } catch (e: Exception) {
                    android.util.Log.w("CameraApp", "Phone video scan failed", e)
                }
                try {
                    val pendingNames = File(filesDir, "pending_uploads").listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
                    highest = maxOf(highest, maxVideoNumber(pendingNames))
                } catch (_: Exception) { }
                if (driveReady && account?.email != null) try {
                    highest = maxOf(highest, maxVideoNumber(DriveUploader.listUploadedFiles(this, account.email!!).map { it.name }))
                } catch (e: Exception) { android.util.Log.w("CameraApp", "Drive video scan failed", e) }
                if (githubReady && !githubToken.isNullOrBlank()) try {
                    highest = maxOf(highest, maxVideoNumber(GitHubReleaseUploader.listExistingVideoNames(githubToken)))
                } catch (e: Exception) { android.util.Log.w("CameraApp", "GitHub video scan failed", e) }
                if (highest + 1 > nextVideoSequence) {
                    nextVideoSequence = highest + 1
                    getSharedPreferences("upload_counts", MODE_PRIVATE).edit().putInt("file_sequence", highest).apply()
                }
            }.start()
        }
    }

    private fun maxVideoNumber(names: List<String>): Int {
        val pattern = Regex("""(?:camera[-_ ]*|camera\s*\()?([0-9]+)\)?\.mp4$""", RegexOption.IGNORE_CASE)
        return names.mapNotNull { name -> pattern.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull() }.maxOrNull() ?: 0
    }

    private fun highestPhoneVideoNumber(): Int {
        val names = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(MediaStore.Video.Media.DISPLAY_NAME)
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("Documents/Camera/%"),
                null
            )?.use { cursor ->
                val column = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
                if (column >= 0) while (cursor.moveToNext()) names.add(cursor.getString(column))
            }
        } else {
            val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Camera")
            folder.listFiles()?.filter { it.isFile }?.forEach { names.add(it.name) }
        }
        return maxVideoNumber(names)
    }

    private fun beginSegmentRecording(capture: VideoCapture<Recorder>, account: com.google.android.gms.auth.api.signin.GoogleSignInAccount?, sequence: Int) {
        val name = "Camera(" + sequence + ").mp4"
        // App-private cache: clips are not published to MediaStore, Gallery, or File Manager.
        val clipFile = File(cacheDir, name)
        val output = FileOutputOptions.Builder(clipFile).build()
        recording = capture.output.prepareRecording(this, output).withAudioEnabled().start(executor) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    started = System.currentTimeMillis()
                    record.visibility = android.view.View.VISIBLE
                    record.text = "■"
                    record.contentDescription = "Stop recording"
                    status.text = ""
                    zoomLabel.text = "%02d:%02d".format(accumulatedDurationMs / 60000L, (accumulatedDurationMs / 1000L) % 60L)
                    record.background = circle(Color.rgb(175, 20, 30), dp(4))
                    handler.removeCallbacks(autoStop); handler.postDelayed(autoStop, 180000L); handler.post(clock)
                }
                is VideoRecordEvent.Finalize -> {
                    handler.removeCallbacks(autoStop); handler.removeCallbacks(clock)
                    accumulatedDurationMs += (System.currentTimeMillis() - started).coerceAtLeast(0L)
                    recording = null
                    val restart = continueAfterSegment
                    continueAfterSegment = false
                    if (event.hasError()) {
                        clipFile.delete()
                        status.text = recordingErrorMessage(event)
                    } else {
                        status.text = ""
                        Thread {
                            val localSaved = saveToDocuments(clipFile)
                            val uploadCopy = persistForUpload(clipFile)
                            clipFile.delete()
                            runOnUiThread {
                                if (!localSaved) status.text = "Video recorded, but could not save a copy in Documents/Camera. Check free storage and file access."
                                if (uploadCopy != null) enqueueUpload(uploadCopy.absolutePath, account?.email.orEmpty())
                                else status.text = "Video recorded, but could not prepare the upload file. Check free storage."
                            }
                        }.start()
                    }
                    record.visibility = android.view.View.VISIBLE
                    if (restart && !appLeaving && !isFinishing && !isDestroyed) {
                        // Start the next part after CameraX has fully released the previous encoder.
                        record.text = "■"
                        record.background = circle(Color.rgb(175, 20, 30), dp(3))
                        handler.post({
                            if (!appLeaving && !isFinishing && !isDestroyed && recording == null) {
                                if (switchPending) {
                                    switchPending = false
                                    bindCamera()
                                } else {
                                    startSegment()
                                }
                            }
                        })
                    } else {
                        switchPending = false
                        accumulatedDurationMs = 0L
                        record.text = "▶"
                        zoomLabel.text = "00:00"
                        record.contentDescription = "Start recording"
                        record.background = circle(Color.rgb(25, 145, 75), dp(3))
                    }
                }
            }
        }
    }
    private fun recordingErrorMessage(event: VideoRecordEvent.Finalize): String {
        val detail = event.cause?.localizedMessage?.takeIf { it.isNotBlank() }
        return when (event.error) {
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "Recording stopped: phone storage is full. Free up space and try again."
            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED -> "Recording stopped: the video encoder failed. Close other camera apps and try again."
            VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR -> "Recording stopped: camera recorder error. Restart the app and try again."
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "Recording stopped: camera source became inactive."
            VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS -> "Recording stopped: invalid video file destination."
            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> "Recording stopped: no valid video data was created."
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> "Recording reached the file size limit."
            else -> "Recording failed (CameraX error " + event.error + "). " + (detail ?: "Check free storage, camera access and available memory.")
        }
    }

    private fun saveToDocuments(source: File): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/Camera")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                    put(MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)
                }
                val uri = contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
                    ?: return false
                try {
                    contentResolver.openOutputStream(uri, "w")?.use { output ->
                        source.inputStream().use { input -> input.copyTo(output) }
                    } ?: throw java.io.IOException("Could not open Documents output")
                    val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    contentResolver.update(uri, ready, null, null)
                    true
                } catch (e: Exception) {
                    contentResolver.delete(uri, null, null)
                    throw e
                }
            } else {
                val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Camera")
                if (!folder.exists() && !folder.mkdirs()) return false
                source.copyTo(File(folder, source.name), overwrite = true)
                true
            }
        } catch (e: Exception) {
            android.util.Log.e("CameraApp", "Could not save clip to Documents", e)
            false
        }
    }

    private fun persistForUpload(source: File): File? {
        return try {
            val folder = File(filesDir, "pending_uploads")
            if (!folder.exists() && !folder.mkdirs()) return null
            val destination = File(folder, source.name)
            source.copyTo(destination, overwrite = true)
            // Preserve the original clip timestamp for the upload queue's date/time.
            destination.setLastModified(source.lastModified())
            destination
        } catch (e: Exception) {
            android.util.Log.e("CameraApp", "Could not persist clip for Drive upload", e)
            null
        }
    }

    private fun enqueueUpload(filePath: String, email: String) {
        getSharedPreferences("upload_errors", MODE_PRIVATE).edit().remove(File(filePath).name).apply()
        val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
            // Ask Android to start each finalized clip promptly, even while the next clip records.
            // If expedited quota is unavailable, WorkManager safely falls back to normal scheduling.
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, java.util.concurrent.TimeUnit.SECONDS)
            .setInputData(Data.Builder().putString("filePath", filePath).putString("account", email).build())
            .addTag("queued_at:" + System.currentTimeMillis())
            .addTag("drive_upload")
            .addTag("upload_file:" + File(filePath).name)
            .apply {
                if (email.isNotBlank()) addTag("upload_target:drive")
                if (!GitHubTokenStore.get(this@MainActivity).isNullOrBlank()) addTag("upload_target:github")
            }
            .build()
        // Append every new clip to one unique WorkManager chain.
        // APPEND keeps uploads strictly sequential in the order clips enter the queue.
        WorkManager.getInstance(this)
            .beginUniqueWork("drive_upload_fifo_queue", androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE, request)
            .enqueue()
    }
    private fun updateOfflineButton() {
        if (!::offlineButton.isInitialized) return
        setFontAwesomeIcon(offlineButton, R.drawable.ic_fa_mobile, Color.WHITE)
        offlineButton.contentDescription = "Phone Documents videos"
        updateConnectionIndicators()
    }

    private fun showUploadQueue(section: String = "drive", initialQueue: Boolean = false) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
        }
        val modes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0,dp(2),0,dp(8)) }
        val queueMode = action("Queue", {})
        val videosMode = action("Videos", {})
        modes.addView(queueMode, LinearLayout.LayoutParams(0,dp(46),1f).apply { setMargins(dp(2),0,dp(4),0) })
        modes.addView(videosMode, LinearLayout.LayoutParams(0,dp(46),1f).apply { setMargins(dp(4),0,dp(2),0) })
        content.addView(modes)
        val scroll = android.widget.ScrollView(this).apply { isFillViewport = true }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(3),dp(5),dp(3),dp(5)) }
        scroll.addView(list, android.view.ViewGroup.LayoutParams(-1, -1))
        content.addView(scroll, LinearLayout.LayoutParams(-1,0,1f))
        val pageTitle = when(section) { "drive" -> "Google Drive"; "github" -> "Shared Library"; else -> "Phone Videos" }
        // Use a fully custom dialog layout so the Close action is anchored to the true bottom edge.
        val dialog = android.app.Dialog(this)
        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(8))
            addView(label(pageTitle, 18f).apply {
                setTextColor(Color.rgb(28, 31, 36))
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, dp(42), 1f))
        }
        content.addView(titleBar, 0, LinearLayout.LayoutParams(-1, dp(48)))
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.BOTTOM
            setPadding(0, 0, 0, 0)
        }
        val closeButton = action("CLOSE") { dialog.dismiss() }.apply {
            setTextColor(Color.rgb(0, 121, 107))
            setPadding(dp(10), 0, dp(4), 0)
            gravity = Gravity.CENTER
        }
        footer.addView(closeButton, LinearLayout.LayoutParams(-2, dp(44)))
        content.addView(footer, LinearLayout.LayoutParams(-1, dp(44)))
        dialog.setContentView(content)
        val dialogHeight = (resources.displayMetrics.heightPixels * 0.78f).toInt()
        content.layoutParams = android.widget.FrameLayout.LayoutParams(-1, dialogHeight)
        dialog.window?.apply {
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.WHITE); cornerRadius=dp(22).toFloat() })
            setLayout(-1, dialogHeight)
        }
        dialog.show()
        dialog.window?.setLayout(-1, dialogHeight)
        uploadQueueDialog=dialog; uploadQueueContainer=list
        uploadQueueSection=section; uploadQueueModeQueue=initialQueue
        fun paint(selected: TextView, other: TextView) {
            selected.background=GradientDrawable().apply { cornerRadius=dp(8).toFloat(); setColor(Color.rgb(225,229,235)); setStroke(dp(1),Color.rgb(150,157,167)) }
            selected.setTextColor(Color.BLACK)
            other.background=GradientDrawable().apply { cornerRadius=dp(8).toFloat(); setColor(Color.rgb(245,246,248)); setStroke(dp(1),Color.rgb(205,209,216)) }
            other.setTextColor(Color.DKGRAY)
        }
        fun render() {
            paint(if(uploadQueueModeQueue) queueMode else videosMode, if(uploadQueueModeQueue) videosMode else queueMode)
            list.removeAllViews()
            when(uploadQueueSection) {
                "drive" -> if(uploadQueueModeQueue) renderUploadQueue(latestUploadInfos,"drive") else loadDriveVideos()
                "github" -> if(uploadQueueModeQueue) renderUploadQueue(latestUploadInfos,"github") else loadGitHubLibrary()
                else -> if(uploadQueueModeQueue) renderPhoneQueue(list) else loadPhoneDocuments()
            }
        }
        videosMode.setOnClickListener { uploadQueueModeQueue=false; render() }
        queueMode.setOnClickListener { uploadQueueModeQueue=true; render() }
        WorkManager.getInstance(this).getWorkInfosByTagLiveData("drive_upload").observe(this) { infos ->
            latestUploadInfos=infos
            if(uploadQueueDialogIsShowing() && uploadQueueModeQueue && uploadQueueSection!="phone") renderUploadQueue(infos,uploadQueueSection)
        }
        render()
    }
    private var uploadQueueDialog: android.app.Dialog? = null
    private var uploadQueueContainer: LinearLayout? = null
    private var uploadQueueSection = "drive"
    private var uploadQueueModeQueue = false
    private var latestUploadInfos: List<androidx.work.WorkInfo> = emptyList()
    private fun uploadQueueDialogIsShowing(): Boolean = uploadQueueDialog?.isShowing == true

    private fun videoMeta(file: File?): String {
        if (file == null) return "Date and time unavailable"
        return java.text.SimpleDateFormat("dd MMM yyyy • hh:mm a", java.util.Locale.getDefault())
            .format(java.util.Date(file.lastModified()))
    }

    private fun fileSizeLabel(file: File?): String =
        if (file == null) "Size unavailable"
        else android.text.format.Formatter.formatShortFileSize(this, file.length())

    private fun toggleUploadPause(name: String, target: String) {
        val prefs = getSharedPreferences("upload_pauses", MODE_PRIVATE)
        val matching = latestUploadInfos.filter { info -> info.tags.any { it == "upload_file:$name" } }
        val active = matching.any { info ->
            info.state == androidx.work.WorkInfo.State.ENQUEUED ||
                info.state == androidx.work.WorkInfo.State.RUNNING ||
                info.state == androidx.work.WorkInfo.State.BLOCKED
        }
        if (!active) {
            // A failed, completed-paused, or orphaned local file can be retried with one tap.
            prefs.edit().putBoolean(name, false).apply()
            val file = File(filesDir, "pending_uploads/$name")
            if (file.isFile) {
                val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)?.email.orEmpty()
                enqueueUpload(file.absolutePath, account)
            }
        } else {
            val pause = !prefs.getBoolean(name, false)
            prefs.edit().putBoolean(name, pause).apply()
            if (!pause) {
                // A paused worker completes its FIFO slot; re-append after that slot is terminal.
                val stillActive = latestUploadInfos.any { info ->
                    info.tags.any { it == "upload_file:$name" } &&
                        (info.state == androidx.work.WorkInfo.State.ENQUEUED ||
                         info.state == androidx.work.WorkInfo.State.RUNNING ||
                         info.state == androidx.work.WorkInfo.State.BLOCKED)
                }
                if (!stillActive) {
                    val file = File(filesDir, "pending_uploads/$name")
                    if (file.isFile) {
                        val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)?.email.orEmpty()
                        enqueueUpload(file.absolutePath, account)
                    }
                }
            }
        }
        renderUploadQueue(latestUploadInfos, target)
    }

    // Tap any queue row to stop only that video's upload; percentage and file size stay visible.
    private fun addVideoCard(
        list: LinearLayout,
        name: String,
        meta: String,
        progress: Int = 0,
        sizeText: String = "Size unavailable",
        progressText: String? = null,
        paused: Boolean = false,
        onTap: (() -> Unit)? = null
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            if (onTap != null) {
                isClickable = true
                isFocusable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener { onTap() }
            }
        }
        row.addView(VideoFileIcon(this, paused, durationForFile(File(filesDir, "pending_uploads/$name"))), LinearLayout.LayoutParams(dp(32), dp(38)))
        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }
        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heading.addView(label(name, 12.5f).apply {
            setTextColor(Color.rgb(28, 31, 36))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(label(if (progress > 0) "$progress% • $sizeText" else sizeText, 10.5f).apply {
            setTextColor(Color.rgb(76, 83, 94))
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
            setPadding(dp(4), 0, 0, 0)
        })
        details.addView(heading)
        details.addView(label(meta, 10f).apply {
            setTextColor(Color.rgb(105, 111, 120))
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
        })
        details.addView(
            android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                this.progress = progress.coerceIn(0, 100)
            }, LinearLayout.LayoutParams(-1, dp(3)).apply { topMargin = dp(6) }
        )
        row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        list.addView(row, LinearLayout.LayoutParams(-1, -2))
        list.addView(android.view.View(this).apply {
            setBackgroundColor(Color.rgb(225, 228, 232))
        }, LinearLayout.LayoutParams(-1, dp(1)))
    }

    private fun addDriveVideoRow(list: LinearLayout, name: String, meta: String, last: Boolean, durationText: String = "", onClick: (() -> Unit)? = null) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick?.invoke() }
        }
        val videoIcon = VideoFileIcon(this, false, durationText)
        row.addView(videoIcon, LinearLayout.LayoutParams(dp(32), dp(38)))
        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }
        details.addView(label(name, 13f).apply {
            setTextColor(Color.rgb(28, 31, 36))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        details.addView(label(meta, 10.5f).apply {
            setTextColor(Color.rgb(105, 111, 120))
            setPadding(0, dp(3), 0, 0)
            maxLines = 1
        })
        row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        list.addView(row, LinearLayout.LayoutParams(-1, -2))
        if (!last) list.addView(android.view.View(this).apply {
            setBackgroundColor(Color.rgb(225, 228, 232))
        }, LinearLayout.LayoutParams(-1, dp(1)))
    }

    private fun renderUploadQueue(infos: List<androidx.work.WorkInfo>, target: String) {
        val list = uploadQueueContainer ?: return
        list.removeAllViews()
        val pendingFiles = File(filesDir, "pending_uploads").listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()
        val cancelPrefs = getSharedPreferences("upload_cancellations", MODE_PRIVATE)
        val pausePrefs = getSharedPreferences("upload_pauses", MODE_PRIVATE)
        val visibleInfos = infos
            .filter { info ->
                val destinations = info.tags.filter { it.startsWith("upload_target:") }.map { it.removePrefix("upload_target:") }
                val belongs = if (destinations.isNotEmpty()) target in destinations else true
                belongs && !info.progress.getBoolean(if (target == "drive") "drive_done" else "github_done", false) &&
                    info.state != androidx.work.WorkInfo.State.SUCCEEDED &&
                    info.state != androidx.work.WorkInfo.State.CANCELLED &&
                    !cancelPrefs.getBoolean(info.id.toString(), false)
            }
            .sortedWith(compareBy<androidx.work.WorkInfo> { info ->
                val name = info.tags.firstOrNull { it.startsWith("upload_file:") }?.removePrefix("upload_file:").orEmpty()
                pausePrefs.getBoolean(name, false)
            }.thenBy { info -> info.tags.firstOrNull { it.startsWith("queued_at:") }?.removePrefix("queued_at:")?.toLongOrNull() ?: Long.MAX_VALUE }
                .thenBy { it.id.toString() })
        val allQueuedNames = infos.filter { it.state != androidx.work.WorkInfo.State.SUCCEEDED && it.state != androidx.work.WorkInfo.State.CANCELLED }
            .mapNotNull { info -> info.tags.firstOrNull { it.startsWith("upload_file:") }?.removePrefix("upload_file:") }.toSet()
        val cancelledNames = infos.filter { info -> cancelPrefs.getBoolean(info.id.toString(), false) && (info.tags.any { it == "upload_target:$target" } || info.tags.none { it.startsWith("upload_target:") }) }
            .mapNotNull { info -> info.tags.firstOrNull { it.startsWith("upload_file:") }?.removePrefix("upload_file:") }.toSet()
        val untrackedPending = pendingFiles.filter { it.name !in allQueuedNames && it.name !in cancelledNames }
        if (visibleInfos.isEmpty() && untrackedPending.isEmpty()) {
            list.addView(label("No videos in queue", 13f).apply { setTextColor(Color.DKGRAY); setPadding(dp(4), dp(14), dp(4), dp(14)) })
            return
        }
        visibleInfos.forEach { info ->
            val name = info.tags.firstOrNull { it.startsWith("upload_file:") }?.removePrefix("upload_file:") ?: "Video file"
            val file = pendingFiles.firstOrNull { it.name == name }
            val percent = info.progress.getInt("progress", 0).coerceIn(0, 100)
            val running = info.state == androidx.work.WorkInfo.State.RUNNING
            val paused = pausePrefs.getBoolean(name, false)
            val shownPercent = if (running) percent else 0
            val failure = getSharedPreferences("upload_errors", MODE_PRIVATE).getString(name, null)
            // Keep queue rows clean: show actual file size and capture date/time,
            // not a misleading "waiting to download / tap to retry" instruction.
            val displayPercent = if (running) shownPercent else 0
            addVideoCard(
                list, name, videoMeta(file), displayPercent, fileSizeLabel(file), null, paused
            ) { toggleUploadPause(name, target) }
        }
        untrackedPending.forEach { file ->
            addVideoCard(list, file.name, videoMeta(file), 0, fileSizeLabel(file), null, pausePrefs.getBoolean(file.name, false)) {
                toggleUploadPause(file.name, target)
            }
        }
    }

    private var driveSkeleton: ShimmerSkeletonView? = null

    private fun loadDriveVideos() {
        val list = uploadQueueContainer ?: return
        driveSkeleton?.stopShimmer()
        list.removeAllViews()
        list.gravity = Gravity.TOP
        val availableSkeletonHeight = dp(((resources.displayMetrics.heightPixels / resources.displayMetrics.density) * 0.78f).toInt() - 170).coerceAtLeast(dp(420))
        list.minimumHeight = availableSkeletonHeight

        val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)?.email
        if (account == null) {
            list.minimumHeight = dp(420)
            list.addView(label("Google Drive is not connected.", 12f).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(170, 55, 45))
            }, LinearLayout.LayoutParams(-1, dp(420)))
            return
        }

        val skeleton = ShimmerSkeletonView(this)
        driveSkeleton = skeleton
        list.addView(skeleton, LinearLayout.LayoutParams(-1, availableSkeletonHeight))

        Thread {
            try {
                val files = DriveUploader.listUploadedFiles(this, account)
                runOnUiThread {
                    if (!uploadQueueDialogIsShowing() || uploadQueueSection != "drive" || uploadQueueModeQueue) {
                        skeleton.stopShimmer()
                        return@runOnUiThread
                    }
                    skeleton.stopShimmer()
                    if (driveSkeleton === skeleton) driveSkeleton = null
                    list.removeAllViews()
                    list.gravity = Gravity.TOP
                    list.minimumHeight = 0
                    if (files.isEmpty()) list.addView(label("No videos found in Drive", 12f).apply {
                        setTextColor(Color.GRAY)
                        setPadding(dp(4), dp(12), dp(4), dp(12))
                    })
                    else files.forEachIndexed { index, file ->
                        val date = file.modifiedTime?.let {
                            try { java.text.SimpleDateFormat("dd MMM yyyy • hh:mm a", java.util.Locale.getDefault()).format(java.util.Date.from(java.time.Instant.parse(it))) }
                            catch (_: Exception) { "Date unavailable" }
                        } ?: "Date unavailable"
                        val size = file.size?.toLongOrNull()?.let { android.text.format.Formatter.formatShortFileSize(this, it) } ?: "Size unavailable"
                        addDriveVideoRow(list, file.name, "$date   •   $size", index == files.lastIndex, file.durationMillis?.let { formatVideoDuration(it) } ?: "") { playDriveVideo(file.id, file.name) }
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    skeleton.stopShimmer()
                    if (driveSkeleton === skeleton) driveSkeleton = null
                    if (uploadQueueDialogIsShowing() && uploadQueueSection == "drive" && !uploadQueueModeQueue) {
                        list.removeAllViews()
                        list.gravity = Gravity.TOP
                        list.minimumHeight = 0
                        list.addView(label("Could not load Drive videos. Check connection or permission.", 12f).apply {
                            setTextColor(Color.rgb(170, 55, 45))
                            setPadding(dp(4), dp(12), 0, dp(12))
                        })
                    }
                }
            }
        }.start()
    }

    private fun loadGitHubLibrary() {
        val list = uploadQueueContainer ?: return
        list.removeAllViews()
        list.gravity = Gravity.TOP
        list.addView(label("Loading shared GitHub videos…", 12f).apply { setTextColor(Color.DKGRAY); setPadding(dp(4), dp(12), 0, dp(12)) })
        Thread {
            try {
                val conn = (java.net.URL("https://api.github.com/repos/milkscaleapp/camera/releases/tags/camera-videos").openConnection() as java.net.HttpURLConnection)
                conn.connectTimeout = 20000; conn.readTimeout = 30000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "Camera-Android-App")
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (code !in 200..299) throw java.io.IOException("GitHub API HTTP $code")
                val assets = org.json.JSONObject(body).optJSONArray("assets") ?: org.json.JSONArray()
                runOnUiThread {
                    if (!uploadQueueDialogIsShowing() || uploadQueueSection != "github" || uploadQueueModeQueue) return@runOnUiThread
                    list.removeAllViews()
                    var count = 0
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name")
                        val download = asset.optString("browser_download_url")
                        if (!name.matches(Regex("(?i).+\\.(mp4|m4v|mov|webm)")) || !download.startsWith("https://")) continue
                        count++
                        val size = android.text.format.Formatter.formatShortFileSize(this, asset.optLong("size"))
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, dp(10), 0, dp(10)); isClickable = true; isFocusable = true
                            setOnClickListener { playVideoSource(Uri.parse(download), name) }
                        }
                        val videoIcon = VideoFileIcon(this)
                        row.addView(videoIcon, LinearLayout.LayoutParams(dp(32), dp(38)))
                        row.addView(label("$name\\n$size", 12f).apply { setTextColor(Color.rgb(28,31,36)); setPadding(dp(9),0,0,0) }, LinearLayout.LayoutParams(0,-2,1f))
                        Thread {
                            val durationText = try {
                                val retriever = android.media.MediaMetadataRetriever()
                                try { retriever.setDataSource(download, emptyMap()); retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { formatVideoDuration(it) } }
                                finally { retriever.release() }
                            } catch (_: Exception) { null }
                            if (durationText != null) runOnUiThread { if (videoIcon.parent === row) videoIcon.setDurationText(durationText) }
                        }.start()
                        row.addView(action("▶") { playVideoSource(Uri.parse(download), name) })
                        list.addView(row)
                        list.addView(android.view.View(this).apply { setBackgroundColor(Color.rgb(225,228,232)) }, LinearLayout.LayoutParams(-1, dp(1)))
                    }
                    if (count == 0) list.addView(label("Shared library is empty. Videos appear after upload.", 12f).apply { setTextColor(Color.GRAY); setPadding(dp(4), dp(12), 0, dp(12)) })
                }
            } catch (e: Exception) {
                runOnUiThread { if (uploadQueueDialogIsShowing() && uploadQueueSection == "github" && !uploadQueueModeQueue) {
                    list.removeAllViews()
                    list.addView(label("Could not load GitHub library: " + e.message, 12f).apply { setTextColor(Color.rgb(170,55,45)); setPadding(dp(4),dp(12),0,dp(12)) })
                } }
            }
        }.start()
    }

    private fun durationForFile(file: File?): String {
        if (file == null || !file.isFile) return ""
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.let { formatVideoDuration(it) }.orEmpty()
            } finally { retriever.release() }
        } catch (_: Exception) { "" }
    }

    private fun formatVideoDuration(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
        return "%d:%02d".format(totalSeconds / 60L, totalSeconds % 60L)
    }

    private fun loadPhoneDocuments() {
        val list=uploadQueueContainer ?: return
        list.removeAllViews()
        val permission=if(Build.VERSION.SDK_INT>=33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
        if(ContextCompat.checkSelfPermission(this,permission)!=PackageManager.PERMISSION_GRANTED) {
            list.addView(label("Allow video access to view videos in the Documents folder.",13f).apply { setTextColor(Color.DKGRAY); setPadding(dp(8),dp(14),dp(8),dp(14)) })
            list.addView(action("Allow video access") { requestPermissions(arrayOf(permission),704) })
            return
        }
        val rows=mutableListOf<Triple<Uri,String,String>>()
        val durations = mutableMapOf<Uri, String>()
        try {
            // Refresh MediaStore on every open and ignore stale records for deleted files.
            val dataColumn = MediaStore.Video.Media.DATA
            val projection=arrayOf(MediaStore.Video.Media._ID,MediaStore.Video.Media.DISPLAY_NAME,MediaStore.Video.Media.SIZE,MediaStore.Video.Media.DATE_MODIFIED,MediaStore.Video.Media.DURATION,dataColumn)
            val selection=MediaStore.Video.Media.RELATIVE_PATH + " LIKE ?"
            contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,projection,selection,arrayOf("Documents/%"),MediaStore.Video.Media.DATE_MODIFIED + " DESC")?.use { cursor ->
                val idCol=cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID); val nameCol=cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol=cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE); val dateCol=cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED)
                val pathCol=cursor.getColumnIndexOrThrow(dataColumn); val durationCol=cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                while(cursor.moveToNext()) {
                    val path=cursor.getString(pathCol)
                    if (path.isNullOrBlank() || !File(path).isFile) continue
                    val id=cursor.getLong(idCol); val name=cursor.getString(nameCol) ?: "Video"
                    val size=android.text.format.Formatter.formatShortFileSize(this,cursor.getLong(sizeCol))
                    val date=java.text.SimpleDateFormat("dd MMM yyyy • hh:mm a",java.util.Locale.getDefault()).format(java.util.Date(cursor.getLong(dateCol)*1000L))
                    val uri = android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,id)
                    durations[uri] = formatVideoDuration(cursor.getLong(durationCol))
                    rows.add(Triple(uri,name,"$date • $size"))
                }
            }
        } catch(e:Exception) { list.addView(label("Could not read the Documents folder: " + e.message,12f).apply { setTextColor(Color.RED) }); return }
        if(rows.isEmpty()) { list.addView(label("No videos found in the Documents folder.",13f).apply { setTextColor(Color.GRAY); setPadding(dp(6),dp(16),dp(6),dp(16)) }); return }
        rows.forEachIndexed { index,row -> addDriveVideoRow(list,row.second,row.third,index==rows.lastIndex,durations[row.first] ?: "") { playVideoSource(row.first,row.second) } }
    }

    private fun renderPhoneQueue(list: LinearLayout) {
        list.removeAllViews()
        list.gravity = Gravity.CENTER
        list.addView(label("No video in queue", 14f).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            setPadding(dp(6), dp(14), dp(6), dp(14))
        }, LinearLayout.LayoutParams(-1, -2))
    }
    private fun playDriveVideo(fileId: String, name: String) {
        val account = GoogleSignIn.getLastSignedInAccount(this@MainActivity)?.email ?: return
        Toast.makeText(this, "Opening $name…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val token = GoogleAuthUtil.getToken(this, Account(account, "com.google"), "oauth2:https://www.googleapis.com/auth/drive.file")
                val conn = (java.net.URL("https://www.googleapis.com/drive/v3/files/$fileId?alt=media").openConnection() as java.net.HttpURLConnection)
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 30000; conn.readTimeout = 120000
                if (conn.responseCode !in 200..299) throw java.io.IOException("Drive download HTTP " + conn.responseCode)
                val target = File(cacheDir, "drive_" + fileId + ".mp4")
                conn.inputStream.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                conn.disconnect()
                runOnUiThread { playVideoSource(Uri.fromFile(target), name) }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Drive video could not open: " + e.message, Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun playVideoSource(uri: Uri, title: String) {
        val playerDialog = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val playerView = layoutInflater.inflate(R.layout.video_player, null) as androidx.media3.ui.PlayerView
        playerView.setBackgroundColor(Color.BLACK)
        playerView.useController = true
        playerView.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(this).build()
        playerView.player = player
        playerDialog.setContentView(playerView)
        playerDialog.setOnDismissListener {
            playerView.player = null
            player.release()
        }
        playerDialog.show()
        playerDialog.window?.setLayout(-1, -1)
        player.setMediaItem(androidx.media3.common.MediaItem.fromUri(uri))
        player.prepare()
        player.playWhenReady = true
    }

    private fun stopRecording() { continueAfterSegment = false; handler.removeCallbacks(autoStop); recording?.stop(); status.text = "" }

    // Finalize the current short clip when the user leaves the app or presses Back.
    // WorkManager keeps the upload queued after this Activity is gone.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 704 && uploadQueueDialogIsShowing() && uploadQueueSection == "phone" && !uploadQueueModeQueue) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) loadPhoneDocuments()
            else Toast.makeText(this, "Video access permission was not granted.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (uploadQueueDialogIsShowing() && uploadQueueSection == "phone" && !uploadQueueModeQueue) {
            loadPhoneDocuments()
        }
    }

    override fun onStop() {
        appLeaving = true
        if (recording != null) {
            continueAfterSegment = false
            switchPending = false
            handler.removeCallbacks(autoStop)
            handler.removeCallbacks(clock)
            recording?.stop()
        }
        super.onStop()
    }

    override fun onDestroy() {
        try { connectivityManager?.unregisterNetworkCallback(internetNetworkCallback) } catch (_: Exception) { }
        handler.removeCallbacksAndMessages(null)
        if (recording != null) {
            continueAfterSegment = false
            recording?.stop()
        }
        try { media3Effect?.close() } catch (_: Exception) { }
        try { faceDetector.close() } catch (_: Exception) { }
        faceAnalysisExecutor.shutdown()
        media3Effect = null
        super.onDestroy()
    }
    // A folded-corner video file symbol with a clear white play mark.
    private inner class VideoFileIcon(context: android.content.Context, private val paused: Boolean = false, duration: String = "") : android.view.View(context) {
        private val paper = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val durationPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private var durationText: String = duration
        private val play = android.graphics.Path()
        fun setDurationText(value: String) { durationText = value; invalidate() }
        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            paper.shader = if (paused) null else android.graphics.LinearGradient(0f, 0f, w, h,
                Color.rgb(205, 174, 255), Color.rgb(139, 82, 225), android.graphics.Shader.TileMode.CLAMP)
            if (paused) paper.color = Color.rgb(205, 209, 216)
            canvas.drawRoundRect(0f, 0f, w, h, dp(9).toFloat(), dp(9).toFloat(), paper)
            paper.shader = null
            paper.color = Color.WHITE
            play.reset()
            play.moveTo(w * 0.39f, h * 0.34f)
            play.lineTo(w * 0.39f, h * 0.66f)
            play.lineTo(w * 0.70f, h * 0.50f)
            play.close()
            canvas.drawPath(play, paper)
            if (durationText.isNotBlank()) {
                durationPaint.textSize = dp(7).toFloat()
                durationPaint.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                durationPaint.textAlign = android.graphics.Paint.Align.CENTER
                val textWidth = durationPaint.measureText(durationText)
                val badgeWidth = (textWidth + dp(5)).coerceAtMost(w - dp(2))
                val badgeHeight = dp(9).toFloat()
                val left = (w - badgeWidth) / 2f
                val top = h - badgeHeight - dp(1)
                durationPaint.color = Color.argb(150, 255, 255, 255)
                canvas.drawRoundRect(left, top, left + badgeWidth, top + badgeHeight, dp(2).toFloat(), dp(2).toFloat(), durationPaint)
                durationPaint.color = Color.rgb(35, 38, 44)
                canvas.drawText(durationText, w / 2f, top + badgeHeight - dp(2), durationPaint)
            }
        }
    }

    // Shimmering file-row placeholders remain visible until the Drive response arrives.
    private inner class ShimmerSkeletonView(context: android.content.Context) : android.view.View(context) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private var shimmerX = -dp(260).toFloat()
        private var animator: android.animation.ValueAnimator? = null
        init {
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            startShimmer()
        }
        private fun startShimmer() {
            animator?.cancel()
            animator = android.animation.ValueAnimator.ofFloat(-dp(300).toFloat(), dp(520).toFloat()).apply {
                duration = 1250L
                repeatCount = android.animation.ValueAnimator.INFINITE
                addUpdateListener {
                    shimmerX = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
        fun stopShimmer() {
            animator?.cancel()
            animator = null
        }
        override fun onDetachedFromWindow() {
            stopShimmer()
            super.onDetachedFromWindow()
        }
        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val base = Color.rgb(232, 234, 239)
            val highlight = Color.rgb(249, 250, 252)
            paint.shader = android.graphics.LinearGradient(
                shimmerX, 0f, shimmerX + dp(180), dp(120).toFloat(),
                intArrayOf(base, highlight, base),
                floatArrayOf(0f, 0.5f, 1f),
                android.graphics.Shader.TileMode.CLAMP
            )
            val rowHeight = dp(58).toFloat()
            val icon = dp(32).toFloat()
            val left = dp(4).toFloat()
            // Fill the entire visible Drive window with as many placeholder rows as fit.
            val rowCount = kotlin.math.ceil((height - dp(8)).coerceAtLeast(0).toFloat() / rowHeight).toInt().coerceAtLeast(1)
            for (i in 0 until rowCount) {
                val top = dp(10).toFloat() + i * rowHeight
                canvas.drawRoundRect(left, top, left + icon, top + dp(38), dp(6).toFloat(), dp(6).toFloat(), paint)
                val textLeft = left + icon + dp(12)
                val textWidth = (width - dp(18).toFloat() - textLeft).coerceAtLeast(dp(20).toFloat())
                // Short first line and a slightly longer second line, like a compact file title skeleton.
                canvas.drawRoundRect(textLeft, top + dp(10), textLeft + textWidth * 0.40f, top + dp(23), dp(5).toFloat(), dp(5).toFloat(), paint)
                canvas.drawRoundRect(textLeft, top + dp(34), textLeft + textWidth * 0.50f, top + dp(44), dp(5).toFloat(), dp(5).toFloat(), paint)
                if (i < rowCount - 1) {
                    paint.shader = null
                    paint.color = Color.rgb(238, 240, 243)
                    canvas.drawRect(left, top + rowHeight - dp(2), width - left, top + rowHeight - dp(1), paint)
                    paint.shader = android.graphics.LinearGradient(
                        shimmerX, 0f, shimmerX + dp(180), dp(120).toFloat(),
                        intArrayOf(base, highlight, base),
                        floatArrayOf(0f, 0.5f, 1f),
                        android.graphics.Shader.TileMode.CLAMP
                    )
                }
            }
            paint.shader = null
        }
    }

}
