package com.swiftcam.vivo.data

import android.content.Context
import android.content.SharedPreferences

enum class CaptureMode { PHOTO, VIDEO }

enum class ShutterMode { AUTO, FAST, PRO }

enum class FlashState { OFF, AUTO, ON, TORCH }

enum class QualityProfile(val label: String) {
    CRISP_NATURAL("Natural & Crisp (Adaptive NR)"),
    HIGH_DENOISE("Clean Denoise (HQ NR)"),
    RAW_GRAIN("Minimal NR (Zero Smudge)")
}

enum class HdrEngine(val label: String) {
    AUTO_BEST("Auto (HAL / 3-Frame Fusion)"),
    FUSION_3FRAME("3-Frame Exposure Fusion")
}

enum class VideoCodecOption(val label: String) {
    H264("H.264 AVC (Compatible)"),
    HEVC("H.265 HEVC (Compact)")
}

enum class VolumeKeyAction(val label: String) {
    SHUTTER("Shutter / Record"),
    ZOOM("Zoom Step"),
    SYSTEM("System Volume")
}

enum class GalleryAppOption(val label: String, val packageName: String?) {
    AUTO("System Default", null),
    GOOGLE_PHOTOS("Google Photos", "com.google.android.apps.photos"),
    VIVO_GALLERY("Vivo Album", "com.vivo.gallery")
}

class CameraPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("swiftcam_prefs", Context.MODE_PRIVATE)

    var shutterMode: ShutterMode
        get() = runCatching {
            ShutterMode.valueOf(prefs.getString("shutter_mode", ShutterMode.AUTO.name)!!)
        }.getOrDefault(ShutterMode.AUTO)
        set(value) = prefs.edit().putString("shutter_mode", value.name).apply()

    var videoProMode: Boolean
        get() = prefs.getBoolean("video_pro_mode", false)
        set(value) = prefs.edit().putBoolean("video_pro_mode", value).apply()

    var fastShutterCeilingNs: Long
        get() = prefs.getLong("fast_shutter_ceiling_ns", 5_000_000L) // 1/200s default
        set(value) = prefs.edit().putLong("fast_shutter_ceiling_ns", value).apply()

    var fastMaxIso: Int
        get() = prefs.getInt("fast_max_iso", 1600)
        set(value) = prefs.edit().putInt("fast_max_iso", value).apply()

    var hdrEnabled: Boolean
        get() = prefs.getBoolean("hdr_enabled", false) // OFF by default per user requirement
        set(value) = prefs.edit().putBoolean("hdr_enabled", value).apply()

    var hdrEngine: HdrEngine
        get() = runCatching {
            HdrEngine.valueOf(prefs.getString("hdr_engine", HdrEngine.AUTO_BEST.name)!!)
        }.getOrDefault(HdrEngine.AUTO_BEST)
        set(value) = prefs.edit().putString("hdr_engine", value.name).apply()

    var qualityProfile: QualityProfile
        get() = runCatching {
            QualityProfile.valueOf(
                prefs.getString("quality_profile", QualityProfile.CRISP_NATURAL.name)!!
            )
        }.getOrDefault(QualityProfile.CRISP_NATURAL)
        set(value) = prefs.edit().putString("quality_profile", value.name).apply()

    var photoSizeKey: String
        get() = prefs.getString("photo_size_key", "AUTO_BINNED") ?: "AUTO_BINNED"
        set(value) = prefs.edit().putString("photo_size_key", value).apply()

    var saveRawDng: Boolean
        get() = prefs.getBoolean("save_raw_dng", false)
        set(value) = prefs.edit().putBoolean("save_raw_dng", value).apply()

    var videoWidth: Int
        get() = prefs.getInt("video_width", 1920)
        set(value) = prefs.edit().putInt("video_width", value).apply()

    var videoHeight: Int
        get() = prefs.getInt("video_height", 1080)
        set(value) = prefs.edit().putInt("video_height", value).apply()

    var videoFps: Int
        get() = prefs.getInt("video_fps", 30)
        set(value) = prefs.edit().putInt("video_fps", value).apply()

    var videoCodec: VideoCodecOption
        get() = runCatching {
            VideoCodecOption.valueOf(
                prefs.getString("video_codec", VideoCodecOption.H264.name)!!
            )
        }.getOrDefault(VideoCodecOption.H264)
        set(value) = prefs.edit().putString("video_codec", value.name).apply()

    var videoBitrateMbps: Int
        get() = prefs.getInt("video_bitrate_mbps", 16)
        set(value) = prefs.edit().putInt("video_bitrate_mbps", value).apply()

    var eisEnabled: Boolean
        get() = prefs.getBoolean("eis_enabled", true)
        set(value) = prefs.edit().putBoolean("eis_enabled", value).apply()

    var recordAudio: Boolean
        get() = prefs.getBoolean("record_audio", true)
        set(value) = prefs.edit().putBoolean("record_audio", value).apply()

    var gridEnabled: Boolean
        get() = prefs.getBoolean("grid_enabled", false)
        set(value) = prefs.edit().putBoolean("grid_enabled", value).apply()

    var levelEnabled: Boolean
        get() = prefs.getBoolean("level_enabled", false)
        set(value) = prefs.edit().putBoolean("level_enabled", value).apply()

    var telemetryEnabled: Boolean
        get() = prefs.getBoolean("telemetry_enabled", true)
        set(value) = prefs.edit().putBoolean("telemetry_enabled", value).apply()

    var shutterSound: Boolean
        get() = prefs.getBoolean("shutter_sound", false)
        set(value) = prefs.edit().putBoolean("shutter_sound", value).apply()

    var showExtraLenses: Boolean
        get() = prefs.getBoolean("show_extra_lenses", false)
        set(value) = prefs.edit().putBoolean("show_extra_lenses", value).apply()

    var volumeKeyAction: VolumeKeyAction
        get() = runCatching {
            VolumeKeyAction.valueOf(
                prefs.getString("volume_key_action", VolumeKeyAction.SHUTTER.name)!!
            )
        }.getOrDefault(VolumeKeyAction.SHUTTER)
        set(value) = prefs.edit().putString("volume_key_action", value.name).apply()

    var galleryApp: GalleryAppOption
        get() = runCatching {
            GalleryAppOption.valueOf(
                prefs.getString("gallery_app", GalleryAppOption.AUTO.name)!!
            )
        }.getOrDefault(GalleryAppOption.AUTO)
        set(value) = prefs.edit().putString("gallery_app", value.name).apply()

    var nightMfnrEnabled: Boolean
        get() = prefs.getBoolean("night_mfnr_enabled", true)
        set(value) = prefs.edit().putBoolean("night_mfnr_enabled", value).apply()

    var nightMfnrIsoThreshold: Int
        get() = prefs.getInt("night_mfnr_iso_threshold", 600)
        set(value) = prefs.edit().putInt("night_mfnr_iso_threshold", value).apply()

    var nightMfnrFrames: Int
        get() = prefs.getInt("night_mfnr_frames", 5).coerceIn(4, 6)
        set(value) = prefs.edit().putInt("night_mfnr_frames", value.coerceIn(4, 6)).apply()
}
