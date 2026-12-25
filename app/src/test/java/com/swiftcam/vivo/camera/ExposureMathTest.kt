package com.swiftcam.vivo.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExposureMathTest {

    @Test
    fun computeFastShutterValues_daylightAlreadyFast_keepsSnappyLowIso() {
        val pair = ExposureMath.computeFastShutterValues(
            currentExposureNs = 2_000_000L, // 1/500s
            currentIso = 100,
            shutterCeilingNs = 5_000_000L, // 1/200s ceiling
            minExpNs = 100_000L,
            maxExpNs = 1_000_000_000L,
            minIso = 50,
            maxIso = 3200,
            maxSafeIso = 1600
        )
        assertNotNull(pair)
        assertEquals(2_000_000L, pair!!.exposureNs)
        assertEquals(100, pair.iso)
    }

    @Test
    fun computeFastShutterValues_indoorSlowExposure_raisesIsoToHitShutterCeiling() {
        val pair = ExposureMath.computeFastShutterValues(
            currentExposureNs = 33_333_333L, // 1/30s
            currentIso = 100,
            shutterCeilingNs = 5_000_000L, // 1/200s target ceiling
            minExpNs = 100_000L,
            maxExpNs = 1_000_000_000L,
            minIso = 50,
            maxIso = 3200,
            maxSafeIso = 1600
        )
        assertNotNull(pair)
        assertEquals(5_000_000L, pair!!.exposureNs)
        assertTrue(pair.iso in 665..669)
    }

    @Test
    fun computeFastShutterValues_dimSceneExceedsMaxSafeIso_clampsIsoAndBalancesShutter() {
        val pair = ExposureMath.computeFastShutterValues(
            currentExposureNs = 66_666_667L, // 1/15s
            currentIso = 800,
            shutterCeilingNs = 5_000_000L,
            minExpNs = 100_000L,
            maxExpNs = 1_000_000_000L,
            minIso = 50,
            maxIso = 3200,
            maxSafeIso = 1600
        )
        assertNotNull(pair)
        assertEquals(1600, pair!!.iso)
        assertTrue(pair.exposureNs in 33_000_000L..34_000_000L)
    }

    @Test
    fun computeMatchedIsoAndShutter_maintainsEquivalentEvForSingleAxisPro() {
        // Scene AE is 1/30s at ISO 200 -> locking 1/60s in Video Pro should double ISO to 400
        val iso = ExposureMath.computeMatchedIsoForShutter(
            refExposureNs = 33_333_333L,
            refIso = 200,
            targetShutterNs = 16_666_667L,
            minIso = 50,
            maxIso = 3200
        )
        assertTrue(iso in 398..402)

        // Bright daylight 1/1000s at ISO 100 -> picking ISO 50 should double exposure to 1/500s
        val exp = ExposureMath.computeMatchedShutterForIso(
            refExposureNs = 1_000_000L,
            refIso = 100,
            targetIso = 50,
            minExpNs = 80_000L,
            maxExpNs = 10_000_000_000L
        )
        assertEquals(2_000_000L, exp)
    }

    @Test
    fun computeJpegOrientation_rearAndFrontSensors() {
        assertEquals(90, ExposureMath.computeJpegOrientation(90, 0, isFrontFacing = false))
        assertEquals(180, ExposureMath.computeJpegOrientation(90, 90, isFrontFacing = false))
        assertEquals(270, ExposureMath.computeJpegOrientation(90, 180, isFrontFacing = false))
        assertEquals(0, ExposureMath.computeJpegOrientation(90, 270, isFrontFacing = false))

        assertEquals(270, ExposureMath.computeJpegOrientation(270, 0, isFrontFacing = true))
        assertEquals(180, ExposureMath.computeJpegOrientation(270, 90, isFrontFacing = true))
        assertEquals(90, ExposureMath.computeJpegOrientation(270, 180, isFrontFacing = true))
        assertEquals(0, ExposureMath.computeJpegOrientation(270, 270, isFrontFacing = true))
    }

    @Test
    fun chooseDefaultBinnedPxSize_prefers12MpOrBest4By3Over16By9Or50Mp() {
        val s5kjn1Sizes = listOf(
            PxSize(8160, 6120), // 50MP full remosaic (slow)
            PxSize(4080, 3072), // 12.5MP Tetrapixel binned
            PxSize(4000, 2250), // 9MP 16:9
            PxSize(1920, 1080),
            PxSize(1280, 960)
        )
        assertEquals(PxSize(4080, 3072), ExposureMath.chooseDefaultBinnedPxSize(s5kjn1Sizes))

        // Vivo V2153 standard HAL list where max 16:9 JPEG is 3840x2160 and 4:3 is 3264x2448
        val vivoV2153Sizes = listOf(
            PxSize(3840, 2160),
            PxSize(3264, 2448),
            PxSize(1920, 1080),
            PxSize(1600, 1200)
        )
        assertEquals(PxSize(3264, 2448), ExposureMath.chooseDefaultBinnedPxSize(vivoV2153Sizes))
    }

    @Test
    fun chooseOptimalPreviewPxSize_picksMatchingAspectWithinMaxEdge() {
        val previewChoices = listOf(
            PxSize(4080, 3072),
            PxSize(2400, 1080), // 20:9 display ratio must not hijack 4:3 Photo or 16:9 Video
            PxSize(1440, 1080),
            PxSize(1920, 1080),
            PxSize(1280, 720),
            PxSize(640, 480)
        )
        assertEquals(
            PxSize(1440, 1080),
            ExposureMath.chooseOptimalPreviewPxSize(previewChoices, 4080, 3072, maxLongEdge = 1920)
        )
        assertEquals(
            PxSize(1920, 1080),
            ExposureMath.chooseOptimalPreviewPxSize(previewChoices, 1920, 1080, maxLongEdge = 1920)
        )
        assertEquals(
            PxSize(1920, 1080),
            ExposureMath.chooseOptimalPreviewPxSize(previewChoices, 1280, 720, maxLongEdge = 1920)
        )
    }

    @Test
    fun mapTouchToSensorBounds_staysWithinActiveArrayBounds() {
        val center = ExposureMath.mapTouchToSensorBounds(
            viewXNorm = 0.5f,
            viewYNorm = 0.5f,
            sensorOrientation = 90,
            isFrontFacing = false,
            arrayLeft = 0,
            arrayTop = 0,
            arrayWidth = 4000,
            arrayHeight = 3000
        )
        assertEquals(2000, (center[0] + center[2]) / 2)
        assertEquals(1500, (center[1] + center[3]) / 2)

        val topLeftCorner = ExposureMath.mapTouchToSensorBounds(
            viewXNorm = 0f,
            viewYNorm = 0f,
            sensorOrientation = 90,
            isFrontFacing = false,
            arrayLeft = 0,
            arrayTop = 0,
            arrayWidth = 4000,
            arrayHeight = 3000
        )
        assertTrue(topLeftCorner[0] >= 0)
        assertTrue(topLeftCorner[1] >= 0)
        assertTrue(topLeftCorner[2] <= 4000 && topLeftCorner[2] > topLeftCorner[0])
        assertTrue(topLeftCorner[3] <= 3000 && topLeftCorner[3] > topLeftCorner[1])
    }

    @Test
    fun chooseBestFpsBounds_andAutoPhotoFpsBounds() {
        val ranges = listOf(10 to 30, 15 to 30, 24 to 30, 30 to 30)
        // Video / FAST mode locks steady 30fps
        assertEquals(30 to 30, ExposureMath.chooseBestFpsBounds(ranges, 30))
        // AUTO night-light mode prefers dynamic 15..30fps headroom over strict 30..30 lock
        assertEquals(15 to 30, ExposureMath.chooseAutoPhotoFpsBounds(ranges))
    }

    @Test
    fun formatShutterSpeed_formatsFractionsAndSecondsCleanly() {
        assertEquals("1/200s", ExposureMath.formatShutterSpeed(5_000_000L))
        assertEquals("1/60s", ExposureMath.formatShutterSpeed(16_666_667L))
        assertEquals("1.0s", ExposureMath.formatShutterSpeed(1_000_000_000L))
    }
}
