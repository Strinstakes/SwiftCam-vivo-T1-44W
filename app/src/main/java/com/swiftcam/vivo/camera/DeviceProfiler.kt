package com.swiftcam.vivo.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.SurfaceHolder
import kotlin.math.abs

data class CameraProfile(
    val id: String,
    val label: String,
    val lensFacing: Int,
    val sensorOrientation: Int,
    val hardwareLevel: Int,
    val activeArraySize: Rect,
    val pixelArraySize: Size?,
    val hasFlash: Boolean,
    val isFixedFocus: Boolean,
    val minFocusDistance: Float,
    val supportsManualSensor: Boolean,
    val supportsRaw: Boolean,
    val supportsStreamUseCase: Boolean,
    val supportsZslKey: Boolean,
    val supportsVideoStabilization: Boolean,
    val supportsPreviewStabilization: Boolean,
    val supportsSceneHdr: Boolean,
    val supportsExtensionHdr: Boolean,
    val zoomRange: Range<Float>,
    val isoRange: Range<Int>?,
    val exposureTimeRangeNs: Range<Long>?,
    val evRange: Range<Int>,
    val evStep: Rational,
    val jpegSizes: List<Size>,
    val highResJpegSizes: List<Size>,
    val yuvSizes: List<Size>,
    val maxRawSize: Size?,
    val defaultBinnedPhotoSize: Size,
    val previewSizes: List<Size>,
    val videoSizes: List<Size>,
    val availableFpsRanges: List<Range<Int>>,
    val best30FpsRange: Range<Int>?,
    val photoAutoFpsRange: Range<Int>?,
    val best60FpsRange: Range<Int>?
) {
    /**
     * If the HAL caps ImageFormat.JPEG (e.g. 8MP) while exposing a genuinely larger 4:3 YUV_420_888
     * stream (e.g. 12MP/16MP), return that YUV size so users can optionally capture high-res YUV HD.
     */
    fun getHighResYuvFallbackSize(): Size? {
        val maxJpegArea = jpegSizes.maxOfOrNull { it.width * it.height } ?: 0
        if (maxJpegArea <= 0) return null
        val yuv4by3 = yuvSizes.filter {
            val ratio = it.width.toDouble() / it.height.toDouble()
            abs(ratio - (4.0 / 3.0)) < 0.08
        }
        val candidate = (yuv4by3.ifEmpty { yuvSizes })
            .filter { it.width * it.height <= 22_000_000 } // keep fast non-remosaic ceiling
            .maxByOrNull { it.width * it.height }
            ?: return null
        return if (candidate.width * candidate.height >= (maxJpegArea * 1.25)) candidate else null
    }
}

class DeviceProfiler(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val profiles: List<CameraProfile> = enumerateAll()

    fun getPrimaryBack(): CameraProfile? =
        profiles.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK }

    fun getPrimaryFront(): CameraProfile? =
        profiles.firstOrNull { it.lensFacing == CameraCharacteristics.LENS_FACING_FRONT }

    fun getById(id: String): CameraProfile? = profiles.firstOrNull { it.id == id }

    fun getSelectableCameras(includeExtraRearLenses: Boolean): List<CameraProfile> {
        if (includeExtraRearLenses) return profiles
        val list = mutableListOf<CameraProfile>()
        getPrimaryBack()?.let { list.add(it) }
        getPrimaryFront()?.let { list.add(it) }
        return list
    }

    fun getRearCameraCount(): Int =
        profiles.count { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK }

    fun buildDiagnosticsSummary(): String {
        val sb = StringBuilder()
        sb.append("Device: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
            .append(" (Android ").append(Build.VERSION.RELEASE).append(" / API ")
            .append(Build.VERSION.SDK_INT).append(")\n")
        profiles.forEach { p ->
            val facing = when (p.lensFacing) {
                CameraCharacteristics.LENS_FACING_BACK -> "Rear"
                CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                else -> "External"
            }
            sb.append("\n[Cam ").append(p.id).append(" · ").append(facing).append("]\n")
            sb.append("• Hardware Level: ").append(ExposureMath.hardwareLevelName(p.hardwareLevel)).append("\n")
            sb.append("• Default Photo: ").append(p.defaultBinnedPhotoSize.width).append("x")
                .append(p.defaultBinnedPhotoSize.height).append(" (Binned)\n")
            val maxJpeg = p.jpegSizes.maxByOrNull { it.width * it.height }
            if (maxJpeg != null) {
                sb.append("• Max JPEG: ").append(maxJpeg.width).append("x").append(maxJpeg.height).append("\n")
            }
            p.highResJpegSizes.maxByOrNull { it.width * it.height }?.let { hr ->
                sb.append("• HighRes JPEG: ").append(hr.width).append("x").append(hr.height).append("\n")
            }
            p.yuvSizes.maxByOrNull { it.width * it.height }?.let { yuv ->
                sb.append("• Max YUV: ").append(yuv.width).append("x").append(yuv.height).append("\n")
            }
            p.maxRawSize?.let { raw ->
                sb.append("• Max RAW: ").append(raw.width).append("x").append(raw.height).append("\n")
            }
            p.pixelArraySize?.let { px ->
                sb.append("• Pixel Array: ").append(px.width).append("x").append(px.height).append("\n")
            }
            sb.append("• Manual Shutter/ISO: ").append(if (p.supportsManualSensor) "Yes" else "No")
                .append(" | RAW DNG: ").append(if (p.supportsRaw) "Yes" else "No").append("\n")
            sb.append("• EIS: ").append(if (p.supportsVideoStabilization) "Yes" else "No")
                .append(" | Preview EIS: ").append(if (p.supportsPreviewStabilization) "Yes" else "No").append("\n")
            sb.append("• HDR Scene: ").append(if (p.supportsSceneHdr) "Yes" else "No")
                .append(" | Vendor Ext HDR: ").append(if (p.supportsExtensionHdr) "Yes" else "No").append("\n")
            p.exposureTimeRangeNs?.let {
                sb.append("• Shutter Range: ").append(ExposureMath.formatShutterSpeed(it.lower))
                    .append(" .. ").append(ExposureMath.formatShutterSpeed(it.upper)).append("\n")
            }
            p.isoRange?.let {
                sb.append("• ISO Range: ").append(it.lower).append(" .. ").append(it.upper).append("\n")
            }
            if (p.availableFpsRanges.isNotEmpty()) {
                val fpsSummary = p.availableFpsRanges.joinToString(", ") { "[${it.lower},${it.upper}]" }
                sb.append("• FPS Ranges: ").append(fpsSummary).append("\n")
            }
        }
        return sb.toString().trim()
    }

    private fun enumerateAll(): List<CameraProfile> {
        val out = mutableListOf<CameraProfile>()
        val ids = runCatching { cameraManager.cameraIdList }.getOrDefault(emptyArray())
        for (id in ids) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue

            val facing = chars.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
            val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: Rect(0, 0, 4000, 3000)
            val pixelArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val isFixedFocus = minFocusDist <= 0f

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val supportsManual = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            val supportsRaw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val supportsStreamUseCase = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE)

            val requestKeys = runCatching { chars.availableCaptureRequestKeys }.getOrDefault(emptyList())
            val supportsZslKey = requestKeys.contains(CaptureRequest.CONTROL_ENABLE_ZSL)

            val stabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                ?: IntArray(0)
            val supportsEis = stabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            val supportsPreviewStab = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                stabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)

            val sceneModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                ?: IntArray(0)
            val supportsSceneHdr = sceneModes.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR)

            val supportsExtHdr = runCatching {
                val extChars = cameraManager.getCameraExtensionCharacteristics(id)
                extChars.supportedExtensions.contains(CameraExtensionCharacteristics.EXTENSION_HDR)
            }.getOrDefault(false)

            val zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                ?: Range(1.0f, (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f).coerceAtLeast(1.0f))

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
            val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)

            val stdJpeg = map.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
            val highResJpeg = runCatching {
                map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
            }.getOrDefault(emptyList())

            val jpegSizes = (stdJpeg + highResJpeg)
                .distinctBy { it.width to it.height }
                .sortedByDescending { it.width * it.height }

            val yuvStd = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
            val yuvHighRes = runCatching {
                map.getHighResolutionOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
            }.getOrDefault(emptyList())
            val yuvSizes = (yuvStd + yuvHighRes)
                .distinctBy { it.width to it.height }
                .sortedByDescending { it.width * it.height }

            val maxRawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)
                ?.maxByOrNull { it.width * it.height }

            val defaultBinned = ExposureMath.chooseDefaultBinnedPhotoSize(jpegSizes)

            val previewSizes = (map.getOutputSizes(SurfaceHolder::class.java)?.toList() ?: emptyList())
                .sortedByDescending { it.width * it.height }

            val videoSizes = (map.getOutputSizes(MediaRecorder::class.java)?.toList() ?: emptyList())
                .filter {
                    val ratio = it.width.toDouble() / it.height.toDouble()
                    abs(ratio - (16.0 / 9.0)) < 0.08 && it.width <= 1920 && it.height <= 1080
                }
                .sortedByDescending { it.width * it.height }

            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val best30 = ExposureMath.chooseBestFpsRange(fpsRanges, 30)
            val photoAutoFps = ExposureMath.chooseAutoPhotoFpsRange(fpsRanges)
            val best60 = fpsRanges?.firstOrNull { it.lower == 60 && it.upper == 60 }
                ?: fpsRanges?.firstOrNull { it.upper == 60 && it.lower >= 30 }

            val label = when {
                facing == CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                out.none { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK } -> "Main"
                else -> "Aux $id"
            }

            out.add(
                CameraProfile(
                    id = id,
                    label = label,
                    lensFacing = facing,
                    sensorOrientation = sensorOrientation,
                    hardwareLevel = hwLevel,
                    activeArraySize = activeArray,
                    pixelArraySize = pixelArraySize,
                    hasFlash = hasFlash,
                    isFixedFocus = isFixedFocus,
                    minFocusDistance = minFocusDist,
                    supportsManualSensor = supportsManual,
                    supportsRaw = supportsRaw,
                    supportsStreamUseCase = supportsStreamUseCase,
                    supportsZslKey = supportsZslKey,
                    supportsVideoStabilization = supportsEis,
                    supportsPreviewStabilization = supportsPreviewStab,
                    supportsSceneHdr = supportsSceneHdr,
                    supportsExtensionHdr = supportsExtHdr,
                    zoomRange = zoomRange,
                    isoRange = isoRange,
                    exposureTimeRangeNs = expRange,
                    evRange = evRange,
                    evStep = evStep,
                    jpegSizes = jpegSizes,
                    highResJpegSizes = highResJpeg.sortedByDescending { it.width * it.height },
                    yuvSizes = yuvSizes,
                    maxRawSize = maxRawSize,
                    defaultBinnedPhotoSize = defaultBinned,
                    previewSizes = previewSizes,
                    videoSizes = videoSizes,
                    availableFpsRanges = fpsRanges?.toList() ?: emptyList(),
                    best30FpsRange = best30,
                    photoAutoFpsRange = photoAutoFps,
                    best60FpsRange = best60
                )
            )
        }
        return out
    }
}
