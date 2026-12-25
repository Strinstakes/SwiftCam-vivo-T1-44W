package com.swiftcam.vivo.camera

import android.content.Context
import android.media.MediaCodec
import android.media.MediaRecorder
import android.net.Uri
import android.view.Surface
import com.swiftcam.vivo.storage.MediaStorage
import com.swiftcam.vivo.storage.PendingMediaTarget

data class VideoConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val useHevc: Boolean,
    val recordAudio: Boolean,
    val orientationHint: Int
)

/**
 * Pre-warmed VideoRecorderEngine designed to eliminate the 2-3 second video start lag:
 * - Allocates MediaCodec persistent input surface + prepares MediaRecorder BEFORE user taps Record.
 * - Includes the surface in the active CameraCaptureSession upfront so tapping Record requires
 *   zero session rebuild and zero cold codec/audio initialization.
 */
class VideoRecorderEngine(private val context: Context) {

    enum class State { IDLE, PREPARED, RECORDING, PAUSED }

    @Volatile
    var state: State = State.IDLE
        private set

    var usePersistentSurface: Boolean = true
        private set

    private var persistentSurface: Surface? = null
    private var mediaRecorder: MediaRecorder? = null
    private var pendingTarget: PendingMediaTarget? = null
    private var activeConfig: VideoConfig? = null

    fun ensurePrepared(config: VideoConfig): Surface? {
        if (state == State.RECORDING || state == State.PAUSED) {
            return getRecorderSurface()
        }
        val existing = activeConfig
        if (state == State.PREPARED && existing == config && mediaRecorder != null) {
            return getRecorderSurface()
        }

        discardIdleRecorder()

        if (usePersistentSurface && persistentSurface == null) {
            persistentSurface = runCatching { MediaCodec.createPersistentInputSurface() }.getOrNull()
            if (persistentSurface == null) {
                usePersistentSurface = false
            }
        }

        val target = MediaStorage.createPendingVideoTarget(context) ?: return null
        val recorder = MediaRecorder(context)

        try {
            if (config.recordAudio) {
                recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setOutputFile(target.pfd.fileDescriptor)
            recorder.setVideoEncodingBitRate(config.bitrateBps)
            recorder.setVideoFrameRate(config.fps)
            recorder.setVideoSize(config.width, config.height)
            recorder.setVideoEncoder(
                if (config.useHevc) MediaRecorder.VideoEncoder.HEVC
                else MediaRecorder.VideoEncoder.H264
            )
            if (config.recordAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioEncodingBitRate(192_000)
                recorder.setAudioSamplingRate(48_000)
                recorder.setAudioChannels(1)
            }
            recorder.setOrientationHint(config.orientationHint)
            if (usePersistentSurface) {
                persistentSurface?.let { recorder.setInputSurface(it) }
            }
            recorder.prepare()

            mediaRecorder = recorder
            pendingTarget = target
            activeConfig = config
            state = State.PREPARED
            return getRecorderSurface()
        } catch (_: Throwable) {
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            MediaStorage.discardPendingVideo(context, target)

            // Fallback once without persistent surface if HAL rejected it
            if (usePersistentSurface) {
                usePersistentSurface = false
                releasePersistentSurface()
                return ensurePrepared(config)
            }
            state = State.IDLE
            return null
        }
    }

    fun getRecorderSurface(): Surface? {
        return if (usePersistentSurface) {
            persistentSurface
        } else {
            runCatching { mediaRecorder?.surface }.getOrNull()
        }
    }

    fun startPrepared(): Boolean {
        val recorder = mediaRecorder ?: return false
        if (state != State.PREPARED) return false
        return try {
            recorder.start()
            state = State.RECORDING
            true
        } catch (_: Throwable) {
            discardIdleRecorder()
            false
        }
    }

    fun pauseRecording(): Boolean {
        if (state != State.RECORDING) return false
        return runCatching {
            mediaRecorder?.pause()
            state = State.PAUSED
            true
        }.getOrDefault(false)
    }

    fun resumeRecording(): Boolean {
        if (state != State.PAUSED) return false
        return runCatching {
            mediaRecorder?.resume()
            state = State.RECORDING
            true
        }.getOrDefault(false)
    }

    /**
     * Stops recording and returns the finalized MediaStore Uri (or null if clip was too short/aborted).
     */
    fun stopRecording(): Uri? {
        val recorder = mediaRecorder
        val target = pendingTarget
        mediaRecorder = null
        pendingTarget = null
        activeConfig = null
        val wasActive = (state == State.RECORDING || state == State.PAUSED)
        state = State.IDLE

        if (recorder == null || target == null || !wasActive) {
            runCatching { recorder?.release() }
            MediaStorage.discardPendingVideo(context, target)
            return null
        }

        return try {
            recorder.stop()
            recorder.reset()
            recorder.release()
            MediaStorage.finalizePendingVideo(context, target)
        } catch (_: Throwable) {
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            MediaStorage.discardPendingVideo(context, target)
            null
        }
    }

    fun disablePersistentSurfaceFallback() {
        usePersistentSurface = false
        discardIdleRecorder()
        releasePersistentSurface()
    }

    fun discardIdleRecorder() {
        if (state == State.RECORDING || state == State.PAUSED) return
        val recorder = mediaRecorder
        val target = pendingTarget
        mediaRecorder = null
        pendingTarget = null
        activeConfig = null
        state = State.IDLE
        runCatching {
            recorder?.reset()
            recorder?.release()
        }
        MediaStorage.discardPendingVideo(context, target)
    }

    fun releaseAll(): Uri? {
        val savedUri = if (state == State.RECORDING || state == State.PAUSED) {
            stopRecording()
        } else {
            discardIdleRecorder()
            null
        }
        releasePersistentSurface()
        return savedUri
    }

    private fun releasePersistentSurface() {
        runCatching { persistentSurface?.release() }
        persistentSurface = null
    }
}
