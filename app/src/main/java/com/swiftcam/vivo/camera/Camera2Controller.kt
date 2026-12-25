package com.swiftcam.vivo.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import com.swiftcam.vivo.data.CameraPrefs
import com.swiftcam.vivo.data.CaptureMode
import com.swiftcam.vivo.data.FlashState
import com.swiftcam.vivo.data.HdrEngine
import com.swiftcam.vivo.data.QualityProfile
import com.swiftcam.vivo.data.ShutterMode
import com.swiftcam.vivo.data.VideoCodecOption
import com.swiftcam.vivo.hdr.HdrFusionProcessor
import com.swiftcam.vivo.hdr.NightMfnrProcessor
import com.swiftcam.vivo.hdr.YuvFrameBuffer
import com.swiftcam.vivo.storage.MediaStorage
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

interface CameraControllerListener {
    fun onPreviewSizeSelected(
        profile: CameraProfile,
        previewSize: Size,
        captureMode: CaptureMode,
        generation: Int
    )
    fun onFirstPreviewFrame(generation: Int)
    fun onTelemetryUpdated(text: String)
    fun onPhotoSaved(uri: Uri, microThumb: Bitmap?)
    fun onVideoRecordingStarted()
    fun onVideoRecordingStopped(uri: Uri?, microThumb: Bitmap?)
    fun onCaptureVisualFeedback()
    fun onStatusMessage(msg: String)
    fun onCameraError(msg: String)
}

/**
 * Low-latency Camera2 engine tailored for Vivo T1 44W (Snapdragon 680 / S5KJN1 / Android 14).
 */
class Camera2Controller(
    private val context: Context,
    private val prefs: CameraPrefs,
    private val profiler: DeviceProfiler,
    private val listener: CameraControllerListener
) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val videoEngine = VideoRecorderEngine(context)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraExecutor: Executor? = null
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val soundExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(context.mainLooper)

    private var activeProfile: CameraProfile? = null
    private var activeMode: CaptureMode = CaptureMode.PHOTO
    private var previewSurface: Surface? = null
    private var previewSize: Size = Size(1440, 1080)
    private var photoSize: Size = Size(4000, 3000)

    @Volatile private var modeSessionGeneration: Int = 0
    @Volatile private var expectedPreviewSize: Size? = null
    @Volatile private var confirmedSurfaceSize: Size? = null
    @Volatile private var awaitingFirstPreviewFrame: Boolean = false

    private var cameraDevice: CameraDevice? = null
    private var closingCameraDevice: CameraDevice? = null
    private var openingInFlight: Boolean = false
    private var closeTimeoutRunnable: Runnable? = null

    private var captureSession: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var useYuvPhotoCapture: Boolean = false

    private var shutterSound: MediaActionSound? = null

    // Runtime camera state
    @Volatile var flashState: FlashState = FlashState.OFF
    @Volatile var zoomRatio: Float = 1.0f
    @Volatile var evIndex: Int = 0
    @Volatile var proShutterNs: Long? = null // null = Auto
    @Volatile var proIso: Int? = null // null = Auto
    @Volatile var manualFocusNormalized: Float? = null // null = AF
    @Volatile var aeAfLocked: Boolean = false
    @Volatile var deviceOrientationDegrees: Int = 0

    // Live 3A & metering snapshot (updated with zero allocations inside repeating callback)
    @Volatile private var lastAfState: Int = CaptureResult.CONTROL_AF_STATE_INACTIVE
    @Volatile private var lastAeState: Int = CaptureResult.CONTROL_AE_STATE_INACTIVE
    @Volatile private var lastExposureNs: Long = 10_000_000L
    @Volatile private var lastIso: Int = 100
    @Volatile private var lastAeConvergedExposureNs: Long = 10_000_000L
    @Volatile private var lastAeConvergedIso: Int = 100
    @Volatile private var lastTelemetryPushMs: Long = 0L

    private var activeMeteringRect: MeteringRectangle? = null
    private var pendingCaptureAfterFocus = false
    private var pendingCaptureDegrees = 0
    private var pendingFocusTimeoutRunnable: Runnable? = null

    // HDR 3-frame burst collection buffer
    private val hdrLock = Any()
    private var expectingHdrFrames = 0
    private val hdrBufferList = ArrayList<ByteArray>(3)

    // Night MFNR burst collection buffer
    private val nightLock = Any()
    private var expectingNightFrames = 0
    private var pendingNightBurstActive = false
    private val nightFrameList = ArrayList<YuvFrameBuffer>(6)
    private var pendingNightOrientation = 0
    private var pendingNightExposureNs = 0L
    private var pendingNightIso = 0
    private var nightTimeoutRunnable: Runnable? = null

    // RAW pairing state
    private val rawPairLock = Any()
    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null
    private var pendingRawOrientation: Int = 0
    private var pendingRawProfileId: String? = null

    // YUV HD capture metadata snapshot
    @Volatile private var pendingYuvOrientation: Int = 0
    @Volatile private var pendingYuvExposureNs: Long = 0L
    @Volatile private var pendingYuvIso: Int = 0

    private var lastIdleVideoOrientation: Int = -1
    private var activeRecordingOrientation: Int = 90
    private var snapshotReader: ImageReader? = null

    @Volatile private var isStarted = false
    @Volatile private var isDestroyed = false

    fun isProManualActive(): Boolean =
        if (activeMode == CaptureMode.VIDEO) prefs.videoProMode else prefs.shutterMode == ShutterMode.PRO

    fun isNightMfnrArmed(profile: CameraProfile? = activeProfile): Boolean {
        val p = profile ?: return false
        if (activeMode != CaptureMode.PHOTO) return false
        if (prefs.shutterMode != ShutterMode.AUTO) return false // Strictly skipped in FAST & PRO modes
        if (!prefs.nightMfnrEnabled || prefs.hdrEnabled) return false
        if (p.yuvSizes.isEmpty()) return false
        if (flashState == FlashState.ON) return false
        if (flashState == FlashState.AUTO && lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED) return false
        val maxIso = p.isoRange?.upper ?: 3200
        val effectiveTrigger = minOf(
            prefs.nightMfnrIsoThreshold,
            (maxIso * 0.72f).roundToInt().coerceAtLeast(300)
        )
        return lastIso >= effectiveTrigger
    }

    fun getActiveProfile(): CameraProfile? = activeProfile

    fun getActiveMode(): CaptureMode = activeMode

    fun isRecording(): Boolean =
        videoEngine.state == VideoRecorderEngine.State.RECORDING ||
            videoEngine.state == VideoRecorderEngine.State.PAUSED

    fun isPaused(): Boolean = videoEngine.state == VideoRecorderEngine.State.PAUSED

    fun start(
        cameraId: String,
        mode: CaptureMode
    ) {
        if (isDestroyed) return
        startBackgroundThread()
        isStarted = true
        cameraHandler?.post {
            if (!isStarted || isDestroyed) return@post
            activeMode = mode
            previewSurface = null
            confirmedSurfaceSize = null
            activeProfile = profiler.getById(cameraId) ?: profiler.getPrimaryBack() ?: profiler.profiles.firstOrNull()
            zoomRatio = 1.0f
            evIndex = 0
            aeAfLocked = false
            activeMeteringRect = null

            val profile = activeProfile ?: run {
                mainHandler.post { listener.onCameraError("No camera found on device") }
                return@post
            }

            val targetSizes = computeTargetSizes(profile, mode)
            photoSize = targetSizes.first
            previewSize = targetSizes.second
            expectedPreviewSize = previewSize
            awaitingFirstPreviewFrame = true
            val gen = ++modeSessionGeneration

            mainHandler.post {
                listener.onPreviewSizeSelected(profile, previewSize, mode, gen)
            }
        }
    }

    fun onPreviewSurfaceReady(surface: Surface, width: Int, height: Int, generation: Int) {
        if (!isStarted || isDestroyed) return
        cameraHandler?.post {
            if (!isStarted || isDestroyed) return@post
            if (generation != modeSessionGeneration) return@post
            val expected = expectedPreviewSize
            if (expected != null && (expected.width != width || expected.height != height)) {
                return@post
            }
            if (!surface.isValid) return@post

            previewSurface = surface
            confirmedSurfaceSize = Size(width, height)
            if (cameraDevice == null) {
                openCameraInternal()
            } else {
                createSessionInternal()
            }
        }
    }

    fun switchCameraOrMode(cameraId: String, mode: CaptureMode) {
        if (isDestroyed) return
        cameraHandler?.post {
            if (!isStarted || isDestroyed) return@post
            val prevMode = activeMode
            val prevId = activeProfile?.id
            if (prevMode == mode && prevId == cameraId && cameraDevice != null && captureSession != null) {
                return@post
            }

            if (isRecording()) {
                val uri = stopRecordingInternal()
                notifyVideoStopped(uri)
            } else {
                videoEngine.discardIdleRecorder()
            }

            // Immediately stop repeating & close old session BEFORE UI resizes/replaces SurfaceView
            closeSessionOnly()

            if (prevId != cameraId) {
                closeCameraDeviceAsync()
                zoomRatio = 1.0f
                evIndex = 0
                aeAfLocked = false
                activeMeteringRect = null
                flashState = FlashState.OFF
            }

            activeMode = mode
            previewSurface = null
            confirmedSurfaceSize = null
            val profile = profiler.getById(cameraId) ?: profiler.getPrimaryBack()
            activeProfile = profile
            if (profile != null) {
                val sizes = computeTargetSizes(profile, mode)
                photoSize = sizes.first
                previewSize = sizes.second
                expectedPreviewSize = previewSize
                awaitingFirstPreviewFrame = true
                val gen = ++modeSessionGeneration
                mainHandler.post {
                    listener.onPreviewSizeSelected(profile, previewSize, mode, gen)
                }
            }
        }
    }

    fun reconfigureForSettingsChange() {
        if (!isStarted || isDestroyed) return
        cameraHandler?.post {
            if (!isStarted || isRecording() || isDestroyed) return@post
            val profile = activeProfile ?: return@post
            closeSessionOnly()
            videoEngine.discardIdleRecorder()

            val sizes = computeTargetSizes(profile, activeMode)
            photoSize = sizes.first
            previewSize = sizes.second
            expectedPreviewSize = previewSize
            awaitingFirstPreviewFrame = true
            val gen = ++modeSessionGeneration

            mainHandler.post {
                listener.onPreviewSizeSelected(profile, previewSize, activeMode, gen)
            }
        }
    }

    fun ensurePhotoSessionMatchesMode() {
        if (!isStarted || activeMode != CaptureMode.PHOTO || isDestroyed) return
        cameraHandler?.post {
            if (!isStarted || isRecording() || activeMode != CaptureMode.PHOTO) return@post
            val needsNightYuv = prefs.nightMfnrEnabled && prefs.shutterMode == ShutterMode.AUTO && !prefs.hdrEnabled
            val needsRebuild = (needsNightYuv && yuvReader == null && (activeProfile?.yuvSizes?.isNotEmpty() == true)) ||
                (!needsNightYuv && !useYuvPhotoCapture && jpegReader == null)
            if (needsRebuild && previewSurface?.isValid == true && confirmedSurfaceSize == previewSize) {
                createSessionInternal()
            }
        }
    }

    /**
     * Releases camera hardware asynchronously without stalling MainCameraActivity.onPause() on the
     * UI thread (unless actively recording video, which waits briefly to finalize the MP4 safely).
     */
    fun pause() {
        isStarted = false
        val wasRecording = isRecording()
        val handler = cameraHandler
        previewSurface = null
        confirmedSurfaceSize = null
        expectedPreviewSize = null
        awaitingFirstPreviewFrame = false
        modeSessionGeneration++

        if (handler != null) {
            if (wasRecording) {
                val done = Semaphore(0)
                handler.post {
                    if (isRecording()) {
                        val uri = stopRecordingInternal()
                        notifyVideoStopped(uri)
                    }
                    videoEngine.releaseAll()
                    closeCameraDeviceAsync()
                    done.release()
                }
                runCatching { done.tryAcquire(1500, TimeUnit.MILLISECONDS) }
            } else {
                handler.post {
                    videoEngine.releaseAll()
                    closeCameraDeviceAsync()
                }
            }
        } else {
            videoEngine.releaseAll()
        }
    }

    fun destroy() {
        isDestroyed = true
        isStarted = false
        previewSurface = null
        confirmedSurfaceSize = null
        expectedPreviewSize = null
        val handler = cameraHandler
        if (handler != null) {
            handler.post {
                if (isRecording()) {
                    val uri = stopRecordingInternal()
                    notifyVideoStopped(uri)
                }
                videoEngine.releaseAll()
                closeCameraDeviceAsync()
                shutterSound?.release()
                shutterSound = null
                cameraThread?.quitSafely()
                cameraThread = null
                cameraHandler = null
                cameraExecutor = null
                ioExecutor.shutdown()
                soundExecutor.shutdown()
            }
        } else {
            videoEngine.releaseAll()
            shutterSound?.release()
            shutterSound = null
            ioExecutor.shutdown()
            soundExecutor.shutdown()
        }
    }

    fun updateDeviceOrientation(degrees: Int) {
        deviceOrientationDegrees = degrees
        if (activeMode == CaptureMode.VIDEO && !isRecording() && isStarted) {
            val profile = activeProfile ?: return
            val snappedHint = ExposureMath.computeVideoOrientationHint(
                profile.sensorOrientation,
                degrees,
                profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            )
            if (snappedHint != lastIdleVideoOrientation) {
                lastIdleVideoOrientation = snappedHint
                cameraHandler?.post {
                    if (activeMode == CaptureMode.VIDEO && !isRecording() && cameraDevice != null) {
                        val cfg = buildCurrentVideoConfig(profile, snappedHint)
                        val oldSurface = videoEngine.getRecorderSurface()
                        val newSurface = videoEngine.ensurePrepared(cfg)
                        if (newSurface != null && newSurface !== oldSurface) {
                            // Persistent surface didn't work, recreate session with new recorder surface
                            createSessionInternal()
                        }
                    }
                }
            }
        }
    }

    fun applyPreviewSettingsNow() {
        cameraHandler?.post {
            updateRepeatingPreview()
        }
    }

    fun triggerTapFocus(
        viewXNorm: Float,
        viewYNorm: Float,
        lockAeAf: Boolean
    ) {
        val profile = activeProfile ?: return
        aeAfLocked = lockAeAf
        val rect = ExposureMath.mapTouchToMeteringRect(
            viewXNorm,
            viewYNorm,
            profile.sensorOrientation,
            profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT,
            profile.activeArraySize
        )
        activeMeteringRect = rect
        manualFocusNormalized = null

        cameraHandler?.post {
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post
            try {
                val triggerBuilder = device.createCaptureRequest(
                    if (activeMode == CaptureMode.VIDEO) CameraDevice.TEMPLATE_RECORD
                    else CameraDevice.TEMPLATE_PREVIEW
                )
                triggerBuilder.addTarget(previewSurface ?: return@post)
                if (isRecording()) {
                    videoEngine.getRecorderSurface()?.let { triggerBuilder.addTarget(it) }
                }
                applyCommonRepeatingSettings(triggerBuilder, profile)
                triggerBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                triggerBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                if (lockAeAf) {
                    triggerBuilder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                session.capture(triggerBuilder.build(), repeatingCallback, cameraHandler)

                updateRepeatingPreview()
                if (!lockAeAf) {
                    cameraHandler?.removeCallbacks(resetFocusRunnable)
                    cameraHandler?.postDelayed(resetFocusRunnable, 4200L)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private val resetFocusRunnable = Runnable {
        if (!aeAfLocked) {
            activeMeteringRect = null
            updateRepeatingPreview()
        }
    }

    fun clearFocusLock() {
        aeAfLocked = false
        activeMeteringRect = null
        cameraHandler?.post { updateRepeatingPreview() }
    }

    fun capturePhoto() {
        if (activeMode != CaptureMode.PHOTO) return
        val degrees = deviceOrientationDegrees
        cameraHandler?.post {
            val profile = activeProfile ?: return@post
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post

            // Fast zero-wait check!
            val needsFlash = flashState == FlashState.ON ||
                (flashState == FlashState.AUTO && lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)
            val isHdr = prefs.hdrEnabled && !isProManualActive() && !useYuvPhotoCapture

            if (isHdr && !(prefs.hdrEngine == HdrEngine.AUTO_BEST && profile.supportsSceneHdr && !needsFlash)) {
                fireHdrThreeFrameBurst(profile, session, device, degrees)
                return@post
            }

            val afSettled = profile.isFixedFocus ||
                manualFocusNormalized != null ||
                aeAfLocked ||
                lastAfState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                lastAfState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                lastAfState == CaptureResult.CONTROL_AF_STATE_INACTIVE

            val aeSettled = lastAeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                lastAeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                prefs.shutterMode != ShutterMode.AUTO ||
                isProManualActive()

            if (!needsFlash && afSettled && aeSettled) {
                dispatchStillOrNightCapture(profile, session, device, degrees)
            } else {
                // Quick 3A precapture with tight 320ms timeout so shutter NEVER hangs!
                pendingCaptureAfterFocus = true
                pendingCaptureDegrees = degrees
                pendingFocusTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
                val timeoutRunnable = Runnable {
                    if (pendingCaptureAfterFocus) {
                        pendingCaptureAfterFocus = false
                        dispatchStillOrNightCapture(profile, session, device, pendingCaptureDegrees)
                    }
                }
                pendingFocusTimeoutRunnable = timeoutRunnable
                cameraHandler?.postDelayed(timeoutRunnable, 320L)

                try {
                    val preBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    previewSurface?.let { preBuilder.addTarget(it) }
                    applyCommonRepeatingSettings(preBuilder, profile)
                    if (!afSettled) {
                        preBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    if (needsFlash || !aeSettled) {
                        preBuilder.set(
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START
                        )
                    }
                    session.capture(preBuilder.build(), repeatingCallback, cameraHandler)
                } catch (_: Throwable) {
                    if (pendingCaptureAfterFocus) {
                        pendingCaptureAfterFocus = false
                        cameraHandler?.removeCallbacks(timeoutRunnable)
                        dispatchStillOrNightCapture(profile, session, device, degrees)
                    }
                }
            }
        }
    }

    private fun dispatchStillOrNightCapture(
        profile: CameraProfile,
        session: CameraCaptureSession,
        device: CameraDevice,
        degrees: Int
    ) {
        if (isNightMfnrArmed(profile) && yuvReader != null) {
            fireNightMfnrBurst(profile, session, device, degrees)
        } else {
            fireSingleStillCapture(profile, session, device, degrees)
        }
    }

    fun startVideoRecording() {
        if (activeMode != CaptureMode.VIDEO) return
        val degrees = deviceOrientationDegrees
        cameraHandler?.post {
            val profile = activeProfile ?: return@post
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post

            if (isRecording()) return@post

            val orientationHint = ExposureMath.computeVideoOrientationHint(
                profile.sensorOrientation,
                degrees,
                profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            )
            activeRecordingOrientation = orientationHint
            val cfg = buildCurrentVideoConfig(profile, orientationHint)
            val prevSurface = videoEngine.getRecorderSurface()
            val surface = videoEngine.ensurePrepared(cfg)
            if (surface == null) {
                mainHandler.post { listener.onCameraError("Failed to prepare video encoder") }
                return@post
            }

            if (surface !== prevSurface) {
                // Recorder surface changed (non-persistent fallback) — must bind new session first
                pendingStartVideoAfterSession = true
                createSessionInternal()
                return@post
            }

            startPreparedVideoInternal(session, device, profile, surface)
        }
    }

    private var pendingStartVideoAfterSession = false

    private fun startPreparedVideoInternal(
        session: CameraCaptureSession,
        device: CameraDevice,
        profile: CameraProfile,
        recorderSurface: Surface
    ) {
        if (!videoEngine.startPrepared()) {
            mainHandler.post { listener.onCameraError("Could not start video recorder") }
            return
        }
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            previewSurface?.let { builder.addTarget(it) }
            builder.addTarget(recorderSurface)
            applyCommonRepeatingSettings(builder, profile)
            session.setRepeatingRequest(builder.build(), repeatingCallback, cameraHandler)
            if (prefs.shutterSound) playSound(MediaActionSound.START_VIDEO_RECORDING)
            mainHandler.post { listener.onVideoRecordingStarted() }
        } catch (t: Throwable) {
            videoEngine.stopRecording()
            mainHandler.post { listener.onCameraError("Video capture error: ${t.message}") }
        }
    }

    fun togglePauseResumeVideo(): Boolean {
        if (!isRecording()) return false
        if (videoEngine.state == VideoRecorderEngine.State.RECORDING) {
            videoEngine.pauseRecording()
        } else {
            videoEngine.resumeRecording()
        }
        return videoEngine.state == VideoRecorderEngine.State.PAUSED
    }

    fun stopVideoRecording() {
        if (!isRecording()) return
        cameraHandler?.post {
            val uri = stopRecordingInternal()
            notifyVideoStopped(uri)
        }
    }

    fun captureVideoSnapshot() {
        if (!isRecording()) return
        val reader = snapshotReader ?: run {
            mainHandler.post { listener.onStatusMessage("Snapshot unsupported during video on this lens") }
            return
        }
        val degrees = deviceOrientationDegrees
        cameraHandler?.post {
            val profile = activeProfile ?: return@post
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post
            val recSurface = videoEngine.getRecorderSurface()
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_VIDEO_SNAPSHOT)
                previewSurface?.let { builder.addTarget(it) }
                recSurface?.let { builder.addTarget(it) }
                builder.addTarget(reader.surface)
                applyCommonRepeatingSettings(builder, profile)
                builder.set(
                    CaptureRequest.JPEG_ORIENTATION,
                    ExposureMath.computeJpegOrientation(
                        profile.sensorOrientation,
                        degrees,
                        profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
                    )
                )
                builder.set(CaptureRequest.JPEG_QUALITY, 94.toByte())
                session.capture(builder.build(), null, cameraHandler)
                mainHandler.post { listener.onCaptureVisualFeedback() }
            } catch (_: Throwable) {
                mainHandler.post { listener.onStatusMessage("Video snapshot failed") }
            }
        }
    }

    private fun stopRecordingInternal(): Uri? {
        val session = captureSession
        val device = cameraDevice
        val profile = activeProfile
        if (session != null && device != null && profile != null) {
            runCatching {
                val previewReq = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                previewSurface?.let { previewReq.addTarget(it) }
                applyCommonRepeatingSettings(previewReq, profile)
                session.setRepeatingRequest(previewReq.build(), repeatingCallback, cameraHandler)
            }
        }
        val savedUri = videoEngine.stopRecording()
        if (prefs.shutterSound) playSound(MediaActionSound.STOP_VIDEO_RECORDING)

        // Immediately pre-warm next recorder in background so next video starts instantaneously
        if (isStarted && activeMode == CaptureMode.VIDEO && profile != null) {
            val hint = ExposureMath.computeVideoOrientationHint(
                profile.sensorOrientation,
                deviceOrientationDegrees,
                profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            )
            lastIdleVideoOrientation = hint
            val prevSurface = videoEngine.getRecorderSurface()
            val newSurface = videoEngine.ensurePrepared(buildCurrentVideoConfig(profile, hint))
            if (newSurface != null && newSurface !== prevSurface) {
                createSessionInternal()
            }
        }
        return savedUri
    }

    private fun notifyVideoStopped(uri: Uri?) {
        if (uri != null) {
            ioExecutor.execute {
                val thumb = MediaStorage.loadMicroThumbnailFromUri(context, uri, 128)
                mainHandler.post { listener.onVideoRecordingStopped(uri, thumb) }
            }
        } else {
            mainHandler.post { listener.onVideoRecordingStopped(null, null) }
        }
    }

    private fun computeTargetSizes(profile: CameraProfile, mode: CaptureMode): Pair<Size, Size> {
        val key = prefs.photoSizeKey
        useYuvPhotoCapture = false
        val chosenPhoto = when {
            key == "AUTO_BINNED" -> profile.defaultBinnedPhotoSize
            key.startsWith("YUV_") -> {
                val parts = key.removePrefix("YUV_").split("x")
                val w = parts.getOrNull(0)?.toIntOrNull()
                val h = parts.getOrNull(1)?.toIntOrNull()
                val match = profile.yuvSizes.firstOrNull { it.width == w && it.height == h }
                if (match != null && mode == CaptureMode.PHOTO && !prefs.hdrEnabled) {
                    useYuvPhotoCapture = true
                    match
                } else {
                    profile.defaultBinnedPhotoSize
                }
            }
            else -> {
                val parts = key.split("x")
                val w = parts.getOrNull(0)?.toIntOrNull()
                val h = parts.getOrNull(1)?.toIntOrNull()
                profile.jpegSizes.firstOrNull { it.width == w && it.height == h }
                    ?: profile.defaultBinnedPhotoSize
            }
        }

        val chosenPreview = if (mode == CaptureMode.VIDEO) {
            val targetW = prefs.videoWidth
            val targetH = prefs.videoHeight
            ExposureMath.chooseOptimalPreviewSize(
                profile.previewSizes,
                targetW,
                targetH,
                maxLongEdge = 1920
            )
        } else {
            ExposureMath.chooseOptimalPreviewSize(
                profile.previewSizes,
                chosenPhoto.width,
                chosenPhoto.height,
                maxLongEdge = 1920
            )
        }
        return chosenPhoto to chosenPreview
    }

    private fun buildCurrentVideoConfig(profile: CameraProfile, orientationHint: Int): VideoConfig {
        val validVideoSize = profile.videoSizes.firstOrNull {
            it.width == prefs.videoWidth && it.height == prefs.videoHeight
        } ?: profile.videoSizes.firstOrNull() ?: Size(1920, 1080)

        val targetFps = if (prefs.videoFps == 60 && profile.best60FpsRange != null) 60 else 30
        val hasAudioPerm = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

        return VideoConfig(
            width = validVideoSize.width,
            height = validVideoSize.height,
            fps = targetFps,
            bitrateBps = prefs.videoBitrateMbps * 1_000_000,
            useHevc = prefs.videoCodec == VideoCodecOption.HEVC,
            recordAudio = prefs.recordAudio && hasAudioPerm,
            orientationHint = orientationHint
        )
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal() {
        val profile = activeProfile ?: return
        if (!isStarted || isDestroyed || cameraDevice != null) return
        if (closingCameraDevice != null || openingInFlight) return

        openingInFlight = true
        try {
            cameraManager.openCamera(profile.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    openingInFlight = false
                    if (!isStarted || isDestroyed || profile.id != activeProfile?.id) {
                        closeSpecificDeviceAsync(camera)
                        return
                    }
                    cameraDevice = camera
                    val expected = expectedPreviewSize
                    val confirmed = confirmedSurfaceSize
                    if (previewSurface?.isValid == true &&
                        expected != null &&
                        confirmed == expected
                    ) {
                        createSessionInternal()
                    }
                }

                override fun onClosed(camera: CameraDevice) {
                    if (closingCameraDevice === camera) {
                        closingCameraDevice = null
                        closeTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
                        closeTimeoutRunnable = null
                    }
                    if (isStarted && !isDestroyed && cameraDevice == null && !openingInFlight &&
                        previewSurface?.isValid == true &&
                        expectedPreviewSize != null &&
                        confirmedSurfaceSize == expectedPreviewSize
                    ) {
                        openCameraInternal()
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    openingInFlight = false
                    if (cameraDevice === camera) cameraDevice = null
                    closeSpecificDeviceAsync(camera)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    openingInFlight = false
                    if (cameraDevice === camera) cameraDevice = null
                    closeSpecificDeviceAsync(camera)
                    mainHandler.post { listener.onCameraError("Camera error ($error)") }
                }
            }, cameraHandler)
        } catch (e: SecurityException) {
            openingInFlight = false
            mainHandler.post { listener.onCameraError("Camera permission required") }
        } catch (e: CameraAccessException) {
            openingInFlight = false
            mainHandler.post { listener.onCameraError("Camera unavailable: ${e.message}") }
        }
    }

    private fun createSessionInternal(
        allowDualPhotoStreams: Boolean = true,
        allowNightYuv: Boolean = true
    ) {
        val device = cameraDevice ?: return
        val profile = activeProfile ?: return
        val pSurface = previewSurface ?: return
        if (!pSurface.isValid) return

        closeSessionOnly()

        val executor = cameraExecutor ?: Executor { command -> cameraHandler?.post(command) }

        val configs = mutableListOf<OutputConfiguration>()
        val previewConfig = OutputConfiguration(pSurface).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && profile.supportsStreamUseCase) {
                streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW.toLong()
            }
        }
        configs.add(previewConfig)

        if (activeMode == CaptureMode.PHOTO) {
            var rawConfig: OutputConfiguration? = null
            if (prefs.saveRawDng && profile.supportsRaw && !prefs.hdrEnabled) {
                val map = runCatching {
                    cameraManager.getCameraCharacteristics(profile.id)
                        .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                }.getOrNull()
                val rawSize = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
                if (rawSize != null) {
                    val rr = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
                    rr.setOnImageAvailableListener(onRawAvailableListener, cameraHandler)
                    rawReader = rr
                    rawConfig = OutputConfiguration(rr.surface)
                }
            }

            val wantsNightYuv = allowNightYuv &&
                prefs.nightMfnrEnabled &&
                prefs.shutterMode == ShutterMode.AUTO &&
                !prefs.hdrEnabled &&
                profile.yuvSizes.isNotEmpty()

            if (useYuvPhotoCapture) {
                val yr = ImageReader.newInstance(photoSize.width, photoSize.height, ImageFormat.YUV_420_888, 4)
                yr.setOnImageAvailableListener(onYuvAvailableListener, cameraHandler)
                yuvReader = yr
                configs.add(OutputConfiguration(yr.surface))
            } else if (wantsNightYuv) {
                val yuvSize = profile.yuvSizes.firstOrNull {
                    it.width == photoSize.width && it.height == photoSize.height
                } ?: profile.yuvSizes.maxByOrNull { it.width * it.height } ?: photoSize

                val jr = ImageReader.newInstance(photoSize.width, photoSize.height, ImageFormat.JPEG, 4)
                jr.setOnImageAvailableListener(onJpegAvailableListener, cameraHandler)
                val jpegConfig = OutputConfiguration(jr.surface).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && profile.supportsStreamUseCase) {
                        streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE.toLong()
                    }
                }

                val yr = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 4)
                yr.setOnImageAvailableListener(onYuvAvailableListener, cameraHandler)
                val yuvConfig = OutputConfiguration(yr.surface)

                val probeConfigs = mutableListOf(previewConfig, jpegConfig, yuvConfig)
                rawConfig?.let { probeConfigs.add(it) }
                val dualSupported = allowDualPhotoStreams && runCatching {
                    val probe = SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        probeConfigs,
                        executor,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {}
                            override fun onConfigureFailed(session: CameraCaptureSession) {}
                        }
                    )
                    device.isSessionConfigurationSupported(probe)
                }.getOrDefault(false)

                if (dualSupported) {
                    jpegReader = jr
                    yuvReader = yr
                    configs.add(jpegConfig)
                    configs.add(yuvConfig)
                } else {
                    // HAL doesn't allow simultaneous MAX JPEG + MAX YUV: keep YUV in PHOTO AUTO
                    // so Night MFNR bursts capture with zero preview blink & daylight encodes cleanly.
                    jr.close()
                    yuvReader = yr
                    configs.add(yuvConfig)
                }
            } else {
                val jr = ImageReader.newInstance(photoSize.width, photoSize.height, ImageFormat.JPEG, 4)
                jr.setOnImageAvailableListener(onJpegAvailableListener, cameraHandler)
                jpegReader = jr
                val jpegConfig = OutputConfiguration(jr.surface).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && profile.supportsStreamUseCase) {
                        streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE.toLong()
                    }
                }
                configs.add(jpegConfig)
            }

            rawConfig?.let { configs.add(it) }
        } else {
            val hint = ExposureMath.computeVideoOrientationHint(
                profile.sensorOrientation,
                deviceOrientationDegrees,
                profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            )
            lastIdleVideoOrientation = hint
            val videoCfg = buildCurrentVideoConfig(profile, hint)
            val recSurface = videoEngine.ensurePrepared(videoCfg)
            if (recSurface == null) {
                mainHandler.post { listener.onCameraError("Video surface preparation failed") }
                return
            }
            val recOutConfig = OutputConfiguration(recSurface).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && profile.supportsStreamUseCase) {
                    streamUseCase = CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD.toLong()
                }
            }
            configs.add(recOutConfig)

            // Match closest HAL-supported JPEG size for instant video snapshots
            val snapSize = profile.jpegSizes.firstOrNull {
                it.width == videoCfg.width && it.height == videoCfg.height
            } ?: profile.jpegSizes.minByOrNull {
                kotlin.math.abs(it.width * it.height - videoCfg.width * videoCfg.height)
            } ?: Size(videoCfg.width, videoCfg.height)
            val sr = ImageReader.newInstance(snapSize.width, snapSize.height, ImageFormat.JPEG, 2)
            sr.setOnImageAvailableListener(onSnapshotAvailableListener, cameraHandler)
            snapshotReader = sr
            configs.add(OutputConfiguration(sr.surface))
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            configs,
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) return
                    captureSession = session
                    updateRepeatingPreview()
                    if (pendingStartVideoAfterSession && activeMode == CaptureMode.VIDEO) {
                        pendingStartVideoAfterSession = false
                        val recSurface = videoEngine.getRecorderSurface()
                        if (recSurface != null) {
                            startPreparedVideoInternal(session, device, profile, recSurface)
                        }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (activeMode == CaptureMode.VIDEO && snapshotReader != null) {
                        snapshotReader?.close()
                        snapshotReader = null
                        createSessionInternal()
                    } else if (activeMode == CaptureMode.VIDEO && videoEngine.usePersistentSurface) {
                        videoEngine.disablePersistentSurfaceFallback()
                        createSessionInternal()
                    } else if (rawReader != null) {
                        rawReader?.close()
                        rawReader = null
                        createSessionInternal(allowDualPhotoStreams, allowNightYuv)
                    } else if (jpegReader != null && yuvReader != null) {
                        createSessionInternal(allowDualPhotoStreams = false, allowNightYuv = true)
                    } else if (useYuvPhotoCapture) {
                        useYuvPhotoCapture = false
                        photoSize = profile.defaultBinnedPhotoSize
                        createSessionInternal(allowDualPhotoStreams = false, allowNightYuv = true)
                    } else if (yuvReader != null && allowNightYuv) {
                        createSessionInternal(allowDualPhotoStreams = false, allowNightYuv = false)
                    } else {
                        mainHandler.post { listener.onCameraError("Camera session configuration failed") }
                    }
                }
            }
        )

        // Pre-attach session parameters so HAL optimizes pipeline on first frame
        runCatching {
            val initParams = device.createCaptureRequest(
                if (activeMode == CaptureMode.VIDEO) CameraDevice.TEMPLATE_RECORD
                else CameraDevice.TEMPLATE_PREVIEW
            )
            applyCommonRepeatingSettings(initParams, profile)
            sessionConfig.sessionParameters = initParams.build()
        }

        try {
            device.createCaptureSession(sessionConfig)
        } catch (t: Throwable) {
            mainHandler.post { listener.onCameraError("Session creation failed: ${t.message}") }
        }
    }

    private fun updateRepeatingPreview() {
        val session = captureSession ?: return
        val device = cameraDevice ?: return
        val profile = activeProfile ?: return
        val pSurface = previewSurface ?: return
        if (!pSurface.isValid) return

        try {
            val template = if (activeMode == CaptureMode.VIDEO) {
                CameraDevice.TEMPLATE_RECORD
            } else {
                CameraDevice.TEMPLATE_PREVIEW
            }
            val builder = device.createCaptureRequest(template)
            builder.addTarget(pSurface)
            val recActive = isRecording()
            if (recActive) {
                videoEngine.getRecorderSurface()?.let { builder.addTarget(it) }
            }
            applyCommonRepeatingSettings(builder, profile)
            session.setRepeatingRequest(builder.build(), repeatingCallback, cameraHandler)
        } catch (_: Throwable) {
        }
    }

    private fun resolveProExposurePair(profile: CameraProfile): ExposurePair {
        val videoMaxExpNs = if (activeMode == CaptureMode.VIDEO) {
            val targetFps = if (prefs.videoFps == 60 && profile.best60FpsRange != null) 60 else 30
            1_000_000_000L / targetFps
        } else {
            Long.MAX_VALUE
        }
        val hwExp = profile.exposureTimeRangeNs
        val minExp = hwExp?.lower ?: 100_000L
        val maxExp = hwExp?.let { minOf(it.upper, videoMaxExpNs).coerceAtLeast(minExp) } ?: videoMaxExpNs
        val minIso = profile.isoRange?.lower ?: 50
        val maxIso = profile.isoRange?.upper ?: 3200

        val reqExp = proShutterNs
        val reqIso = proIso
        return when {
            reqExp != null && reqIso != null -> ExposurePair(
                exposureNs = reqExp.coerceIn(minExp, maxExp),
                iso = reqIso.coerceIn(minIso, maxIso)
            )
            reqExp != null -> {
                val clampedExp = reqExp.coerceIn(minExp, maxExp)
                val matchedIso = ExposureMath.computeMatchedIsoForShutter(
                    lastAeConvergedExposureNs,
                    lastAeConvergedIso,
                    clampedExp,
                    minIso,
                    maxIso
                )
                ExposurePair(clampedExp, matchedIso)
            }
            reqIso != null -> {
                val clampedIso = reqIso.coerceIn(minIso, maxIso)
                val matchedExp = ExposureMath.computeMatchedShutterForIso(
                    lastAeConvergedExposureNs,
                    lastAeConvergedIso,
                    clampedIso,
                    minExp,
                    maxExp
                )
                ExposurePair(matchedExp, clampedIso)
            }
            else -> ExposurePair(lastExposureNs, lastIso)
        }
    }

    private fun applyCommonRepeatingSettings(
        builder: CaptureRequest.Builder,
        profile: CameraProfile
    ) {
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        // Zoom
        val clampedZoom = zoomRatio.coerceIn(profile.zoomRange.lower, profile.zoomRange.upper)
        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)

        // Adaptive FPS Range:
        // - Video, FAST Photo, and PRO keep steady 30/60fps
        // - AUTO Photo allows dynamic lower FPS floor (e.g. [15,30]) so night light isn't starved
        val fpsRange = when {
            activeMode == CaptureMode.VIDEO && prefs.videoFps == 60 && profile.best60FpsRange != null ->
                profile.best60FpsRange
            activeMode == CaptureMode.VIDEO || prefs.shutterMode == ShutterMode.FAST || isProManualActive() ->
                profile.best30FpsRange
            else ->
                profile.photoAutoFpsRange ?: profile.best30FpsRange
        }
        fpsRange?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }

        // Focus
        val mf = manualFocusNormalized
        if (mf != null && !profile.isFixedFocus && profile.minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, mf.coerceIn(0f, 1f) * profile.minFocusDistance)
        } else if (profile.isFixedFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        } else {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (activeMode == CaptureMode.VIDEO) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
        }

        // Metering regions
        activeMeteringRect?.let { rect ->
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
        }

        // Flash / Torch
        if (profile.hasFlash) {
            when (flashState) {
                FlashState.OFF -> builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                FlashState.TORCH -> builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                FlashState.AUTO, FlashState.ON -> {
                    if (activeMode == CaptureMode.VIDEO) {
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                    } else {
                        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                    }
                }
            }
        }

        // Exposure / AE Mode
        if (isProManualActive() && profile.supportsManualSensor &&
            (proShutterNs != null || proIso != null)
        ) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val proPair = resolveProExposurePair(profile)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, proPair.exposureNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, proPair.iso)
        } else {
            val aeMode = if (activeMode == CaptureMode.PHOTO && profile.hasFlash) {
                when (flashState) {
                    FlashState.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                    FlashState.ON -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                    else -> CaptureRequest.CONTROL_AE_MODE_ON
                }
            } else {
                CaptureRequest.CONTROL_AE_MODE_ON
            }
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            val clampedEv = evIndex.coerceIn(profile.evRange.lower, profile.evRange.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked)
        }

        // Video EIS (applied only when HAL exposes Camera2 EIS)
        if (activeMode == CaptureMode.VIDEO) {
            if (prefs.eisEnabled && (profile.supportsVideoStabilization || profile.supportsPreviewStabilization)) {
                val stabMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    profile.supportsPreviewStabilization
                ) {
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                } else {
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                }
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabMode)
            } else {
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                )
            }
        }
    }

    private fun applyStillQualityAndShutter(builder: CaptureRequest.Builder, profile: CameraProfile) {
        applyCommonRepeatingSettings(builder, profile)

        // Fast Action shutter-priority Auto-ISO (PHOTO only)
        if (activeMode == CaptureMode.PHOTO && prefs.shutterMode == ShutterMode.FAST && profile.supportsManualSensor) {
            val fastPair = ExposureMath.computeFastShutterPair(
                currentExposureNs = lastExposureNs,
                currentIso = lastIso,
                shutterCeilingNs = prefs.fastShutterCeilingNs,
                exposureRangeNs = profile.exposureTimeRangeNs,
                isoRange = profile.isoRange,
                maxSafeIso = prefs.fastMaxIso
            )
            if (fastPair != null && flashState != FlashState.ON) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, fastPair.exposureNs)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, fastPair.iso)
            }
        }

        // Crisp natural ISP tuning with adaptive night-light noise reduction
        when (prefs.qualityProfile) {
            QualityProfile.CRISP_NATURAL -> {
                val isNightLight = lastIso >= 800 && prefs.shutterMode != ShutterMode.FAST && !isProManualActive()
                builder.set(
                    CaptureRequest.NOISE_REDUCTION_MODE,
                    if (isNightLight) CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    else CaptureRequest.NOISE_REDUCTION_MODE_FAST
                )
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            }
            QualityProfile.HIGH_DENOISE -> {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            }
            QualityProfile.RAW_GRAIN -> {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }
        }

        builder.set(CaptureRequest.JPEG_QUALITY, 96.toByte())

        if (profile.supportsZslKey && flashState == FlashState.OFF && !prefs.hdrEnabled && jpegReader != null && !useYuvPhotoCapture) {
            builder.set(CaptureRequest.CONTROL_ENABLE_ZSL, true)
        }
    }

    private fun fireSingleStillCapture(
        profile: CameraProfile,
        session: CameraCaptureSession,
        device: CameraDevice,
        degrees: Int
    ) {
        val targetSurface = when {
            useYuvPhotoCapture && yuvReader != null -> yuvReader?.surface
            jpegReader != null -> jpegReader?.surface
            else -> yuvReader?.surface
        } ?: return
        val isYuvTarget = targetSurface === yuvReader?.surface

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(targetSurface)
            val useRaw = prefs.saveRawDng && profile.supportsRaw && rawReader != null && !prefs.hdrEnabled
            if (useRaw) {
                rawReader?.surface?.let { builder.addTarget(it) }
            }
            applyStillQualityAndShutter(builder, profile)

            if (prefs.hdrEnabled && !isProManualActive() && profile.supportsSceneHdr && flashState == FlashState.OFF && !isYuvTarget) {
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_HDR)
            }

            val orientation = ExposureMath.computeJpegOrientation(
                profile.sensorOrientation,
                degrees,
                profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            )
            if (!isYuvTarget) {
                builder.set(CaptureRequest.JPEG_ORIENTATION, orientation)
            } else {
                pendingYuvOrientation = orientation
                pendingYuvExposureNs = lastExposureNs
                pendingYuvIso = lastIso
            }
            if (useRaw) {
                synchronized(rawPairLock) {
                    runCatching { pendingRawImage?.close() }
                    pendingRawImage = null
                    pendingRawResult = null
                    pendingRawOrientation = orientation
                    pendingRawProfileId = profile.id
                }
            }

            session.capture(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        timestamp: Long,
                        frameNumber: Long
                    ) {
                        if (prefs.shutterSound) playSound(MediaActionSound.SHUTTER_CLICK)
                        mainHandler.post { listener.onCaptureVisualFeedback() }
                    }

                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        if (useRaw) {
                            var imgToSave: Image? = null
                            var ori = 0
                            var profId = profile.id
                            synchronized(rawPairLock) {
                                val img = pendingRawImage
                                if (img != null) {
                                    imgToSave = img
                                    ori = pendingRawOrientation
                                    profId = pendingRawProfileId ?: profile.id
                                    pendingRawImage = null
                                    pendingRawResult = null
                                    pendingRawProfileId = null
                                } else {
                                    pendingRawResult = result
                                }
                            }
                            imgToSave?.let { img -> saveRawPair(profId, result, img, ori) }
                        }
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        if (useRaw) {
                            synchronized(rawPairLock) {
                                runCatching { pendingRawImage?.close() }
                                pendingRawImage = null
                                pendingRawResult = null
                                pendingRawProfileId = null
                            }
                        }
                        mainHandler.post { listener.onStatusMessage("Capture failed") }
                    }
                },
                cameraHandler
            )
        } catch (t: Throwable) {
            if (prefs.saveRawDng) {
                synchronized(rawPairLock) {
                    runCatching { pendingRawImage?.close() }
                    pendingRawImage = null
                    pendingRawResult = null
                    pendingRawProfileId = null
                }
            }
            mainHandler.post { listener.onStatusMessage("Capture error: ${t.message}") }
        }
    }

    private fun fireHdrThreeFrameBurst(
        profile: CameraProfile,
        session: CameraCaptureSession,
        device: CameraDevice,
        degrees: Int
    ) {
        val jr = jpegReader ?: return
        synchronized(hdrLock) {
            expectingHdrFrames = 3
            hdrBufferList.clear()
        }
        try {
            val stepFloat = profile.evStep.toFloat().coerceAtLeast(0.16f)
            val deltaSteps = (1.3f / stepFloat).roundToInt().coerceAtLeast(2)
            val evOffsets = listOf(
                (evIndex - deltaSteps).coerceIn(profile.evRange.lower, profile.evRange.upper),
                evIndex.coerceIn(profile.evRange.lower, profile.evRange.upper),
                (evIndex + deltaSteps).coerceIn(profile.evRange.lower, profile.evRange.upper)
            )

            val orientation = ExposureMath.computeJpegOrientation(
                profile.sensorOrientation,
                degrees,
                profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
            )

            val requests = evOffsets.map { targetEv ->
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jr.surface)
                    applyStillQualityAndShutter(this, profile)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, targetEv)
                    set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    set(CaptureRequest.JPEG_ORIENTATION, orientation)
                }.build()
            }

            mainHandler.post {
                listener.onCaptureVisualFeedback()
                listener.onStatusMessage("HDR fusing...")
            }
            if (prefs.shutterSound) playSound(MediaActionSound.SHUTTER_CLICK)

            session.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        synchronized(hdrLock) {
                            expectingHdrFrames = 0
                            hdrBufferList.clear()
                        }
                        mainHandler.post { listener.onStatusMessage("HDR burst interrupted") }
                    }
                },
                cameraHandler
            )
        } catch (_: Throwable) {
            synchronized(hdrLock) {
                expectingHdrFrames = 0
                hdrBufferList.clear()
            }
        }
    }

    private fun fireNightMfnrBurst(
        profile: CameraProfile,
        session: CameraCaptureSession,
        device: CameraDevice,
        degrees: Int
    ) {
        val yr = yuvReader ?: run {
            fireSingleStillCapture(profile, session, device, degrees)
            return
        }
        val burstCount = prefs.nightMfnrFrames.coerceIn(4, 6)
        val orientation = ExposureMath.computeJpegOrientation(
            profile.sensorOrientation,
            degrees,
            profile.lensFacing == CameraCharacteristics.LENS_FACING_FRONT
        )

        val baseExp = lastExposureNs.coerceAtLeast(1_000_000L)
        val baseIso = lastIso.coerceAtLeast(50)
        val expRange = profile.exposureTimeRangeNs
        val isoRange = profile.isoRange

        // Cap individual burst frame shutter at <= 1/20s when ISO headroom allows (prevents handshake blur
        // without OIS) while keeping exact 1.00x natural scene brightness (no artificial under/over exposure).
        val maxFrameExpNs = 50_000_000L
        val targetExpNs: Long
        val targetIso: Int
        if (profile.supportsManualSensor && expRange != null && isoRange != null) {
            if (baseExp > maxFrameExpNs) {
                val scaledIso = (baseIso * (baseExp.toDouble() / maxFrameExpNs.toDouble())).roundToInt()
                if (scaledIso <= isoRange.upper) {
                    targetExpNs = maxFrameExpNs.coerceIn(expRange.lower, expRange.upper)
                    targetIso = scaledIso.coerceIn(isoRange.lower, isoRange.upper)
                } else {
                    targetExpNs = baseExp.coerceIn(expRange.lower, expRange.upper)
                    targetIso = baseIso.coerceIn(isoRange.lower, isoRange.upper)
                }
            } else {
                targetExpNs = baseExp.coerceIn(expRange.lower, expRange.upper)
                targetIso = baseIso.coerceIn(isoRange.lower, isoRange.upper)
            }
        } else {
            targetExpNs = baseExp
            targetIso = baseIso
        }

        synchronized(nightLock) {
            if (pendingNightBurstActive) return
            pendingNightBurstActive = true
            expectingNightFrames = burstCount
            nightFrameList.clear()
            pendingNightOrientation = orientation
            pendingNightExposureNs = targetExpNs
            pendingNightIso = targetIso

            nightTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
            val timeout = Runnable {
                var partialFrames: MutableList<YuvFrameBuffer>? = null
                var ori = 0
                var exp = 0L
                var iso = 0
                synchronized(nightLock) {
                    if (expectingNightFrames > 0) {
                        if (nightFrameList.isNotEmpty()) {
                            partialFrames = ArrayList(nightFrameList)
                        }
                        nightFrameList.clear()
                        expectingNightFrames = 0
                        pendingNightBurstActive = false
                        ori = pendingNightOrientation
                        exp = pendingNightExposureNs
                        iso = pendingNightIso
                        nightTimeoutRunnable = null
                    }
                }
                partialFrames?.let { finalizeAndSaveNightBurst(it, ori, exp, iso) }
            }
            nightTimeoutRunnable = timeout
            cameraHandler?.postDelayed(timeout, 2200L)
        }

        try {
            val requests = List(burstCount) {
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(yr.surface)
                    applyCommonRepeatingSettings(this, profile)
                    set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    if (!profile.isFixedFocus && manualFocusNormalized == null) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    }
                    if (profile.supportsManualSensor && expRange != null && isoRange != null) {
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExpNs)
                        set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                    }
                    // Preserve authentic texture without ISP single-frame smearing or halo sharpening
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                    set(
                        CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                        CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY
                    )
                }.build()
            }

            var startedShown = false
            session.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        timestamp: Long,
                        frameNumber: Long
                    ) {
                        if (!startedShown) {
                            startedShown = true
                            if (prefs.shutterSound) playSound(MediaActionSound.SHUTTER_CLICK)
                            mainHandler.post {
                                listener.onCaptureVisualFeedback()
                                listener.onStatusMessage("Night enhance (${burstCount}x)...")
                            }
                        }
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        val emptyAndFailed = synchronized(nightLock) {
                            expectingNightFrames > 0 && nightFrameList.isEmpty()
                        }
                        if (emptyAndFailed) {
                            synchronized(nightLock) {
                                nightTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
                                nightTimeoutRunnable = null
                                expectingNightFrames = 0
                                pendingNightBurstActive = false
                                nightFrameList.clear()
                            }
                            mainHandler.post { listener.onStatusMessage("Night burst interrupted") }
                        }
                    }
                },
                cameraHandler
            )
        } catch (_: Throwable) {
            synchronized(nightLock) {
                nightTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
                nightTimeoutRunnable = null
                expectingNightFrames = 0
                pendingNightBurstActive = false
                nightFrameList.clear()
            }
            fireSingleStillCapture(profile, session, device, degrees)
        }
    }

    private val onJpegAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
        val bytes = try {
            val buf = image.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally {
            image.close()
        }

        val hdrDoneTriple: Triple<ByteArray, ByteArray, ByteArray>? = synchronized(hdrLock) {
            if (expectingHdrFrames > 0) {
                hdrBufferList.add(bytes)
                if (hdrBufferList.size >= expectingHdrFrames) {
                    val triple = Triple(hdrBufferList[0], hdrBufferList[1], hdrBufferList[2])
                    hdrBufferList.clear()
                    expectingHdrFrames = 0
                    triple
                } else {
                    return@OnImageAvailableListener
                }
            } else {
                null
            }
        }

        if (hdrDoneTriple != null) {
            ioExecutor.execute {
                val fused = HdrFusionProcessor.fuseThreeFramesToJpeg(
                    hdrDoneTriple.first,
                    hdrDoneTriple.second,
                    hdrDoneTriple.third
                ) ?: hdrDoneTriple.second
                val uri = MediaStorage.saveJpegBytesWithExifFrom(context, fused, hdrDoneTriple.second)
                val thumb = MediaStorage.decodeMicroThumbnail(fused)
                mainHandler.post {
                    if (uri != null) {
                        listener.onPhotoSaved(uri, thumb)
                        listener.onStatusMessage("HDR saved")
                    } else {
                        listener.onStatusMessage("Failed saving HDR photo")
                    }
                }
            }
        } else {
            ioExecutor.execute {
                val uri = MediaStorage.saveJpegBytes(context, bytes)
                val thumb = MediaStorage.decodeMicroThumbnail(bytes)
                mainHandler.post {
                    if (uri != null) {
                        listener.onPhotoSaved(uri, thumb)
                    } else {
                        listener.onStatusMessage("Failed saving photo")
                    }
                }
            }
        }
    }

    private val onSnapshotAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
        val bytes = try {
            val buf = image.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally {
            image.close()
        }
        ioExecutor.execute {
            val uri = MediaStorage.saveJpegBytes(context, bytes)
            val thumb = MediaStorage.decodeMicroThumbnail(bytes)
            mainHandler.post {
                if (uri != null) {
                    listener.onPhotoSaved(uri, thumb)
                    listener.onStatusMessage("Snapshot saved")
                }
            }
        }
    }

    private val onRawAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
        var pairedResult: TotalCaptureResult? = null
        var pairedOrientation = 0
        var pairedProfileId: String? = null
        synchronized(rawPairLock) {
            val res = pendingRawResult
            if (res != null) {
                pairedResult = res
                pairedOrientation = pendingRawOrientation
                pairedProfileId = pendingRawProfileId ?: activeProfile?.id
                pendingRawResult = null
                pendingRawImage = null
                pendingRawProfileId = null
            } else {
                runCatching { pendingRawImage?.close() }
                pendingRawImage = image
                return@OnImageAvailableListener
            }
        }
        val res = pairedResult
        val profileId = pairedProfileId
        if (res == null || profileId == null) {
            runCatching { image.close() }
            return@OnImageAvailableListener
        }
        saveRawPair(profileId, res, image, pairedOrientation)
    }

    private fun saveRawPair(
        profileId: String,
        result: TotalCaptureResult,
        image: Image,
        orientation: Int
    ) {
        ioExecutor.execute {
            try {
                val chars = cameraManager.getCameraCharacteristics(profileId)
                MediaStorage.saveRawDng(context, chars, result, image, orientation)
            } catch (_: Throwable) {
            } finally {
                runCatching { image.close() }
            }
        }
    }

    private val onYuvAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
        val isNightBurst = synchronized(nightLock) { expectingNightFrames > 0 }

        if (isNightBurst) {
            val frame = try {
                NightMfnrProcessor.extractYuvFrame(image)
            } finally {
                runCatching { image.close() }
            }
            var readyFrames: MutableList<YuvFrameBuffer>? = null
            var ori = 0
            var exp = 0L
            var iso = 0
            synchronized(nightLock) {
                if (expectingNightFrames > 0) {
                    if (frame != null) {
                        nightFrameList.add(frame)
                    }
                    if (frame == null || nightFrameList.size >= expectingNightFrames) {
                        if (nightFrameList.isNotEmpty()) {
                            readyFrames = ArrayList(nightFrameList)
                        }
                        nightFrameList.clear()
                        expectingNightFrames = 0
                        pendingNightBurstActive = false
                        ori = pendingNightOrientation
                        exp = pendingNightExposureNs
                        iso = pendingNightIso
                        nightTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
                        nightTimeoutRunnable = null
                    }
                }
            }
            readyFrames?.let { frames ->
                finalizeAndSaveNightBurst(frames, ori, exp, iso)
            }
            return@OnImageAvailableListener
        }

        val ori = pendingYuvOrientation
        val exp = pendingYuvExposureNs
        val iso = pendingYuvIso
        ioExecutor.execute {
            val jpegBytes = try {
                MediaStorage.yuv420888ToJpegBytes(image, 96)
            } finally {
                runCatching { image.close() }
            }
            if (jpegBytes == null) {
                mainHandler.post { listener.onStatusMessage("YUV encode failed") }
                return@execute
            }
            val uri = MediaStorage.saveYuvJpegBytesWithExif(context, jpegBytes, ori, exp, iso)
            val thumb = MediaStorage.decodeMicroThumbnail(jpegBytes, 128, ori.toFloat())
            mainHandler.post {
                if (uri != null) {
                    listener.onPhotoSaved(uri, thumb)
                } else {
                    listener.onStatusMessage("Failed saving YUV photo")
                }
            }
        }
    }

    private fun finalizeAndSaveNightBurst(
        frames: MutableList<YuvFrameBuffer>,
        ori: Int,
        exp: Long,
        iso: Int
    ) {
        if (frames.isEmpty()) return
        ioExecutor.execute {
            val frameCount = frames.size
            val fallbackBest = frames.maxByOrNull { it.sharpnessScore }
            val mergedBytes = try {
                NightMfnrProcessor.processBurstToJpeg(frames, iso, 96)
            } catch (_: OutOfMemoryError) {
                frames.clear()
                fallbackBest?.let { NightMfnrProcessor.processBurstToJpeg(mutableListOf(it), iso, 96) }
            } catch (_: Throwable) {
                fallbackBest?.let { NightMfnrProcessor.processBurstToJpeg(mutableListOf(it), iso, 96) }
            }
            // Drop raw burst YUV buffers immediately before MediaStore & EXIF I/O
            frames.clear()
            if (mergedBytes == null) {
                mainHandler.post { listener.onStatusMessage("Night save failed") }
                return@execute
            }
            val uri = MediaStorage.saveYuvJpegBytesWithExif(context, mergedBytes, ori, exp, iso)
            val thumb = MediaStorage.decodeMicroThumbnail(mergedBytes, 128, ori.toFloat())
            mainHandler.post {
                if (uri != null) {
                    listener.onPhotoSaved(uri, thumb)
                    listener.onStatusMessage(
                        if (frameCount > 1) "Night enhanced (${frameCount}x)" else "Photo saved"
                    )
                } else {
                    listener.onStatusMessage("Failed saving night photo")
                }
            }
        }
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (session === captureSession && awaitingFirstPreviewFrame) {
                awaitingFirstPreviewFrame = false
                val gen = modeSessionGeneration
                mainHandler.post { listener.onFirstPreviewFrame(gen) }
            }

            val af = result.get(CaptureResult.CONTROL_AF_STATE)
            if (af != null) lastAfState = af
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            if (ae != null) lastAeState = ae
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            if (exp != null && exp > 0L) lastExposureNs = exp
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            if (iso != null && iso > 0) lastIso = iso

            val reqAeMode = request.get(CaptureRequest.CONTROL_AE_MODE)
            if (reqAeMode != CaptureRequest.CONTROL_AE_MODE_OFF) {
                if (exp != null && exp > 0L) lastAeConvergedExposureNs = exp
                if (iso != null && iso > 0) lastAeConvergedIso = iso
            }

            if (pendingCaptureAfterFocus) {
                val afReady = lastAfState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    lastAfState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED ||
                    lastAfState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                    lastAfState == CaptureResult.CONTROL_AF_STATE_INACTIVE
                val aeReady = lastAeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    lastAeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                if (afReady && aeReady) {
                    pendingCaptureAfterFocus = false
                    pendingFocusTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
                    val profile = activeProfile ?: return
                    val dev = cameraDevice ?: return
                    dispatchStillOrNightCapture(profile, session, dev, pendingCaptureDegrees)
                }
            }

            if (prefs.telemetryEnabled) {
                val now = System.currentTimeMillis()
                if (now - lastTelemetryPushMs >= 200L) {
                    lastTelemetryPushMs = now
                    val profile = activeProfile ?: return
                    val text = buildTelemetryString(profile)
                    mainHandler.post { listener.onTelemetryUpdated(text) }
                }
            }
        }
    }

    private fun buildTelemetryString(profile: CameraProfile): String {
        val displayedPair = if (activeMode == CaptureMode.PHOTO &&
            prefs.shutterMode == ShutterMode.FAST &&
            profile.supportsManualSensor
        ) {
            ExposureMath.computeFastShutterPair(
                lastExposureNs,
                lastIso,
                prefs.fastShutterCeilingNs,
                profile.exposureTimeRangeNs,
                profile.isoRange,
                prefs.fastMaxIso
            ) ?: ExposurePair(lastExposureNs, lastIso)
        } else if (isProManualActive() && profile.supportsManualSensor && (proShutterNs != null || proIso != null)) {
            resolveProExposurePair(profile)
        } else {
            ExposurePair(lastExposureNs, lastIso)
        }
        val ssStr = ExposureMath.formatShutterSpeed(displayedPair.exposureNs)
        val resTag = if (activeMode == CaptureMode.VIDEO) {
            "${prefs.videoHeight}p${prefs.videoFps}"
        } else {
            val mp = ((photoSize.width * photoSize.height) / 1_000_000.0).roundToInt()
            if (useYuvPhotoCapture) "${mp}MP HD" else "${mp}MP"
        }
        val nightTag = if (isNightMfnrArmed(profile)) " · NIGHT" else ""
        return "$ssStr · ISO ${displayedPair.iso} · $resTag$nightTag"
    }

    private fun playSound(soundType: Int) {
        if (isDestroyed) return
        soundExecutor.execute {
            runCatching {
                val s = shutterSound ?: MediaActionSound().also { shutterSound = it }
                s.play(soundType)
            }
        }
    }

    private fun closeSessionOnly() {
        synchronized(hdrLock) {
            expectingHdrFrames = 0
            hdrBufferList.clear()
        }
        synchronized(nightLock) {
            nightTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
            nightTimeoutRunnable = null
            expectingNightFrames = 0
            pendingNightBurstActive = false
            nightFrameList.clear()
        }
        synchronized(rawPairLock) {
            runCatching { pendingRawImage?.close() }
            pendingRawImage = null
            pendingRawResult = null
            pendingRawProfileId = null
        }
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { jpegReader?.close() }
        jpegReader = null
        runCatching { yuvReader?.close() }
        yuvReader = null
        runCatching { rawReader?.close() }
        rawReader = null
        runCatching { snapshotReader?.close() }
        snapshotReader = null
    }

    private fun closeSpecificDeviceAsync(camera: CameraDevice) {
        closingCameraDevice = camera
        closeTimeoutRunnable?.let { cameraHandler?.removeCallbacks(it) }
        val timeout = Runnable {
            if (closingCameraDevice === camera) {
                closingCameraDevice = null
                if (isStarted && !isDestroyed && cameraDevice == null && !openingInFlight &&
                    previewSurface?.isValid == true &&
                    expectedPreviewSize != null &&
                    confirmedSurfaceSize == expectedPreviewSize
                ) {
                    openCameraInternal()
                }
            }
        }
        closeTimeoutRunnable = timeout
        cameraHandler?.postDelayed(timeout, 550L)
        runCatching { camera.close() }
    }

    private fun closeCameraDeviceAsync() {
        closeSessionOnly()
        val dev = cameraDevice ?: return
        cameraDevice = null
        closeSpecificDeviceAsync(dev)
    }

    private fun startBackgroundThread() {
        if (cameraThread != null) return
        val thread = HandlerThread("SwiftCam-Camera", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        cameraThread = thread
        val handler = Handler(thread.looper)
        cameraHandler = handler
        cameraExecutor = Executor { runnable -> handler.post(runnable) }
    }
}
