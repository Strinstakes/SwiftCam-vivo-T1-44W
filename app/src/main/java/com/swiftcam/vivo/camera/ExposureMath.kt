package com.swiftcam.vivo.camera

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.MeteringRectangle
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class ExposurePair(
    val exposureNs: Long,
    val iso: Int
)

data class PxSize(
    val width: Int,
    val height: Int
)

object ExposureMath {

    /**
     * Shutter-priority auto-ISO calculation for Action / Fast Shutter mode.
     * Preserves scene brightness from current AE metering while enforcing <= [shutterCeilingNs]
     * whenever the sensor ISO ceiling allows it.
     */
    fun computeFastShutterPair(
        currentExposureNs: Long,
        currentIso: Int,
        shutterCeilingNs: Long,
        exposureRangeNs: Range<Long>?,
        isoRange: Range<Int>?,
        maxSafeIso: Int
    ): ExposurePair? {
        if (exposureRangeNs == null || isoRange == null) return null
        return computeFastShutterValues(
            currentExposureNs = currentExposureNs,
            currentIso = currentIso,
            shutterCeilingNs = shutterCeilingNs,
            minExpNs = exposureRangeNs.lower,
            maxExpNs = exposureRangeNs.upper,
            minIso = isoRange.lower,
            maxIso = isoRange.upper,
            maxSafeIso = maxSafeIso
        )
    }

    fun computeFastShutterValues(
        currentExposureNs: Long,
        currentIso: Int,
        shutterCeilingNs: Long,
        minExpNs: Long,
        maxExpNs: Long,
        minIso: Int,
        maxIso: Int,
        maxSafeIso: Int
    ): ExposurePair? {
        if (currentExposureNs <= 0L || currentIso <= 0) return null
        if (maxExpNs < minExpNs || maxIso < minIso) return null

        val hardMaxIso = minOf(maxIso, maxSafeIso).coerceAtLeast(minIso)
        val desiredFastExp = shutterCeilingNs.coerceIn(minExpNs, maxExpNs)
        if (currentExposureNs <= desiredFastExp) {
            // Scene is already fast enough (bright daylight) — keep exposure snappy & low ISO.
            return ExposurePair(
                exposureNs = currentExposureNs.coerceIn(minExpNs, maxExpNs),
                iso = currentIso.coerceIn(minIso, hardMaxIso)
            )
        }

        // Compute target ISO required to keep equivalent EV at the faster shutter speed
        val totalExposureProduct = currentExposureNs.toDouble() * currentIso.toDouble()
        val rawNeededIso = (totalExposureProduct / desiredFastExp.toDouble()).roundToInt()

        return if (rawNeededIso <= hardMaxIso) {
            ExposurePair(
                exposureNs = desiredFastExp,
                iso = rawNeededIso.coerceIn(minIso, hardMaxIso)
            )
        } else {
            // Scene is too dark even at maxSafeIso: clamp ISO at maxSafeIso and lengthen shutter
            // just enough to avoid pitch-black underexposure while still keeping it as fast as possible.
            val balancedExp = (totalExposureProduct / hardMaxIso.toDouble()).toLong()
                .coerceIn(desiredFastExp, maxExpNs)
            ExposurePair(
                exposureNs = balancedExp,
                iso = hardMaxIso
            )
        }
    }

    /**
     * Given a converged AE reference (refExposureNs, refIso) and a manual target shutter speed,
     * solves for the ISO that maintains equivalent EV brightness within minIso..maxIso.
     */
    fun computeMatchedIsoForShutter(
        refExposureNs: Long,
        refIso: Int,
        targetShutterNs: Long,
        minIso: Int,
        maxIso: Int
    ): Int {
        if (refExposureNs <= 0L || refIso <= 0 || targetShutterNs <= 0L) {
            return refIso.coerceIn(minIso, maxOf(minIso, maxIso))
        }
        val product = refExposureNs.toDouble() * refIso.toDouble()
        return (product / targetShutterNs.toDouble()).roundToInt().coerceIn(minIso, maxOf(minIso, maxIso))
    }

    /**
     * Given a converged AE reference (refExposureNs, refIso) and a manual target ISO,
     * solves for the shutter speed that maintains equivalent EV brightness within minExpNs..maxExpNs.
     */
    fun computeMatchedShutterForIso(
        refExposureNs: Long,
        refIso: Int,
        targetIso: Int,
        minExpNs: Long,
        maxExpNs: Long
    ): Long {
        if (refExposureNs <= 0L || refIso <= 0 || targetIso <= 0) {
            return refExposureNs.coerceIn(minExpNs, maxOf(minExpNs, maxExpNs))
        }
        val product = refExposureNs.toDouble() * refIso.toDouble()
        return (product / targetIso.toDouble()).toLong().coerceIn(minExpNs, maxOf(minExpNs, maxExpNs))
    }

    /**
     * Converts device rotation + sensor orientation into JPEG EXIF orientation degrees.
     * Matches official Android Camera2 formula.
     */
    fun computeJpegOrientation(
        sensorOrientation: Int,
        deviceDegrees: Int,
        isFrontFacing: Boolean
    ): Int {
        val snapped = ((deviceDegrees + 45) / 90 * 90) % 360
        return if (isFrontFacing) {
            (sensorOrientation - snapped + 360) % 360
        } else {
            (sensorOrientation + snapped) % 360
        }
    }

    /**
     * Converts device rotation + sensor orientation into MediaRecorder orientation hint.
     */
    fun computeVideoOrientationHint(
        sensorOrientation: Int,
        deviceDegrees: Int,
        isFrontFacing: Boolean
    ): Int {
        return computeJpegOrientation(sensorOrientation, deviceDegrees, isFrontFacing)
    }

    /**
     * Selects optimal 4:3 Tetrapixel binned photo size (around 12MP–16MP on 50MP S5KJN1),
     * or best native 4:3 resolution when HAL caps output sizes (e.g. 3264x2448 / 2304x1728),
     * avoiding slow 50MP software remosaic unless explicitly requested.
     */
    fun chooseDefaultBinnedPhotoSize(sizes: List<Size>): Size {
        val chosen = chooseDefaultBinnedPxSize(sizes.map { PxSize(it.width, it.height) })
        return Size(chosen.width, chosen.height)
    }

    fun chooseDefaultBinnedPxSize(sizes: List<PxSize>): PxSize {
        if (sizes.isEmpty()) return PxSize(4000, 3000)
        val fourByThree = sizes.filter {
            val ratio = it.width.toDouble() / it.height.toDouble()
            abs(ratio - (4.0 / 3.0)) < 0.08
        }
        val pool = if (fourByThree.isNotEmpty()) fourByThree else sizes

        // Prefer 10MP–16MP (e.g. 4080x3072 or 4000x3000 binned S5KJN1)
        val binnedIdeal = pool
            .filter { it.width * it.height in 9_000_000..17_000_000 }
            .maxByOrNull { it.width * it.height }
        if (binnedIdeal != null) return binnedIdeal

        // Otherwise pick largest non-remosaic (<= 22MP), e.g., 3264x2448 / 2304x1728 on V2153
        val nonRemosaic = pool.filter { it.width * it.height <= 22_000_000 }
        return if (nonRemosaic.isNotEmpty()) {
            nonRemosaic.maxBy { it.width * it.height }
        } else {
            pool.minBy { abs(it.width * it.height - 12_500_000) }
        }
    }

    /**
     * Selects the best preview size matching the target output aspect ratio and display ceiling.
     */
    fun chooseOptimalPreviewSize(
        choices: List<Size>,
        targetAspectWidth: Int,
        targetAspectHeight: Int,
        maxLongEdge: Int = 1920
    ): Size {
        val chosen = chooseOptimalPreviewPxSize(
            choices = choices.map { PxSize(it.width, it.height) },
            targetAspectWidth = targetAspectWidth,
            targetAspectHeight = targetAspectHeight,
            maxLongEdge = maxLongEdge
        )
        return Size(chosen.width, chosen.height)
    }

    fun chooseOptimalPreviewPxSize(
        choices: List<PxSize>,
        targetAspectWidth: Int,
        targetAspectHeight: Int,
        maxLongEdge: Int = 1920
    ): PxSize {
        if (choices.isEmpty()) return PxSize(1440, 1080)
        val targetRatio = targetAspectWidth.toDouble() / targetAspectHeight.toDouble()
        val matchingRatio = choices.filter { size ->
            val ratio = size.width.toDouble() / size.height.toDouble()
            abs(ratio - targetRatio) < 0.06 && size.width <= maxLongEdge && size.height <= maxLongEdge
        }
        if (matchingRatio.isNotEmpty()) {
            return matchingRatio.maxBy { it.width * it.height }
        }
        return choices
            .filter { it.width <= maxLongEdge && it.height <= maxLongEdge }
            .minByOrNull { abs((it.width.toDouble() / it.height.toDouble()) - targetRatio) }
            ?: choices.minBy { abs((it.width.toDouble() / it.height.toDouble()) - targetRatio) }
    }

    /**
     * Maps normalized [0..1] view touch coordinates (x, y) to a Camera2 MeteringRectangle
     * in sensor active array coordinates, accounting for sensor orientation & front mirroring.
     */
    fun mapTouchToMeteringRect(
        viewXNorm: Float,
        viewYNorm: Float,
        sensorOrientation: Int,
        isFrontFacing: Boolean,
        activeArray: Rect,
        boxFraction: Float = 0.14f
    ): MeteringRectangle {
        val bounds = mapTouchToSensorBounds(
            viewXNorm = viewXNorm,
            viewYNorm = viewYNorm,
            sensorOrientation = sensorOrientation,
            isFrontFacing = isFrontFacing,
            arrayLeft = activeArray.left,
            arrayTop = activeArray.top,
            arrayWidth = activeArray.width(),
            arrayHeight = activeArray.height(),
            boxFraction = boxFraction
        )
        return MeteringRectangle(
            Rect(bounds[0], bounds[1], bounds[2], bounds[3]),
            MeteringRectangle.METERING_WEIGHT_MAX - 100
        )
    }

    fun mapTouchToSensorBounds(
        viewXNorm: Float,
        viewYNorm: Float,
        sensorOrientation: Int,
        isFrontFacing: Boolean,
        arrayLeft: Int,
        arrayTop: Int,
        arrayWidth: Int,
        arrayHeight: Int,
        boxFraction: Float = 0.14f
    ): IntArray {
        val x = viewXNorm.coerceIn(0f, 1f)
        val y = viewYNorm.coerceIn(0f, 1f)

        val nx: Float
        val ny: Float
        when (sensorOrientation) {
            90 -> {
                nx = y
                ny = if (isFrontFacing) x else (1f - x)
            }
            270 -> {
                nx = 1f - y
                ny = if (isFrontFacing) (1f - x) else x
            }
            180 -> {
                nx = if (isFrontFacing) x else (1f - x)
                ny = 1f - y
            }
            else -> {
                nx = if (isFrontFacing) (1f - x) else x
                ny = y
            }
        }

        val arrayRight = arrayLeft + arrayWidth
        val arrayBottom = arrayTop + arrayHeight
        val cx = arrayLeft + (nx * arrayWidth).roundToInt()
        val cy = arrayTop + (ny * arrayHeight).roundToInt()
        val halfW = ((arrayWidth * boxFraction) / 2f).roundToInt().coerceAtLeast(32)
        val halfH = ((arrayHeight * boxFraction) / 2f).roundToInt().coerceAtLeast(32)

        val left = (cx - halfW).coerceIn(arrayLeft, arrayRight - 2)
        val top = (cy - halfH).coerceIn(arrayTop, arrayBottom - 2)
        val right = (cx + halfW).coerceIn(left + 1, arrayRight)
        val bottom = (cy + halfH).coerceIn(top + 1, arrayBottom)
        return intArrayOf(left, top, right, bottom)
    }

    /**
     * Picks the tightest AE target FPS range prioritizing smooth 30fps (or [24,30])
     * for Video & Fast Action shooting.
     */
    fun chooseBestFpsRange(ranges: Array<Range<Int>>?, targetFps: Int = 30): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        val chosen = chooseBestFpsBounds(
            ranges = ranges.map { it.lower to it.upper },
            targetFps = targetFps
        ) ?: return null
        return Range(chosen.first, chosen.second)
    }

    fun chooseBestFpsBounds(ranges: List<Pair<Int, Int>>, targetFps: Int = 30): Pair<Int, Int>? {
        if (ranges.isEmpty()) return null
        val exact = ranges.firstOrNull { it.first == targetFps && it.second == targetFps }
        if (exact != null) return exact

        val highFloor = ranges
            .filter { it.second == targetFps }
            .maxByOrNull { it.first }
        if (highFloor != null) return highFloor

        return ranges.maxByOrNull { it.second * 100 + it.first }
    }

    /**
     * Picks a dynamic AE FPS range (e.g. [12, 30] or [15, 30]) for AUTO night-light photography
     * so AE can slow the preview/metering shutter past 1/30s for cleaner low-ISO night shots,
     * while keeping 30fps in normal/bright light.
     */
    fun chooseAutoPhotoFpsRange(ranges: Array<Range<Int>>?): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        val chosen = chooseAutoPhotoFpsBounds(ranges.map { it.lower to it.upper }) ?: return null
        return Range(chosen.first, chosen.second)
    }

    fun chooseAutoPhotoFpsBounds(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? {
        if (ranges.isEmpty()) return null
        val ceiling30 = ranges.filter { it.second == 30 }
        if (ceiling30.isNotEmpty()) {
            // Prefer [10..15, 30] for night-light headroom while maintaining 30fps upper cap
            val nightFriendly = ceiling30
                .filter { it.first in 8..18 }
                .minByOrNull { abs(it.first - 14) }
            if (nightFriendly != null) return nightFriendly

            val variable = ceiling30.filter { it.first < it.second }.minByOrNull { it.first }
            if (variable != null) return variable
        }
        return chooseBestFpsBounds(ranges, 30)
    }

    fun formatShutterSpeed(exposureNs: Long): String {
        if (exposureNs <= 0L) return "--"
        val sec = exposureNs / 1_000_000_000.0
        return if (sec >= 0.5) {
            String.format(Locale.US, "%.1fs", sec)
        } else {
            val denom = (1.0 / sec).roundToInt().coerceAtLeast(1)
            "1/${denom}s"
        }
    }

    fun hardwareLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN"
    }
}
