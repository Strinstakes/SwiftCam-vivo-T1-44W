package com.swiftcam.vivo

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.swiftcam.vivo.camera.Camera2Controller
import com.swiftcam.vivo.camera.CameraControllerListener
import com.swiftcam.vivo.camera.CameraProfile
import com.swiftcam.vivo.camera.DeviceProfiler
import com.swiftcam.vivo.data.CameraPrefs
import com.swiftcam.vivo.data.CaptureMode
import com.swiftcam.vivo.data.FlashState
import com.swiftcam.vivo.data.GalleryAppOption
import com.swiftcam.vivo.data.ShutterMode
import com.swiftcam.vivo.data.VolumeKeyAction
import com.swiftcam.vivo.databinding.ActivityMainBinding
import com.swiftcam.vivo.storage.MediaStorage
import com.swiftcam.vivo.ui.AspectSurfaceView
import com.swiftcam.vivo.ui.SettingsChangeCallbacks
import com.swiftcam.vivo.ui.SettingsSheetBuilder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

class MainCameraActivity : Activity(), CameraControllerListener, SettingsChangeCallbacks {

    companion object {
        private const val REQ_PERMISSIONS = 1001
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: CameraPrefs
    private lateinit var profiler: DeviceProfiler
    private lateinit var controller: Camera2Controller
    private lateinit var activePreviewSurfaceView: AspectSurfaceView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val uiBgExecutor = Executors.newSingleThreadExecutor()

    private var currentCameraId: String = "0"
    private var currentMode: CaptureMode = CaptureMode.PHOTO
    private var activeSurfaceCallback: SurfaceHolder.Callback? = null
    private var surfaceReady: Surface? = null
    private var lastFixedSize: Size? = null
    private var lastAspectRatioPair: Pair<Int, Int>? = null
    private var confirmedSurfaceSize: Size? = null
    private var pendingSurfaceTarget: Size? = null
    private var pendingSurfaceGeneration: Int = 0
    private var latestSessionGeneration: Int = 0
    private var dispatchedSurfaceGeneration: Int = -1
    private var dispatchedSurface: Surface? = null

    private var latestMediaUri: Uri? = null
    private var latestMediaIsVideo: Boolean = false
    private var latestMediaVersion: Int = 0

    @Volatile private var cachedAutoImagePkg: String? = null
    @Volatile private var cachedAutoVideoPkg: String? = null
    private var lastGalleryTapElapsedMs: Long = 0L
    private var hasPausedOnce: Boolean = false

    // Lazy settings overlay views (inflated only when user taps Settings)
    private var settingsOverlay: View? = null
    private var settingsListContainer: LinearLayout? = null
    private var settingsBuilder: SettingsSheetBuilder? = null
    private var cachedTopInset = 0
    private var cachedBottomInset = 0
    private var backCallbackRegistered = false
    private val backInvokedCallbackApi33: Any? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OnBackInvokedCallback {
                hideSettingsOverlay()
            }
        } else {
            null
        }

    // Sensors (orientation for EXIF/UI icons, gravity sensor active ONLY when horizon level is enabled)
    private var orientationListener: OrientationEventListener? = null
    private var currentUiRotationDeg = 0f
    private var sensorManager: SensorManager? = null
    private var gravitySensor: Sensor? = null
    private var sensorListenerRegistered = false

    // Video timer tracking
    private var recStartElapsedMs = 0L
    private var recAccumulatedMs = 0L
    private var recPausedFlag = false
    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!controller.isRecording()) return
            val elapsedMs = if (recPausedFlag) {
                recAccumulatedMs
            } else {
                recAccumulatedMs + (SystemClock.elapsedRealtime() - recStartElapsedMs)
            }
            val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            val prefix = if (recPausedFlag) "❚❚ " else "● "
            binding.txtRecTimer.text = String.format(Locale.US, "%s%02d:%02d", prefix, mins, secs)
            mainHandler.postDelayed(this, 250L)
        }
    }

    private val toastHideRunnable = Runnable {
        binding.txtStatusToast.visibility = View.GONE
    }

    private val veilTimeoutRunnable = Runnable {
        hideTransitionVeil(immediate = true)
    }

    // Gesture detectors
    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: GestureDetector
    private var evDragStartY = 0f
    private var evDragStartIndex = 0
    private var isDraggingEv = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        activePreviewSurfaceView = binding.previewSurface

        WindowInsetsControllerCompat(window, binding.rootContainer).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        prefs = CameraPrefs(this)
        profiler = DeviceProfiler(this)
        controller = Camera2Controller(this, prefs, profiler, this)

        currentCameraId = profiler.getPrimaryBack()?.id
            ?: profiler.profiles.firstOrNull()?.id
            ?: "0"
        currentMode = if (intent?.action == MediaStore.INTENT_ACTION_VIDEO_CAMERA) {
            CaptureMode.VIDEO
        } else {
            CaptureMode.PHOTO
        }

        applyWindowInsets()
        setupSurfaceCallback()
        setupButtonsAndControls()
        setupTouchGestures()
        setupOrientationListener()
        syncAllUiFromState()
        refreshLatestMediaThumbnailAsync()
        refreshGalleryTargetCacheAsync()

        if (!hasCameraPermission()) {
            showPermissionOverlay()
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_PERMISSIONS
            )
        } else if (prefs.recordAudio && !hasAudioPermission()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_PERMISSIONS)
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        updateHorizonSensorSubscription()
        if (hasCameraPermission()) {
            binding.permissionOverlay.visibility = View.GONE
            if (currentMode == CaptureMode.VIDEO && prefs.recordAudio && !hasAudioPermission()) {
                prefs.recordAudio = false
                showStatusToast("Mic permission off — muted video")
            }
            controller.start(currentCameraId, currentMode)
            syncAllUiFromState()
            if (hasPausedOnce) {
                refreshLatestMediaThumbnailAsync()
            }
        } else {
            showPermissionOverlay()
        }
    }

    override fun onPause() {
        super.onPause()
        hasPausedOnce = true
        mainHandler.removeCallbacks(recTimerRunnable)
        mainHandler.removeCallbacks(veilTimeoutRunnable)
        stopHorizonSensor()
        orientationListener?.disable()
        controller.pause()
        surfaceReady = null
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterSettingsBackCallback()
        mainHandler.removeCallbacksAndMessages(null)
        controller.destroy()
        uiBgExecutor.shutdown()
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun showPermissionOverlay() {
        binding.permissionOverlay.visibility = View.VISIBLE
    }

    private fun isProModeActive(): Boolean =
        if (currentMode == CaptureMode.VIDEO) prefs.videoProMode else prefs.shutterMode == ShutterMode.PRO

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (hasCameraPermission()) {
                binding.permissionOverlay.visibility = View.GONE
                if (prefs.recordAudio && !hasAudioPermission()) {
                    prefs.recordAudio = false
                    showStatusToast("Mic denied — video audio disabled")
                }
                controller.start(currentCameraId, currentMode)
                syncAllUiFromState()
            } else {
                showPermissionOverlay()
            }
        }
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            cachedTopInset = bars.top
            cachedBottomInset = bars.bottom

            val dp8 = dp(8)
            val dp14 = dp(14)
            binding.topBar.setPadding(dp14, bars.top + dp8, dp14, dp(6))
            (binding.topStatusRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.topMargin = bars.top + dp(56)
                binding.topStatusRow.layoutParams = lp
            }
            binding.bottomDock.setPadding(0, dp(8), 0, bars.bottom + dp(14))

            settingsOverlay?.let { overlay ->
                val inner = (overlay as? ViewGroup)?.getChildAt(0)
                inner?.setPadding(dp(16), bars.top + dp(10), dp(16), bars.bottom + dp(16))
            }
            insets
        }
    }

    private fun setupSurfaceCallback() {
        attachSurfaceCallback(activePreviewSurfaceView)
    }

    private fun dispatchSurfaceReadyOnce(surface: Surface, width: Int, height: Int, generation: Int) {
        if (!surface.isValid) return
        if (dispatchedSurfaceGeneration == generation && dispatchedSurface === surface) return
        dispatchedSurfaceGeneration = generation
        dispatchedSurface = surface
        controller.onPreviewSurfaceReady(surface, width, height, generation)
    }

    private fun attachSurfaceCallback(surfaceView: AspectSurfaceView) {
        surfaceView.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            if (v === activePreviewSurfaceView) {
                binding.focusOverlay.setPreviewBounds(left, top, right, bottom)
            }
        }
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (surfaceView !== activePreviewSurfaceView) return
                val s = holder.surface
                if (s != null && s.isValid) {
                    surfaceReady = s
                    val frame = holder.surfaceFrame
                    val target = pendingSurfaceTarget
                    if (target != null && frame.width() == target.width && frame.height() == target.height) {
                        confirmedSurfaceSize = target
                        binding.focusOverlay.setPreviewBounds(
                            surfaceView.left,
                            surfaceView.top,
                            surfaceView.right,
                            surfaceView.bottom
                        )
                        dispatchSurfaceReadyOnce(s, target.width, target.height, pendingSurfaceGeneration)
                    }
                }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int
            ) {
                if (surfaceView !== activePreviewSurfaceView) return
                val s = holder.surface
                if (s != null && s.isValid) {
                    surfaceReady = s
                    confirmedSurfaceSize = Size(width, height)
                    binding.focusOverlay.setPreviewBounds(
                        surfaceView.left,
                        surfaceView.top,
                        surfaceView.right,
                        surfaceView.bottom
                    )
                    val target = pendingSurfaceTarget
                    if (target != null && target.width == width && target.height == height) {
                        dispatchSurfaceReadyOnce(s, width, height, pendingSurfaceGeneration)
                    }
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (surfaceView === activePreviewSurfaceView) {
                    surfaceReady = null
                    confirmedSurfaceSize = null
                    if (dispatchedSurface === holder.surface) {
                        dispatchedSurface = null
                    }
                }
            }
        }
        activeSurfaceCallback = callback
        surfaceView.holder.addCallback(callback)
    }

    private fun setupButtonsAndControls() {
        binding.btnGrantPermission.setOnClickListener {
            if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                requestPermissions(
                    arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                    REQ_PERMISSIONS
                )
            } else {
                val neverAskedBefore = !getPreferences(MODE_PRIVATE).getBoolean("asked_cam", false)
                if (neverAskedBefore) {
                    getPreferences(MODE_PRIVATE).edit().putBoolean("asked_cam", true).apply()
                    requestPermissions(
                        arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                        REQ_PERMISSIONS
                    )
                } else {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                    startActivity(intent)
                }
            }
        }

        binding.btnClose.setOnClickListener {
            finish()
        }

        binding.btnFlash.setOnClickListener {
            val next = if (currentMode == CaptureMode.VIDEO) {
                if (controller.flashState == FlashState.TORCH) FlashState.OFF else FlashState.TORCH
            } else {
                when (controller.flashState) {
                    FlashState.OFF -> FlashState.AUTO
                    FlashState.AUTO -> FlashState.ON
                    FlashState.ON -> FlashState.TORCH
                    FlashState.TORCH -> FlashState.OFF
                }
            }
            controller.flashState = next
            controller.applyPreviewSettingsNow()
            updateFlashIcon()
            showStatusToast("Flash: ${next.name}")
        }

        binding.btnShutterMode.setOnClickListener {
            if (currentMode == CaptureMode.VIDEO) {
                // Video only offers AUTO vs PRO (FAST still solver is not used for video)
                val nextPro = !prefs.videoProMode
                prefs.videoProMode = nextPro
                if (!nextPro) {
                    controller.proShutterNs = null
                    controller.proIso = null
                    controller.manualFocusNormalized = null
                } else {
                    clampVideoProShutterIfNeeded()
                }
                controller.applyPreviewSettingsNow()
                updateShutterModeUi()
                showStatusToast(if (nextPro) "Video Pro Manual" else "Video Auto")
            } else {
                val next = when (prefs.shutterMode) {
                    ShutterMode.AUTO -> ShutterMode.FAST
                    ShutterMode.FAST -> ShutterMode.PRO
                    ShutterMode.PRO -> ShutterMode.AUTO
                }
                prefs.shutterMode = next
                if (next != ShutterMode.PRO) {
                    controller.proShutterNs = null
                    controller.proIso = null
                    controller.manualFocusNormalized = null
                }
                controller.applyPreviewSettingsNow()
                controller.ensurePhotoSessionMatchesMode()
                updateShutterModeUi()
                updateHdrBadgeVisibility()
                val msg = when (next) {
                    ShutterMode.AUTO -> "Auto Mode"
                    ShutterMode.FAST -> "Fast Action (<= ${exposureText(prefs.fastShutterCeilingNs)})"
                    ShutterMode.PRO -> "Pro Manual"
                }
                showStatusToast(msg)
            }
        }

        binding.badgeHdr.setOnClickListener {
            openSettingsOverlay()
        }

        binding.btnSettings.setOnClickListener {
            if (controller.isRecording()) {
                showStatusToast("Stop recording first")
            } else {
                openSettingsOverlay()
            }
        }

        binding.btnZoom1x.setOnClickListener { setZoomStep(1.0f) }
        binding.btnZoom2x.setOnClickListener { setZoomStep(2.0f) }
        binding.btnZoom3x.setOnClickListener { setZoomStep(3.0f) }

        binding.tabPhoto.setOnClickListener {
            switchMode(CaptureMode.PHOTO)
        }

        binding.tabVideo.setOnClickListener {
            switchMode(CaptureMode.VIDEO)
        }

        binding.btnShutterContainer.setOnClickListener {
            animateShutterPress()
            if (currentMode == CaptureMode.PHOTO) {
                controller.capturePhoto()
            } else {
                if (controller.isRecording()) {
                    controller.stopVideoRecording()
                } else {
                    if (prefs.recordAudio && !hasAudioPermission()) {
                        prefs.recordAudio = false
                        controller.reconfigureForSettingsChange()
                        showStatusToast("Mic permission missing — muted video")
                    }
                    controller.startVideoRecording()
                }
            }
        }

        binding.btnFlipCamera.setOnClickListener {
            if (controller.isRecording()) return@setOnClickListener
            val cams = profiler.getSelectableCameras(prefs.showExtraLenses)
            if (cams.size <= 1) return@setOnClickListener
            val idx = cams.indexOfFirst { it.id == currentCameraId }
            val next = cams[(idx + 1) % cams.size]
            currentCameraId = next.id
            controller.flashState = FlashState.OFF
            controller.zoomRatio = 1.0f
            controller.evIndex = 0
            controller.proShutterNs = null
            controller.proIso = null
            controller.manualFocusNormalized = null
            showTransitionVeil()
            binding.focusOverlay.clearFocusIndicator()
            controller.switchCameraOrMode(currentCameraId, currentMode)
            syncAllUiFromState()
            showStatusToast("${next.label} Camera")
        }

        binding.btnPauseResume.setOnClickListener {
            val pausedNow = controller.togglePauseResumeVideo()
            recPausedFlag = pausedNow
            if (pausedNow) {
                recAccumulatedMs += (SystemClock.elapsedRealtime() - recStartElapsedMs)
                binding.btnPauseResume.setImageResource(R.drawable.ic_play)
                showStatusToast("Paused")
            } else {
                recStartElapsedMs = SystemClock.elapsedRealtime()
                binding.btnPauseResume.setImageResource(R.drawable.ic_pause)
                showStatusToast("Resumed")
            }
        }

        binding.btnVideoSnapshot.setOnClickListener {
            controller.captureVideoSnapshot()
        }

        binding.btnThumbnail.setOnClickListener {
            val uri = latestMediaUri ?: return@setOnClickListener
            val now = SystemClock.elapsedRealtime()
            if (now - lastGalleryTapElapsedMs < 400L) return@setOnClickListener
            lastGalleryTapElapsedMs = now
            animateThumbnailPress()
            openMediaInGallery(uri, latestMediaIsVideo)
        }

        binding.btnMfToggle.setOnClickListener {
            val profile = controller.getActiveProfile() ?: return@setOnClickListener
            if (profile.isFixedFocus || profile.minFocusDistance <= 0f) return@setOnClickListener
            if (controller.manualFocusNormalized == null) {
                val frac = binding.seekManualFocus.progress / 100f
                controller.manualFocusNormalized = frac
                binding.seekManualFocus.isEnabled = true
                binding.btnMfToggle.text = "MF"
                binding.btnMfToggle.setTextColor(Color.BLACK)
                binding.btnMfToggle.background = makeAmberPillDrawable()
            } else {
                controller.manualFocusNormalized = null
                binding.seekManualFocus.isEnabled = false
                binding.btnMfToggle.text = "AF"
                binding.btnMfToggle.setTextColor(getColor(R.color.accent_amber))
                binding.btnMfToggle.setBackgroundResource(R.drawable.bg_pill)
            }
            controller.applyPreviewSettingsNow()
        }

        binding.seekManualFocus.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                controller.manualFocusNormalized = (progress / 100f).coerceIn(0f, 1f)
                binding.btnMfToggle.text = "MF"
                binding.btnMfToggle.setTextColor(Color.BLACK)
                binding.btnMfToggle.background = makeAmberPillDrawable()
                binding.seekManualFocus.isEnabled = true
                controller.applyPreviewSettingsNow()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun refreshGalleryTargetCacheAsync() {
        uiBgExecutor.execute {
            cachedAutoImagePkg = resolveDefaultOrPreferredGalleryPkg(isVideo = false)
            cachedAutoVideoPkg = resolveDefaultOrPreferredGalleryPkg(isVideo = true)
        }
    }

    private fun resolveDefaultOrPreferredGalleryPkg(isVideo: Boolean): String? {
        val exactMime = if (isVideo) "video/mp4" else "image/jpeg"
        val sampleUri = ContentUris.withAppendedId(
            if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            1L
        )
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndTypeAndNormalize(sampleUri, exactMime)
        }
        resolveConcretePackage(viewIntent)?.let { return it }

        val reviewIntent = Intent(MediaStore.ACTION_REVIEW).apply {
            setDataAndTypeAndNormalize(sampleUri, exactMime)
        }
        resolveConcretePackage(reviewIntent)?.let { return it }

        val candidates = listOfNotNull(
            GalleryAppOption.GOOGLE_PHOTOS.packageName,
            GalleryAppOption.VIVO_GALLERY.packageName,
            "com.android.gallery3d"
        )
        for (pkg in candidates) {
            val direct = Intent(Intent.ACTION_VIEW).apply {
                setDataAndTypeAndNormalize(sampleUri, exactMime)
                setPackage(pkg)
            }
            val match = runCatching {
                @Suppress("DEPRECATION")
                packageManager.resolveActivity(direct, PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrNull()
            if (match != null) return pkg
        }
        return null
    }

    private fun openMediaInGallery(uri: Uri, isVideo: Boolean) {
        val exactMime = if (isVideo) "video/mp4" else "image/jpeg"
        val preferredPkg = prefs.galleryApp.packageName
            ?: if (isVideo) cachedAutoVideoPkg else cachedAutoImagePkg

        // 1. Direct zero-IPC launch to resolved/pinned gallery app
        if (preferredPkg != null) {
            val directIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndTypeAndNormalize(uri, exactMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                setPackage(preferredPkg)
            }
            if (runCatching { startActivity(directIntent) }.isSuccess) {
                return
            }
        }

        // 2. Fallback resolution if cache was empty or package uninstalled
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndTypeAndNormalize(uri, exactMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val viewPkg = resolveConcretePackage(viewIntent)
        if (viewPkg != null && runCatching { startActivity(viewIntent) }.isSuccess) {
            return
        }

        runCatching { startActivity(viewIntent) }
            .onFailure {
                lastGalleryTapElapsedMs = 0L
                showStatusToast("No gallery app found")
            }
    }

    private fun resolveConcretePackage(intent: Intent): String? {
        val resolved = runCatching {
            @Suppress("DEPRECATION")
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull() ?: return null
        val pkg = resolved.activityInfo?.packageName ?: return null
        val isChooser = pkg == "android" ||
            pkg.contains("intentresolver", ignoreCase = true) ||
            pkg.contains("resolver", ignoreCase = true) ||
            pkg.contains("chooser", ignoreCase = true)
        return if (isChooser) null else pkg
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchGestures() {
        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val profile = controller.getActiveProfile() ?: return false
                    val target = (controller.zoomRatio * detector.scaleFactor)
                        .coerceIn(profile.zoomRange.lower, profile.zoomRange.upper)
                    if (abs(target - controller.zoomRatio) > 0.01f) {
                        controller.zoomRatio = target
                        controller.applyPreviewSettingsNow()
                        updateZoomButtonsUi()
                    }
                    return true
                }
            }
        )

        gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean {
                    evDragStartY = e.y
                    evDragStartIndex = controller.evIndex
                    isDraggingEv = false
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val (nx, ny) = binding.focusOverlay.getNormalizedTap(e.x, e.y)
                    controller.triggerTapFocus(nx, ny, lockAeAf = false)
                    binding.focusOverlay.showFocusAt(e.x, e.y, locked = false, evNormalized = computeEvNorm())
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (controller.aeAfLocked) {
                        controller.clearFocusLock()
                        binding.focusOverlay.clearFocusIndicator()
                        showStatusToast("AE/AF Unlocked")
                    } else {
                        val target = if (controller.zoomRatio < 1.5f) 2.0f else 1.0f
                        setZoomStep(target)
                    }
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    val (nx, ny) = binding.focusOverlay.getNormalizedTap(e.x, e.y)
                    controller.triggerTapFocus(nx, ny, lockAeAf = true)
                    binding.focusOverlay.showFocusAt(e.x, e.y, locked = true, evNormalized = computeEvNorm())
                    showStatusToast("AE/AF Locked")
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (scaleDetector.isInProgress) return false
                    if (isProModeActive() && (controller.proShutterNs != null || controller.proIso != null)) {
                        return false
                    }
                    val profile = controller.getActiveProfile() ?: return false
                    val evRange = profile.evRange
                    if (evRange.upper <= evRange.lower) return false
                    val startY = e1?.y ?: evDragStartY
                    val totalDeltaY = startY - e2.y
                    if (!isDraggingEv && abs(totalDeltaY) > dp(16)) {
                        isDraggingEv = true
                    }
                    if (!isDraggingEv) return false

                    val viewH = binding.focusOverlay.height.coerceAtLeast(300)
                    val span = evRange.upper - evRange.lower
                    val deltaSteps = ((totalDeltaY / (viewH * 0.45f)) * span).roundToInt()
                    val newEv = (evDragStartIndex + deltaSteps).coerceIn(evRange.lower, evRange.upper)
                    if (newEv != controller.evIndex) {
                        controller.evIndex = newEv
                        controller.applyPreviewSettingsNow()
                        binding.focusOverlay.updateEvNormalized(computeEvNorm())
                    }
                    return true
                }
            }
        )

        binding.focusOverlay.setOnTouchListener { _, event ->
            val scaled = scaleDetector.onTouchEvent(event)
            val gestured = gestureDetector.onTouchEvent(event)
            scaled || gestured
        }
    }

    private fun setupOrientationListener() {
        sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager
        gravitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                controller.updateDeviceOrientation(orientation)

                val snapped = ((orientation + 45) / 90 * 90) % 360
                val targetUiRot = when (snapped) {
                    90 -> -90f
                    270 -> 90f
                    180 -> 180f
                    else -> 0f
                }
                if (abs(targetUiRot - currentUiRotationDeg) > 1f) {
                    currentUiRotationDeg = targetUiRot
                    rotateHudButtons(targetUiRot)
                }
            }
        }
    }

    private val horizonSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!prefs.levelEnabled) return
            val gx = event.values[0]
            val gy = event.values[1]
            val angleRad = atan2(gx.toDouble(), gy.toDouble())
            val deg = Math.toDegrees(angleRad).toFloat()
            binding.focusOverlay.updateHorizonTilt(deg)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun updateHorizonSensorSubscription() {
        val sm = sensorManager ?: return
        val sensor = gravitySensor ?: return
        if (prefs.levelEnabled && !sensorListenerRegistered) {
            sm.registerListener(horizonSensorListener, sensor, SensorManager.SENSOR_DELAY_UI)
            sensorListenerRegistered = true
        } else if (!prefs.levelEnabled && sensorListenerRegistered) {
            sm.unregisterListener(horizonSensorListener)
            sensorListenerRegistered = false
        }
    }

    private fun stopHorizonSensor() {
        if (sensorListenerRegistered) {
            sensorManager?.unregisterListener(horizonSensorListener)
            sensorListenerRegistered = false
        }
    }

    private fun rotateHudButtons(deg: Float) {
        val views = listOf(
            binding.btnClose,
            binding.btnFlash,
            binding.btnSettings,
            binding.btnFlipCamera,
            binding.btnThumbnail,
            binding.btnPauseResume,
            binding.btnVideoSnapshot
        )
        views.forEach { v ->
            v.animate().rotation(deg).setDuration(180).start()
        }
    }

    private fun switchMode(mode: CaptureMode) {
        if (currentMode == mode) return
        if (controller.isRecording()) {
            showStatusToast("Stop recording first")
            return
        }
        currentMode = mode
        if (!isProModeActive()) {
            controller.proShutterNs = null
            controller.proIso = null
            controller.manualFocusNormalized = null
        } else if (mode == CaptureMode.VIDEO) {
            clampVideoProShutterIfNeeded()
        }
        if (mode == CaptureMode.VIDEO && controller.flashState != FlashState.OFF) {
            controller.flashState = FlashState.TORCH
        }
        if (mode == CaptureMode.VIDEO && prefs.recordAudio && !hasAudioPermission()) {
            prefs.recordAudio = false
            showStatusToast("Mic permission off — muted video")
        }
        showTransitionVeil()
        binding.focusOverlay.clearFocusIndicator()
        controller.switchCameraOrMode(currentCameraId, currentMode)
        syncAllUiFromState()
    }

    private fun clampVideoProShutterIfNeeded() {
        val profile = controller.getActiveProfile() ?: profiler.getById(currentCameraId) ?: return
        val fps = if (prefs.videoFps == 60 && profile.best60FpsRange != null) 60 else 30
        val maxNs = 1_000_000_000L / fps
        val cur = controller.proShutterNs ?: return
        if (cur > maxNs) {
            controller.proShutterNs = maxNs
        }
    }

    private fun setZoomStep(target: Float) {
        val profile = controller.getActiveProfile() ?: return
        controller.zoomRatio = target.coerceIn(profile.zoomRange.lower, profile.zoomRange.upper)
        controller.applyPreviewSettingsNow()
        updateZoomButtonsUi()
    }

    private fun syncAllUiFromState() {
        val profile = controller.getActiveProfile() ?: profiler.getById(currentCameraId)

        val isPhoto = currentMode == CaptureMode.PHOTO
        binding.tabPhoto.setTextColor(
            getColor(if (isPhoto) R.color.accent_amber else R.color.text_secondary)
        )
        binding.tabVideo.setTextColor(
            getColor(if (!isPhoto) R.color.accent_amber else R.color.text_secondary)
        )
        if (!controller.isRecording()) {
            binding.shutterInner.setBackgroundResource(
                if (isPhoto) R.drawable.bg_shutter_photo else R.drawable.bg_shutter_video_idle
            )
        }

        val hasFlash = profile?.hasFlash == true
        binding.btnFlash.visibility = if (hasFlash) View.VISIBLE else View.INVISIBLE
        updateFlashIcon()

        updateShutterModeUi()
        updateHdrBadgeVisibility()
        updateZoomButtonsUi()
        updateOverlayFlags()

        val selectableCount = profiler.getSelectableCameras(prefs.showExtraLenses).size
        binding.btnFlipCamera.visibility = if (selectableCount > 1 && !controller.isRecording()) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun updateFlashIcon() {
        val iconRes = when (controller.flashState) {
            FlashState.OFF -> R.drawable.ic_flash_off
            FlashState.AUTO -> R.drawable.ic_flash_auto
            FlashState.ON -> R.drawable.ic_flash_on
            FlashState.TORCH -> R.drawable.ic_flash_torch
        }
        binding.btnFlash.setImageResource(iconRes)
    }

    private fun updateShutterModeUi() {
        if (currentMode == CaptureMode.VIDEO) {
            if (prefs.videoProMode) {
                binding.btnShutterMode.setText(R.string.shutter_pro)
                binding.btnShutterMode.setTextColor(getColor(R.color.accent_amber))
                val profile = controller.getActiveProfile() ?: profiler.getById(currentCameraId)
                if (profile != null && profile.supportsManualSensor) {
                    binding.proControlPanel.visibility = View.VISIBLE
                    populateProChips(profile)
                } else {
                    binding.proControlPanel.visibility = View.GONE
                }
            } else {
                binding.btnShutterMode.setText(R.string.shutter_auto)
                binding.btnShutterMode.setTextColor(getColor(R.color.text_primary))
                binding.proControlPanel.visibility = View.GONE
            }
            return
        }

        when (prefs.shutterMode) {
            ShutterMode.AUTO -> {
                binding.btnShutterMode.setText(R.string.shutter_auto)
                binding.btnShutterMode.setTextColor(getColor(R.color.text_primary))
                binding.proControlPanel.visibility = View.GONE
            }
            ShutterMode.FAST -> {
                binding.btnShutterMode.setText(R.string.shutter_fast)
                binding.btnShutterMode.setTextColor(getColor(R.color.accent_green))
                binding.proControlPanel.visibility = View.GONE
            }
            ShutterMode.PRO -> {
                binding.btnShutterMode.setText(R.string.shutter_pro)
                binding.btnShutterMode.setTextColor(getColor(R.color.accent_amber))
                val profile = controller.getActiveProfile() ?: profiler.getById(currentCameraId)
                if (profile != null && profile.supportsManualSensor) {
                    binding.proControlPanel.visibility = View.VISIBLE
                    populateProChips(profile)
                } else {
                    binding.proControlPanel.visibility = View.GONE
                }
            }
        }
    }

    private fun populateProChips(profile: CameraProfile) {
        val videoMaxExpNs = if (currentMode == CaptureMode.VIDEO) {
            val fps = if (prefs.videoFps == 60 && profile.best60FpsRange != null) 60 else 30
            1_000_000_000L / fps
        } else {
            Long.MAX_VALUE
        }

        val shutterOptions = listOf(
            null to "AUTO",
            1_000_000L to "1/1000",
            2_000_000L to "1/500",
            4_000_000L to "1/250",
            8_000_000L to "1/125",
            16_666_667L to "1/60",
            33_333_333L to "1/30",
            66_666_667L to "1/15",
            125_000_000L to "1/8",
            250_000_000L to "1/4",
            1_000_000_000L to "1s"
        ).filter { (ns, _) ->
            if (ns == null) true
            else profile.exposureTimeRangeNs?.contains(ns) == true && ns <= videoMaxExpNs
        }

        binding.shutterChipsContainer.removeAllViews()
        shutterOptions.forEach { (ns, label) ->
            val selected = controller.proShutterNs == ns
            binding.shutterChipsContainer.addView(createProChip(label, selected) {
                controller.proShutterNs = ns
                controller.applyPreviewSettingsNow()
                populateProChips(profile)
            })
        }

        val isoOptions = listOf(null, 50, 100, 200, 400, 800, 1600, 3200, 6400).filter { iso ->
            if (iso == null) true
            else profile.isoRange?.contains(iso) == true
        }

        binding.isoChipsContainer.removeAllViews()
        isoOptions.forEach { iso ->
            val selected = controller.proIso == iso
            binding.isoChipsContainer.addView(createProChip(iso?.toString() ?: "AUTO", selected) {
                controller.proIso = iso
                controller.applyPreviewSettingsNow()
                populateProChips(profile)
            })
        }

        val canMf = !profile.isFixedFocus && profile.minFocusDistance > 0f
        binding.manualFocusRow.visibility = if (canMf) View.VISIBLE else View.GONE
        if (canMf) {
            val isMf = controller.manualFocusNormalized != null
            binding.seekManualFocus.isEnabled = isMf
            if (isMf) {
                binding.btnMfToggle.text = "MF"
                binding.btnMfToggle.setTextColor(Color.BLACK)
                binding.btnMfToggle.background = makeAmberPillDrawable()
                binding.seekManualFocus.progress =
                    ((controller.manualFocusNormalized ?: 0f) * 100f).roundToInt().coerceIn(0, 100)
            } else {
                binding.btnMfToggle.text = "AF"
                binding.btnMfToggle.setTextColor(getColor(R.color.accent_amber))
                binding.btnMfToggle.setBackgroundResource(R.drawable.bg_pill)
            }
        }
    }

    private fun createProChip(label: String, selected: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(26)
            ).apply {
                marginEnd = dp(6)
            }
            if (selected) {
                setTextColor(Color.BLACK)
                background = makeAmberPillDrawable()
            } else {
                setTextColor(getColor(R.color.text_primary))
                setBackgroundResource(R.drawable.bg_pill)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun updateHdrBadgeVisibility() {
        val visible = prefs.hdrEnabled &&
            !isProModeActive() &&
            currentMode == CaptureMode.PHOTO
        binding.badgeHdr.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun updateZoomButtonsUi() {
        val z = controller.zoomRatio
        val profile = controller.getActiveProfile()
        val maxZ = profile?.zoomRange?.upper ?: 4.0f
        binding.btnZoom2x.visibility = if (maxZ >= 1.9f) View.VISIBLE else View.GONE
        binding.btnZoom3x.visibility = if (maxZ >= 2.9f) View.VISIBLE else View.GONE

        val amber = getColor(R.color.accent_amber)
        val dim = getColor(R.color.text_secondary)
        binding.btnZoom1x.setTextColor(if (z < 1.5f) amber else dim)
        binding.btnZoom2x.setTextColor(if (z in 1.5f..2.49f) amber else dim)
        binding.btnZoom3x.setTextColor(if (z >= 2.5f) amber else dim)
        binding.btnZoom1x.text = if (z < 1.5f && z > 1.08f) {
            String.format(Locale.US, "%.1fx", z)
        } else {
            "1x"
        }
    }

    private fun updateOverlayFlags() {
        binding.focusOverlay.showGrid = prefs.gridEnabled
        binding.focusOverlay.showHorizonLevel = prefs.levelEnabled
        binding.txtTelemetry.visibility = if (prefs.telemetryEnabled) View.VISIBLE else View.GONE
        updateHorizonSensorSubscription()
    }

    private fun openSettingsOverlay() {
        val builder = settingsBuilder ?: SettingsSheetBuilder(this, prefs, profiler, this).also {
            settingsBuilder = it
        }
        val overlay = settingsOverlay ?: binding.settingsStub.inflate().also { inflated ->
            settingsOverlay = inflated
            settingsListContainer = inflated.findViewById(R.id.settingsListContainer)
            inflated.findViewById<View>(R.id.btnCloseSettings).setOnClickListener {
                hideSettingsOverlay()
            }
            (inflated as? ViewGroup)?.getChildAt(0)?.setPadding(
                dp(16),
                cachedTopInset + dp(10),
                dp(16),
                cachedBottomInset + dp(16)
            )
        }
        settingsListContainer?.let { container ->
            builder.populate(container, controller.getActiveProfile() ?: profiler.getById(currentCameraId))
        }
        overlay.visibility = View.VISIBLE
        registerSettingsBackCallback()
    }

    private fun hideSettingsOverlay() {
        settingsOverlay?.visibility = View.GONE
        unregisterSettingsBackCallback()
        refreshGalleryTargetCacheAsync()
    }

    private fun registerSettingsBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !backCallbackRegistered) {
            val cb = backInvokedCallbackApi33 as? OnBackInvokedCallback ?: return
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb
            )
            backCallbackRegistered = true
        }
    }

    private fun unregisterSettingsBackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
            val cb = backInvokedCallbackApi33 as? OnBackInvokedCallback ?: return
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            backCallbackRegistered = false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (settingsOverlay?.visibility == View.VISIBLE) {
            hideSettingsOverlay()
            return
        }
        super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (settingsOverlay?.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
            return when (prefs.volumeKeyAction) {
                VolumeKeyAction.SYSTEM -> super.onKeyDown(keyCode, event)
                VolumeKeyAction.SHUTTER -> {
                    if (event?.repeatCount == 0) {
                        binding.btnShutterContainer.performClick()
                    }
                    true
                }
                VolumeKeyAction.ZOOM -> {
                    val step = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 0.5f else -0.5f
                    val profile = controller.getActiveProfile()
                    if (profile != null) {
                        setZoomStep(controller.zoomRatio + step)
                    }
                    true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // --- CameraControllerListener callbacks ---

    override fun onPreviewSizeSelected(
        profile: CameraProfile,
        previewSize: Size,
        captureMode: CaptureMode,
        generation: Int
    ) {
        if (generation < latestSessionGeneration) return
        latestSessionGeneration = generation

        val swap = profile.sensorOrientation == 90 || profile.sensorOrientation == 270
        val aspectW = if (swap) previewSize.height else previewSize.width
        val aspectH = if (swap) previewSize.width else previewSize.height
        val aspectPair = aspectW to aspectH

        pendingSurfaceTarget = previewSize
        pendingSurfaceGeneration = generation

        val curView = activePreviewSurfaceView
        val curHolder = curView.holder
        val curSurface = curHolder.surface
        val frame = curHolder.surfaceFrame

        if (curSurface != null &&
            curSurface.isValid &&
            confirmedSurfaceSize == previewSize &&
            frame.width() == previewSize.width &&
            frame.height() == previewSize.height &&
            lastAspectRatioPair == aspectPair
        ) {
            lastFixedSize = previewSize
            curView.setAspectRatio(aspectW, aspectH)
            dispatchSurfaceReadyOnce(curSurface, previewSize.width, previewSize.height, generation)
            return
        }

        if (lastFixedSize != null && (lastFixedSize != previewSize || lastAspectRatioPair != aspectPair)) {
            showTransitionVeil()
            replacePreviewSurfaceView(aspectW, aspectH, previewSize)
        } else {
            lastFixedSize = previewSize
            lastAspectRatioPair = aspectPair
            curView.setAspectRatio(aspectW, aspectH)
            curHolder.setFixedSize(previewSize.width, previewSize.height)
        }
    }

    private fun replacePreviewSurfaceView(
        aspectW: Int,
        aspectH: Int,
        targetPreviewSize: Size
    ) {
        val oldView = activePreviewSurfaceView
        activeSurfaceCallback?.let { oldView.holder.removeCallback(it) }
        surfaceReady = null
        confirmedSurfaceSize = null
        dispatchedSurface = null
        binding.viewfinderContainer.removeView(oldView)

        val freshView = AspectSurfaceView(this).apply {
            id = R.id.previewSurface
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        activePreviewSurfaceView = freshView
        lastFixedSize = targetPreviewSize
        lastAspectRatioPair = aspectW to aspectH
        attachSurfaceCallback(freshView)
        freshView.setAspectRatio(aspectW, aspectH)
        freshView.holder.setFixedSize(targetPreviewSize.width, targetPreviewSize.height)
        binding.viewfinderContainer.addView(freshView, 0)
    }

    override fun onFirstPreviewFrame(generation: Int) {
        if (generation >= latestSessionGeneration) {
            hideTransitionVeil(immediate = false)
        }
    }

    private fun showTransitionVeil() {
        mainHandler.removeCallbacks(veilTimeoutRunnable)
        binding.viewfinderTransitionVeil.animate().cancel()
        binding.viewfinderTransitionVeil.alpha = 1f
        binding.viewfinderTransitionVeil.visibility = View.VISIBLE
        mainHandler.postDelayed(veilTimeoutRunnable, 900L)
    }

    private fun hideTransitionVeil(immediate: Boolean) {
        mainHandler.removeCallbacks(veilTimeoutRunnable)
        val veil = binding.viewfinderTransitionVeil
        veil.animate().cancel()
        if (veil.visibility != View.VISIBLE) return
        if (immediate) {
            veil.alpha = 0f
            veil.visibility = View.GONE
        } else {
            veil.animate()
                .alpha(0f)
                .setDuration(70L)
                .withEndAction { veil.visibility = View.GONE }
                .start()
        }
    }

    override fun onTelemetryUpdated(text: String) {
        if (prefs.telemetryEnabled) {
            binding.txtTelemetry.text = text
            binding.txtTelemetry.setTextColor(
                if (text.endsWith("NIGHT")) getColor(R.color.accent_amber)
                else Color.parseColor("#CCFFFFFF")
            )
        }
    }

    override fun onPhotoSaved(uri: Uri, microThumb: Bitmap?) {
        latestMediaVersion++
        latestMediaUri = uri
        latestMediaIsVideo = false
        if (microThumb != null) {
            binding.btnThumbnail.setImageBitmap(microThumb)
        }
    }

    override fun onVideoRecordingStarted() {
        recAccumulatedMs = 0L
        recStartElapsedMs = SystemClock.elapsedRealtime()
        recPausedFlag = false

        binding.shutterInner.setBackgroundResource(R.drawable.bg_shutter_video_active)
        binding.btnThumbnail.visibility = View.GONE
        binding.btnPauseResume.visibility = View.VISIBLE
        binding.btnPauseResume.setImageResource(R.drawable.ic_pause)
        binding.btnFlipCamera.visibility = View.GONE
        binding.btnVideoSnapshot.visibility = View.VISIBLE
        binding.modeBar.alpha = 0.35f
        binding.tabPhoto.isEnabled = false
        binding.txtRecTimer.visibility = View.VISIBLE

        mainHandler.removeCallbacks(recTimerRunnable)
        mainHandler.post(recTimerRunnable)
    }

    override fun onVideoRecordingStopped(uri: Uri?, microThumb: Bitmap?) {
        mainHandler.removeCallbacks(recTimerRunnable)
        binding.txtRecTimer.visibility = View.GONE
        binding.btnPauseResume.visibility = View.GONE
        binding.btnThumbnail.visibility = View.VISIBLE
        binding.btnVideoSnapshot.visibility = View.GONE
        binding.modeBar.alpha = 1.0f
        binding.tabPhoto.isEnabled = true

        binding.shutterInner.setBackgroundResource(
            if (currentMode == CaptureMode.PHOTO) R.drawable.bg_shutter_photo
            else R.drawable.bg_shutter_video_idle
        )
        val selectableCount = profiler.getSelectableCameras(prefs.showExtraLenses).size
        binding.btnFlipCamera.visibility = if (selectableCount > 1) View.VISIBLE else View.GONE

        if (uri != null) {
            latestMediaVersion++
            latestMediaUri = uri
            latestMediaIsVideo = true
            if (microThumb != null) {
                binding.btnThumbnail.setImageBitmap(microThumb)
            } else {
                refreshLatestMediaThumbnailAsync(forceReload = true)
            }
        }
    }

    override fun onCaptureVisualFeedback() {
        binding.shutterFlashView.visibility = View.VISIBLE
        binding.shutterFlashView.alpha = 0.65f
        binding.shutterFlashView.animate()
            .alpha(0f)
            .setDuration(110L)
            .withEndAction { binding.shutterFlashView.visibility = View.GONE }
            .start()
    }

    override fun onStatusMessage(msg: String) {
        showStatusToast(msg)
    }

    override fun onCameraError(msg: String) {
        hideTransitionVeil(immediate = true)
        showStatusToast(msg)
    }

    // --- SettingsChangeCallbacks ---

    override fun onSessionConfigChanged() {
        updateHdrBadgeVisibility()
        controller.reconfigureForSettingsChange()
    }

    override fun onOverlayPrefsChanged() {
        updateOverlayFlags()
        updateHdrBadgeVisibility()
        controller.applyPreviewSettingsNow()
    }

    override fun onCameraListChanged() {
        syncAllUiFromState()
    }

    override fun onStatusToast(message: String) {
        showStatusToast(message)
    }

    // --- Helpers ---

    private fun refreshLatestMediaThumbnailAsync(forceReload: Boolean = false) {
        val reqMediaVersion = latestMediaVersion
        val existingUri = latestMediaUri
        val hasThumbDrawable = binding.btnThumbnail.drawable != null
        uiBgExecutor.execute {
            val latest = MediaStorage.loadLatestMedia(this) ?: return@execute
            if (!forceReload && existingUri == latest.uri && hasThumbDrawable && latestMediaVersion == reqMediaVersion) {
                return@execute
            }
            val bmp = MediaStorage.loadMicroThumbnailFromUri(this, latest.uri, 128)
            mainHandler.post {
                if (latestMediaVersion != reqMediaVersion) return@post
                latestMediaUri = latest.uri
                latestMediaIsVideo = latest.isVideo
                if (bmp != null) {
                    binding.btnThumbnail.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun computeEvNorm(): Float {
        val range = controller.getActiveProfile()?.evRange ?: return 0.5f
        val span = (range.upper - range.lower).coerceAtLeast(1)
        return ((controller.evIndex - range.lower).toFloat() / span.toFloat()).coerceIn(0f, 1f)
    }

    private fun showStatusToast(msg: String) {
        mainHandler.removeCallbacks(toastHideRunnable)
        binding.txtStatusToast.text = msg
        binding.txtStatusToast.visibility = View.VISIBLE
        mainHandler.postDelayed(toastHideRunnable, 1900L)
    }

    private fun animateShutterPress() {
        binding.shutterInner.animate()
            .scaleX(0.86f)
            .scaleY(0.86f)
            .setDuration(55L)
            .withEndAction {
                binding.shutterInner.animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
            }
            .start()
    }

    private fun animateThumbnailPress() {
        binding.btnThumbnail.animate().cancel()
        binding.btnThumbnail.animate()
            .scaleX(0.88f)
            .scaleY(0.88f)
            .setDuration(45L)
            .withEndAction {
                binding.btnThumbnail.animate().scaleX(1f).scaleY(1f).setDuration(80L).start()
            }
            .start()
    }

    private fun exposureText(ns: Long): String {
        val denom = (1_000_000_000.0 / ns.coerceAtLeast(1L)).roundToInt().coerceAtLeast(1)
        return "1/${denom}s"
    }

    private fun makeAmberPillDrawable(): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(getColor(R.color.accent_amber))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
}
