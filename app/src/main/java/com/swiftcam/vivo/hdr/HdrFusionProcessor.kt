package com.swiftcam.vivo.hdr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.exp

/**
 * Memory-safe, zero-disk-cache 3-Frame Exposure Fusion HDR engine.
 * Processes 12MP images in 256-row strips using BitmapRegionDecoder (~12MB working strip RAM)
 * so 4GB RAM devices never OOM or pause for heavy GC.
 */
object HdrFusionProcessor {

    private const val STRIP_HEIGHT = 256
    private const val GHOST_LUMA_DELTA_THRESHOLD = 0.24f

    // Precomputed Gaussian well-exposedness lookup table centered around 0.50 (sigma = 0.24)
    private val exposedLut = FloatArray(256) { i ->
        val l = i / 255f
        val diff = l - 0.5f
        exp(-(diff * diff) / (2f * 0.24f * 0.24f)) + 0.02f
    }

    fun fuseThreeFramesToJpeg(
        underBytes: ByteArray,
        midBytes: ByteArray,
        overBytes: ByteArray,
        jpegQuality: Int = 95
    ): ByteArray? {
        var decU: BitmapRegionDecoder? = null
        var decM: BitmapRegionDecoder? = null
        var decO: BitmapRegionDecoder? = null
        return try {
            decU = BitmapRegionDecoder.newInstance(ByteArrayInputStream(underBytes))
            decM = BitmapRegionDecoder.newInstance(ByteArrayInputStream(midBytes))
            decO = BitmapRegionDecoder.newInstance(ByteArrayInputStream(overBytes))

            val decoderU = decU ?: return midBytes
            val decoderM = decM ?: return midBytes
            val decoderO = decO ?: return midBytes

            val width = decoderM.width
            val height = decoderM.height
            if (width <= 0 || height <= 0 ||
                decoderU.width != width || decoderU.height != height ||
                decoderO.width != width || decoderO.height != height
            ) {
                return midBytes
            }

            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            val maxStripPixels = width * STRIP_HEIGHT
            val pxU = IntArray(maxStripPixels)
            val pxM = IntArray(maxStripPixels)
            val pxO = IntArray(maxStripPixels)
            val pxOut = IntArray(maxStripPixels)

            var y = 0
            while (y < height) {
                val stripH = minOf(STRIP_HEIGHT, height - y)
                val rect = Rect(0, y, width, y + stripH)

                val bU = decoderU.decodeRegion(rect, opts)
                val bM = decoderM.decodeRegion(rect, opts)
                val bO = decoderO.decodeRegion(rect, opts)

                if (bU == null || bM == null || bO == null) {
                    bU?.recycle()
                    bM?.recycle()
                    bO?.recycle()
                    output.recycle()
                    return midBytes
                }

                val count = width * stripH
                bU.getPixels(pxU, 0, width, 0, 0, width, stripH)
                bM.getPixels(pxM, 0, width, 0, 0, width, stripH)
                bO.getPixels(pxO, 0, width, 0, 0, width, stripH)
                bU.recycle()
                bM.recycle()
                bO.recycle()

                for (i in 0 until count) {
                    val cU = pxU[i]
                    val cM = pxM[i]
                    val cO = pxO[i]

                    val rU = (cU ushr 16) and 0xFF
                    val gU = (cU ushr 8) and 0xFF
                    val bUCh = cU and 0xFF

                    val rM = (cM ushr 16) and 0xFF
                    val gM = (cM ushr 8) and 0xFF
                    val bMCh = cM and 0xFF

                    val rO = (cO ushr 16) and 0xFF
                    val gO = (cO ushr 8) and 0xFF
                    val bOCh = cO and 0xFF

                    val lumU = (54 * rU + 183 * gU + 19 * bUCh) ushr 8
                    val lumM = (54 * rM + 183 * gM + 19 * bMCh) ushr 8
                    val lumO = (54 * rO + 183 * gO + 19 * bOCh) ushr 8

                    var wM = exposedLut[lumM] * 1.15f
                    var wU = exposedLut[lumU]
                    var wO = exposedLut[lumO]

                    // Boost underexposed frame in bright highlights, overexposed in deep shadows
                    if (lumM > 205) wU *= 1.65f
                    if (lumM < 55) wO *= 1.55f

                    // Simple luma-consistency deghosting against hand shake / moving objects
                    val dU = abs(lumU - lumM) / 255f
                    if (lumU > lumM + 16 || dU > GHOST_LUMA_DELTA_THRESHOLD + 0.16f) {
                        wU *= 0.12f
                    }
                    val dO = abs(lumO - lumM) / 255f
                    if (lumO + 16 < lumM || dO > GHOST_LUMA_DELTA_THRESHOLD + 0.16f) {
                        wO *= 0.12f
                    }

                    val wSum = wU + wM + wO
                    val r = ((rU * wU + rM * wM + rO * wO) / wSum + 0.5f).toInt().coerceIn(0, 255)
                    val g = ((gU * wU + gM * wM + gO * wO) / wSum + 0.5f).toInt().coerceIn(0, 255)
                    val b = ((bUCh * wU + bMCh * wM + bOCh * wO) / wSum + 0.5f).toInt().coerceIn(0, 255)

                    pxOut[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }

                output.setPixels(pxOut, 0, width, 0, y, width, stripH)
                y += stripH
            }

            val baos = ByteArrayOutputStream(midBytes.size)
            output.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
            output.recycle()

            baos.toByteArray()
        } catch (_: Throwable) {
            midBytes
        } finally {
            runCatching { decU?.recycle() }
            runCatching { decM?.recycle() }
            runCatching { decO?.recycle() }
        }
    }
}
