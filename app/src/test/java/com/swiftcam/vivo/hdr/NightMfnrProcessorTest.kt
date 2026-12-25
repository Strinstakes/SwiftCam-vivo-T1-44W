package com.swiftcam.vivo.hdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

class NightMfnrProcessorTest {

    private fun makeShiftedNoisyFrame(
        w: Int,
        h: Int,
        dx: Int,
        dy: Int,
        noiseStd: Int,
        seed: Int,
        movingBoxX: Int? = null
    ): YuvFrameBuffer {
        val rng = Random(seed)
        val y = ByteArray(w * h)
        val cw = w / 2
        val ch = h / 2
        val u = ByteArray(cw * ch) { 128.toByte() }
        val v = ByteArray(cw * ch) { 128.toByte() }

        for (py in 0 until h) {
            for (px in 0 until w) {
                val sx = px - dx
                val sy = py - dy
                // Crisp static dark night pattern (step edge + bar landmarks so pyramid alignment locks onto dx, dy)
                var baseLum = if (sx in (w / 4)..(w / 2) && sy in (h / 4)..(h * 3 / 4)) 155 else 35
                if (sx in (w * 5 / 8)..(w * 7 / 8) && sy in (h / 3)..(h * 2 / 3)) baseLum = 120

                if (movingBoxX != null && px in movingBoxX until (movingBoxX + 12) && py in 12 until 24) {
                    baseLum = 225
                }

                // Approximate Gaussian zero-mean shot/read noise
                val noise = ((rng.nextDouble() + rng.nextDouble() + rng.nextDouble() - 1.5) * noiseStd).toInt()
                y[py * w + px] = (baseLum + noise).coerceIn(0, 255).toByte()
            }
        }
        val sharpness = NightMfnrProcessor.computeSharpnessScore(y, w, h)
        return YuvFrameBuffer(w, h, y, u, v, sharpness)
    }

    @Test
    fun processBurstToNv21_shiftedBurstAlignsAndReducesNoiseSignificantly() {
        val w = 128
        val h = 128
        val shifts = listOf(0 to 0, 4 to -3, -5 to 2, 2 to 4, -3 to -2)
        val frames = shifts.mapIndexed { idx, (dx, dy) ->
            makeShiftedNoisyFrame(w, h, dx = dx, dy = dy, noiseStd = 28, seed = 100 + idx)
        }.toMutableList()

        // Measure noise on dark background region (6..26, 6..26)
        val ref = frames.maxBy { it.sharpnessScore }
        val singleEnhancedY = NightMfnrProcessor.processBurstToNv21(mutableListOf(ref), iso = 1600)!!
        val singleEnhancedStd = regionStdDev(singleEnhancedY, w, 6, 26, 6, 26)
        val rawRefStd = regionStdDev(ref.y, w, 6, 26, 6, 26)

        val outNv21 = NightMfnrProcessor.processBurstToNv21(frames, iso = 1600)
        assertNotNull(outNv21)
        val outY = outNv21!!

        val mergedStd = regionStdDev(outY, w, 6, 26, 6, 26)
        assertTrue(
            "Expected 5-frame MFNR stdDev ($mergedStd) to be much cleaner than single-frame enhanced ($singleEnhancedStd)",
            mergedStd < singleEnhancedStd * 0.60
        )
        assertTrue(
            "Expected 5-frame MFNR stdDev ($mergedStd) to also stay below raw input stdDev ($rawRefStd)",
            mergedStd < rawRefStd
        )

        // Ensure bright aligned landmark edge stayed sharp and wasn't smeared away
        val insideBlockMean = regionMean(outY, w, 40, 56, 40, 80)
        val outsideDarkMean = regionMean(outY, w, 6, 26, 6, 26)
        assertTrue(
            "Expected bright landmark ($insideBlockMean) vs dark ($outsideDarkMean) contrast to stay strong",
            insideBlockMean - outsideDarkMean > 80.0
        )
    }

    @Test
    fun processBurstToNv21_movingObjectRejectedWithoutGhosting() {
        val w = 128
        val h = 128
        // Frame 0 is sharpest anchor with moving object at x=12; alt frames have object moved to x=96
        val ref = makeShiftedNoisyFrame(w, h, dx = 0, dy = 0, noiseStd = 2, seed = 1, movingBoxX = 12)
        val alt1 = makeShiftedNoisyFrame(w, h, dx = 0, dy = 0, noiseStd = 2, seed = 2, movingBoxX = 96)
        val alt2 = makeShiftedNoisyFrame(w, h, dx = 0, dy = 0, noiseStd = 2, seed = 3, movingBoxX = 96)
        val alt3 = makeShiftedNoisyFrame(w, h, dx = 0, dy = 0, noiseStd = 2, seed = 4, movingBoxX = 96)

        // Boost ref sharpness artificially so frame 0 is guaranteed reference
        val anchoredRef = ref.copy(sharpnessScore = Long.MAX_VALUE / 2)
        val out = NightMfnrProcessor.processBurstToNv21(mutableListOf(anchoredRef, alt1, alt2, alt3), iso = 1200)!!

        // At alt ghost position (x=98..106, y=14..22) ref had background ~35; ghost rejection should keep it dark (~35..65), not white (>150)
        val ghostRegionMean = regionMean(out, w, 98, 106, 14, 22)
        assertTrue(
            "Expected moving object ghost region to be rejected (mean=$ghostRegionMean)",
            ghostRegionMean < 75.0
        )
    }

    @Test
    fun buildNightToneLut_anchorsBlackAndAvoidsWhitishShadowWashout() {
        val lut = NightMfnrProcessor.buildNightToneLut(iso = 1600, meanLuma = 48f)
        assertEquals(0, lut[0])
        assertEquals(255, lut[255])
        assertTrue("Expected dark shadow level 45 to stay rich dark (not lifted whitish), got ${lut[45]}", lut[45] <= 45)
        assertTrue("Expected midtone 128 to remain faithful (~128), got ${lut[128]}", abs(lut[128] - 128) <= 1)
        for (i in 1 until 256) {
            assertTrue("LUT must be monotonic non-decreasing at $i", lut[i] >= lut[i - 1])
        }
    }

    private fun regionMean(y: ByteArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int): Double {
        var sum = 0L
        var cnt = 0
        for (py in y0 until y1) {
            for (px in x0 until x1) {
                sum += (y[py * w + px].toInt() and 0xFF)
                cnt++
            }
        }
        return sum.toDouble() / cnt.coerceAtLeast(1)
    }

    private fun regionStdDev(y: ByteArray, w: Int, x0: Int, x1: Int, y0: Int, y1: Int): Double {
        val mean = regionMean(y, w, x0, x1, y0, y1)
        var sq = 0.0
        var cnt = 0
        for (py in y0 until y1) {
            for (px in x0 until x1) {
                val d = (y[py * w + px].toInt() and 0xFF) - mean
                sq += d * d
                cnt++
            }
        }
        return sqrt(sq / cnt.coerceAtLeast(1))
    }
}
