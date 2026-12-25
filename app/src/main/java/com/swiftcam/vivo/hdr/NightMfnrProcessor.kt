package com.swiftcam.vivo.hdr

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

data class YuvFrameBuffer(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val sharpnessScore: Long
)

/**
 * Memory-safe, zero-disk-cache Multi-Frame Night Noise Reduction (MFNR) engine tailored
 * for Qualcomm Snapdragon 680 / Vivo T1 44W (LEVEL_3 4080x3072 YUV_420_888).
 *
 * Pipeline:
 * 1. Extract planar Y/U/V buffers & pick sharpest burst frame as reference anchor (handles no-OIS).
 * 2. Coarse-to-fine block alignment (1/8 -> 1/4 -> 1x local tile vectors with median regularization).
 * 3. Single-pass parallel row-banded motion-adaptive temporal merge (reduces noise ~sqrt(N)).
 * 4. Edge-preserving chroma cleanup + natural highlight-safe low-light tone curve + coring sharpen.
 */
object NightMfnrProcessor {

    private const val WORKER_THREADS = 4

    private val workerPool = Executors.newFixedThreadPool(WORKER_THREADS) { runnable ->
        Thread(runnable, "SwiftCam-MFNR").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    fun extractYuvFrame(image: Image): YuvFrameBuffer? {
        val width = image.width
        val height = image.height
        val planes = image.planes
        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0 || planes.size < 3) {
            return null
        }

        val ySize = width * height
        val cw = width / 2
        val ch = height / 2
        val uvSize = cw * ch

        val yOut = ByteArray(ySize)
        val uOut = ByteArray(uvSize)
        val vOut = ByteArray(uvSize)

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        copyPlaneTight(yPlane.buffer, yPlane.rowStride, yPlane.pixelStride, width, height, yOut)
        copyPlaneTight(uPlane.buffer, uPlane.rowStride, uPlane.pixelStride, cw, ch, uOut)
        copyPlaneTight(vPlane.buffer, vPlane.rowStride, vPlane.pixelStride, cw, ch, vOut)

        val sharpness = computeSharpnessScore(yOut, width, height)
        return YuvFrameBuffer(width, height, yOut, uOut, vOut, sharpness)
    }

    private fun copyPlaneTight(
        buf: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        planeW: Int,
        planeH: Int,
        dst: ByteArray
    ) {
        buf.rewind()
        if (pixelStride == 1 && rowStride == planeW) {
            val len = minOf(dst.size, buf.remaining())
            buf.get(dst, 0, len)
            return
        }
        val rowScratch = ByteArray(rowStride)
        var outPos = 0
        for (row in 0 until planeH) {
            val rowOffset = row * rowStride
            if (rowOffset >= buf.limit()) break
            buf.position(rowOffset)
            val toRead = minOf(rowStride, buf.remaining())
            buf.get(rowScratch, 0, toRead)
            if (pixelStride == 1) {
                val copyLen = minOf(planeW, toRead)
                System.arraycopy(rowScratch, 0, dst, outPos, copyLen)
                outPos += planeW
            } else {
                for (col in 0 until planeW) {
                    val idx = col * pixelStride
                    dst[outPos++] = if (idx < toRead) rowScratch[idx] else 0
                }
            }
        }
    }

    fun computeSharpnessScore(y: ByteArray, width: Int, height: Int): Long {
        val xStart = width / 4
        val xEnd = (width * 3) / 4 - 2
        val yStart = height / 4
        val yEnd = (height * 3) / 4 - 2
        if (xEnd <= xStart || yEnd <= yStart) return 0L

        var score = 0L
        var row = yStart
        while (row < yEnd) {
            val rowBase = row * width
            val nextRowBase = (row + 2) * width
            var col = xStart
            while (col < xEnd) {
                val c = y[rowBase + col].toInt() and 0xFF
                val rx = y[rowBase + col + 2].toInt() and 0xFF
                val dy = y[nextRowBase + col].toInt() and 0xFF
                score += abs(c - rx) + abs(c - dy)
                col += 4
            }
            row += 4
        }
        return score
    }

    fun processBurstToJpeg(
        frames: MutableList<YuvFrameBuffer>,
        iso: Int,
        jpegQuality: Int = 96
    ): ByteArray? {
        if (frames.isEmpty()) return null
        val w = frames[0].width
        val h = frames[0].height
        val nv21 = processBurstToNv21(frames, iso) ?: return null
        val baos = ByteArrayOutputStream((w * h) / 3)
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, w, h, null)
        val ok = yuvImage.compressToJpeg(Rect(0, 0, w, h), jpegQuality.coerceIn(75, 100), baos)
        return if (ok) baos.toByteArray() else null
    }

    fun processBurstToNv21(
        frames: MutableList<YuvFrameBuffer>,
        iso: Int
    ): ByteArray? {
        if (frames.isEmpty()) return null
        val refIdx = frames.indices.maxBy { frames[it].sharpnessScore }
        val ref = frames[refIdx]
        val w = ref.width
        val h = ref.height
        val cw = w / 2
        val ch = h / 2
        if (w <= 0 || h <= 0 || w % 2 != 0 || h % 2 != 0) return null

        val ySize = w * h
        val uvSize = cw * ch

        // Single-frame fallback (still applies light chroma smooth + tone enhancement)
        if (frames.size == 1) {
            return enhanceSingleFrameToNv21(ref, iso)
        }

        // 1. Build compact 1/4 and 1/8 luma pyramids for alignment
        val ds4W = (w / 4).coerceAtLeast(1)
        val ds4H = (h / 4).coerceAtLeast(1)
        val ds8W = (w / 8).coerceAtLeast(1)
        val ds8H = (h / 8).coerceAtLeast(1)

        val gridCols = (w / 256).coerceIn(2, 16)
        val gridRows = (h / 256).coerceIn(2, 12)
        val tileCount = gridCols * gridRows

        val refDs4 = downsampleFactor4(ref.y, w, h, ds4W, ds4H)
        val refDs8 = downsampleFactor2(refDs4, ds4W, ds4H, ds8W, ds8H)
        val meanLuma = computeMeanLuma(refDs8)

        val altFrames = frames.filterIndexed { idx, _ -> idx != refIdx }
        val alignedShiftsX = Array(altFrames.size) { IntArray(tileCount) }
        val alignedShiftsY = Array(altFrames.size) { IntArray(tileCount) }

        // Align alternate frames concurrently
        val alignLatch = CountDownLatch(altFrames.size)
        for (k in altFrames.indices) {
            workerPool.execute {
                try {
                    val alt = altFrames[k]
                    if (alt.width == w && alt.height == h) {
                        val altDs4 = downsampleFactor4(alt.y, w, h, ds4W, ds4H)
                        val altDs8 = downsampleFactor2(altDs4, ds4W, ds4H, ds8W, ds8H)
                        computeTileShifts(
                            refY = ref.y,
                            altY = alt.y,
                            refDs4 = refDs4,
                            altDs4 = altDs4,
                            refDs8 = refDs8,
                            altDs8 = altDs8,
                            w = w,
                            h = h,
                            ds4W = ds4W,
                            ds4H = ds4H,
                            ds8W = ds8W,
                            ds8H = ds8H,
                            gridCols = gridCols,
                            gridRows = gridRows,
                            outDx = alignedShiftsX[k],
                            outDy = alignedShiftsY[k]
                        )
                    }
                } finally {
                    alignLatch.countDown()
                }
            }
        }
        alignLatch.await()

        // 2. Single-pass parallel motion-adaptive temporal merge across 4 horizontal bands
        val mergedY = ByteArray(ySize)
        val mergedU = ByteArray(uvSize)
        val mergedV = ByteArray(uvSize)

        val colTx0 = IntArray(w)
        val colTx1 = IntArray(w)
        val colAx = FloatArray(w)
        for (x in 0 until w) {
            val fx = (x.toFloat() / w) * gridCols - 0.5f
            val tx0 = floor(fx).toInt().coerceIn(0, gridCols - 1)
            colTx0[x] = tx0
            colTx1[x] = (tx0 + 1).coerceAtMost(gridCols - 1)
            colAx[x] = (fx - tx0).coerceIn(0f, 1f)
        }

        val sigmaYBase = when {
            iso >= 2000 -> 28f
            iso >= 1200 -> 23f
            iso >= 700 -> 18f
            else -> 14f
        }
        val validAlts = altFrames.filter { it.width == w && it.height == h }

        runParallelBands(ch) { cyStart, cyEnd ->
            val yStart = cyStart * 2
            val yEnd = cyEnd * 2
            val numAlts = validAlts.size

            var y = yStart
            while (y < yEnd) {
                val fy0 = (y.toFloat() / h) * gridRows - 0.5f
                val ty0 = floor(fy0).toInt().coerceIn(0, gridRows - 1)
                val ty1 = (ty0 + 1).coerceAtMost(gridRows - 1)
                val ay = (fy0 - ty0).coerceIn(0f, 1f)
                val rowBase = y * w

                for (x in 0 until w) {
                    val refVal = ref.y[rowBase + x].toInt() and 0xFF
                    val sig = when {
                        refVal < 45 -> sigmaYBase * 1.18f
                        refVal > 210 -> sigmaYBase * 0.78f
                        else -> sigmaYBase
                    }
                    val invSpan = 1f / (1.4f * sig)
                    val maxDelta = sig * 2.4f

                    val tx0 = colTx0[x]
                    val tx1 = colTx1[x]
                    val ax = colAx[x]
                    val w00 = (1f - ax) * (1f - ay)
                    val w10 = ax * (1f - ay)
                    val w01 = (1f - ax) * ay
                    val w11 = ax * ay
                    val idx00 = ty0 * gridCols + tx0
                    val idx10 = ty0 * gridCols + tx1
                    val idx01 = ty1 * gridCols + tx0
                    val idx11 = ty1 * gridCols + tx1

                    var sumY = refVal.toFloat()
                    var sumW = 1.0f

                    for (k in 0 until numAlts) {
                        val dxs = alignedShiftsX[k]
                        val dys = alignedShiftsY[k]
                        val dx = (dxs[idx00] * w00 + dxs[idx10] * w10 + dxs[idx01] * w01 + dxs[idx11] * w11).roundToInt()
                        val dy = (dys[idx00] * w00 + dys[idx10] * w10 + dys[idx01] * w01 + dys[idx11] * w11).roundToInt()
                        val sx = (x + dx).coerceIn(0, w - 1)
                        val sy = (y + dy).coerceIn(0, h - 1)
                        val altVal = validAlts[k].y[sy * w + sx].toInt() and 0xFF
                        val delta = abs(altVal - refVal).toFloat()
                        val wFrame = when {
                            delta <= sig -> 1.0f
                            delta >= maxDelta -> 0f
                            else -> {
                                val t = (maxDelta - delta) * invSpan
                                t * t
                            }
                        }
                        sumY += altVal * wFrame
                        sumW += wFrame
                    }
                    mergedY[rowBase + x] = (sumY / sumW + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
                y++
            }

            // Merge U and V planes using aligned shifts & luminance motion confidence
            val sigmaUv = sigmaYBase * 1.15f
            val maxUvDelta = sigmaUv * 2.4f
            val invUvSpan = 1f / (1.4f * sigmaUv)

            for (cy in cyStart until cyEnd) {
                val fy = ((cy * 2).toFloat() / h) * gridRows - 0.5f
                val ty0 = floor(fy).toInt().coerceIn(0, gridRows - 1)
                val ty1 = (ty0 + 1).coerceAtMost(gridRows - 1)
                val ay = (fy - ty0).coerceIn(0f, 1f)
                val cBase = cy * cw
                val lumaRowBase = (cy * 2) * w

                for (cx in 0 until cw) {
                    val cIdx = cBase + cx
                    val refU = ref.u[cIdx].toInt() and 0xFF
                    val refV = ref.v[cIdx].toInt() and 0xFF
                    val refY = ref.y[lumaRowBase + cx * 2].toInt() and 0xFF

                    val x = cx * 2
                    val tx0 = colTx0[x]
                    val tx1 = colTx1[x]
                    val ax = colAx[x]
                    val w00 = (1f - ax) * (1f - ay)
                    val w10 = ax * (1f - ay)
                    val w01 = (1f - ax) * ay
                    val w11 = ax * ay
                    val idx00 = ty0 * gridCols + tx0
                    val idx10 = ty0 * gridCols + tx1
                    val idx01 = ty1 * gridCols + tx0
                    val idx11 = ty1 * gridCols + tx1

                    var sumU = refU.toFloat()
                    var sumV = refV.toFloat()
                    var sumW = 1.0f

                    for (k in 0 until numAlts) {
                        val dxs = alignedShiftsX[k]
                        val dys = alignedShiftsY[k]
                        val dx = (dxs[idx00] * w00 + dxs[idx10] * w10 + dxs[idx01] * w01 + dxs[idx11] * w11).roundToInt()
                        val dy = (dys[idx00] * w00 + dys[idx10] * w10 + dys[idx01] * w01 + dys[idx11] * w11).roundToInt()

                        val syY = (cy * 2 + dy).coerceIn(0, h - 1)
                        val sxY = (x + dx).coerceIn(0, w - 1)
                        val altY = validAlts[k].y[syY * w + sxY].toInt() and 0xFF
                        val deltaY = abs(altY - refY).toFloat()

                        val scx = (cx + dx / 2).coerceIn(0, cw - 1)
                        val scy = (cy + dy / 2).coerceIn(0, ch - 1)
                        val aIdx = scy * cw + scx
                        val altU = validAlts[k].u[aIdx].toInt() and 0xFF
                        val altV = validAlts[k].v[aIdx].toInt() and 0xFF

                        val deltaUv = maxOf(abs(altU - refU), abs(altV - refV)).toFloat()
                        val effDelta = maxOf(deltaY, deltaUv)
                        val wFrame = when {
                            effDelta <= sigmaUv -> 1.0f
                            effDelta >= maxUvDelta -> 0f
                            else -> {
                                val t = (maxUvDelta - effDelta) * invUvSpan
                                t * t
                            }
                        }
                        sumU += altU * wFrame
                        sumV += altV * wFrame
                        sumW += wFrame
                    }
                    mergedU[cIdx] = (sumU / sumW + 0.5f).toInt().coerceIn(0, 255).toByte()
                    mergedV[cIdx] = (sumV / sumW + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
            }
        }

        // Drop source frame references immediately to minimize peak GC pressure
        frames.clear()

        // 3. Natural night tone curve, chroma noise smoothing & coring sharpen -> final NV21
        return finalizeEnhancedNv21(mergedY, mergedU, mergedV, w, h, iso, meanLuma)
    }

    private fun enhanceSingleFrameToNv21(frame: YuvFrameBuffer, iso: Int): ByteArray {
        val ds8W = (frame.width / 8).coerceAtLeast(1)
        val ds8H = (frame.height / 8).coerceAtLeast(1)
        val ds4 = downsampleFactor4(frame.y, frame.width, frame.height, (frame.width / 4).coerceAtLeast(1), (frame.height / 4).coerceAtLeast(1))
        val ds8 = downsampleFactor2(ds4, (frame.width / 4).coerceAtLeast(1), (frame.height / 4).coerceAtLeast(1), ds8W, ds8H)
        val meanLuma = computeMeanLuma(ds8)
        return finalizeEnhancedNv21(frame.y, frame.u, frame.v, frame.width, frame.height, iso, meanLuma)
    }

    private fun finalizeEnhancedNv21(
        mergedY: ByteArray,
        mergedU: ByteArray,
        mergedV: ByteArray,
        w: Int,
        h: Int,
        iso: Int,
        meanLuma: Float
    ): ByteArray {
        val cw = w / 2
        val ch = h / 2
        val ySize = w * h
        val nv21 = ByteArray(ySize + cw * ch * 2)

        val lumaLut = buildNightToneLut(iso, meanLuma)

        // Step A: Coring unsharp mask + tone LUT into NV21 Y plane across 4 threads
        runParallelBands(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rowBase = y * w
                if (y == 0 || y == h - 1) {
                    for (x in 0 until w) {
                        val raw = mergedY[rowBase + x].toInt() and 0xFF
                        nv21[rowBase + x] = lumaLut[raw].toByte()
                    }
                    continue
                }
                val upBase = (y - 1) * w
                val dnBase = (y + 1) * w
                nv21[rowBase] = lumaLut[mergedY[rowBase].toInt() and 0xFF].toByte()
                for (x in 1 until w - 1) {
                    val c = mergedY[rowBase + x].toInt() and 0xFF
                    val avg = ((mergedY[upBase + x].toInt() and 0xFF) +
                        (mergedY[dnBase + x].toInt() and 0xFF) +
                        (mergedY[rowBase + x - 1].toInt() and 0xFF) +
                        (mergedY[rowBase + x + 1].toInt() and 0xFF)) ushr 2
                    val detail = c - avg
                    val coring = if (c < 75) 14 else 6
                    val sharpened = if (abs(detail) > coring) {
                        (c + (detail * 0.24f).roundToInt()).coerceIn(0, 255)
                    } else {
                        c
                    }
                    nv21[rowBase + x] = lumaLut[sharpened].toByte()
                }
                nv21[rowBase + w - 1] = lumaLut[mergedY[rowBase + w - 1].toInt() and 0xFF].toByte()
            }
        }

        // Step B: Zero-allocation edge-preserving chroma cleanup + shadow color restoration
        runParallelBands(ch) { cyStart, cyEnd ->
            for (cy in cyStart until cyEnd) {
                val cBase = cy * cw
                val yRowBase = (cy * 2) * w
                val cyUp = (cy - 1).coerceAtLeast(0)
                val cyDn = (cy + 1).coerceAtMost(ch - 1)
                val upYRow = (cyUp * 2) * w
                val dnYRow = (cyDn * 2) * w
                var nvPos = ySize + cBase * 2

                for (cx in 0 until cw) {
                    val idx = cBase + cx
                    val uC = mergedU[idx].toInt() and 0xFF
                    val vC = mergedV[idx].toInt() and 0xFF
                    val x2 = cx * 2
                    val yC = mergedY[yRowBase + x2].toInt() and 0xFF

                    var sumU = uC * 2
                    var sumV = vC * 2
                    var sumW = 2

                    val cxL = (cx - 1).coerceAtLeast(0)
                    val cxR = (cx + 1).coerceAtMost(cw - 1)

                    // Left neighbor
                    run {
                        val nIdx = cBase + cxL
                        val uN = mergedU[nIdx].toInt() and 0xFF
                        val vN = mergedV[nIdx].toInt() and 0xFF
                        val yN = mergedY[yRowBase + cxL * 2].toInt() and 0xFF
                        if (abs(yC - yN) <= 22 && abs(uC - uN) <= 24 && abs(vC - vN) <= 24) {
                            sumU += uN; sumV += vN; sumW++
                        }
                    }
                    // Right neighbor
                    run {
                        val nIdx = cBase + cxR
                        val uN = mergedU[nIdx].toInt() and 0xFF
                        val vN = mergedV[nIdx].toInt() and 0xFF
                        val yN = mergedY[yRowBase + cxR * 2].toInt() and 0xFF
                        if (abs(yC - yN) <= 22 && abs(uC - uN) <= 24 && abs(vC - vN) <= 24) {
                            sumU += uN; sumV += vN; sumW++
                        }
                    }
                    // Up neighbor
                    run {
                        val nIdx = cyUp * cw + cx
                        val uN = mergedU[nIdx].toInt() and 0xFF
                        val vN = mergedV[nIdx].toInt() and 0xFF
                        val yN = mergedY[upYRow + x2].toInt() and 0xFF
                        if (abs(yC - yN) <= 22 && abs(uC - uN) <= 24 && abs(vC - vN) <= 24) {
                            sumU += uN; sumV += vN; sumW++
                        }
                    }
                    // Down neighbor
                    run {
                        val nIdx = cyDn * cw + cx
                        val uN = mergedU[nIdx].toInt() and 0xFF
                        val vN = mergedV[nIdx].toInt() and 0xFF
                        val yN = mergedY[dnYRow + x2].toInt() and 0xFF
                        if (abs(yC - yN) <= 22 && abs(uC - uN) <= 24 && abs(vC - vN) <= 24) {
                            sumU += uN; sumV += vN; sumW++
                        }
                    }

                    val smoothU = sumU.toFloat() / sumW
                    val smoothV = sumV.toFloat() / sumW
                    val chromaBoost = if (iso >= 800) 1.03f else 1.0f

                    val finalV = (128f + (smoothV - 128f) * chromaBoost + 0.5f).toInt().coerceIn(0, 255)
                    val finalU = (128f + (smoothU - 128f) * chromaBoost + 0.5f).toInt().coerceIn(0, 255)
                    nv21[nvPos++] = finalV.toByte()
                    nv21[nvPos++] = finalU.toByte()
                }
            }
        }

        return nv21
    }

    /**
     * Builds a black-anchored natural night contrast curve: keeps dark scenes authentically dark
     * (zero whitish shadow lifting) while retaining crisp midtone and highlight separation.
     */
    fun buildNightToneLut(iso: Int, @Suppress("UNUSED_PARAMETER") meanLuma: Float): IntArray {
        val strength = ((iso - 400f) / 1600f).coerceIn(0.25f, 1.0f)

        return IntArray(256) { i ->
            val x = i / 255f
            val contrast = 0.09f * strength * x * (1f - x) * (2f * x - 1f)
            ((x + contrast) * 255f + 0.5f).toInt().coerceIn(0, 255)
        }
    }

    private fun computeTileShifts(
        refY: ByteArray,
        altY: ByteArray,
        refDs4: ByteArray,
        altDs4: ByteArray,
        refDs8: ByteArray,
        altDs8: ByteArray,
        w: Int,
        h: Int,
        ds4W: Int,
        ds4H: Int,
        ds8W: Int,
        ds8H: Int,
        gridCols: Int,
        gridRows: Int,
        outDx: IntArray,
        outDy: IntArray
    ) {
        // 1. Coarse global translation search on 1/8 scale (covers +-80 px at 4080x3072)
        val maxSearch8 = minOf(10, maxOf(2, ds8W / 6))
        var bestGx8 = 0
        var bestGy8 = 0
        var bestGlobalSad = Long.MAX_VALUE

        var dy = -maxSearch8
        while (dy <= maxSearch8) {
            var dx = -maxSearch8
            while (dx <= maxSearch8) {
                val sad = computeRegionSad(refDs8, altDs8, ds8W, ds8H, 0, ds8W, 0, ds8H, dx, dy, stride = 2)
                if (sad < bestGlobalSad) {
                    bestGlobalSad = sad
                    bestGx8 = dx
                    bestGy8 = dy
                }
                dx += 2
            }
            dy += 2
        }

        // 1px refine on ds8
        val coarseGx8 = bestGx8
        val coarseGy8 = bestGy8
        for (oy in -1..1) {
            for (ox in -1..1) {
                if (ox == 0 && oy == 0) continue
                val sad = computeRegionSad(refDs8, altDs8, ds8W, ds8H, 0, ds8W, 0, ds8H, coarseGx8 + ox, coarseGy8 + oy, stride = 2)
                if (sad < bestGlobalSad) {
                    bestGlobalSad = sad
                    bestGx8 = coarseGx8 + ox
                    bestGy8 = coarseGy8 + oy
                }
            }
        }

        val gx4 = bestGx8 * 2
        val gy4 = bestGy8 * 2
        val tileW4 = ds4W / gridCols
        val tileH4 = ds4H / gridRows
        val tileW1 = w / gridCols
        val tileH1 = h / gridRows

        val rawDx = IntArray(gridCols * gridRows)
        val rawDy = IntArray(gridCols * gridRows)

        for (ty in 0 until gridRows) {
            for (tx in 0 until gridCols) {
                val tIdx = ty * gridCols + tx

                // Stage A: Local search on 1/4 scale around global shift
                val x4Start = tx * tileW4
                val x4End = if (tx == gridCols - 1) ds4W else (tx + 1) * tileW4
                val y4Start = ty * tileH4
                val y4End = if (ty == gridRows - 1) ds4H else (ty + 1) * tileH4
                val stride4 = maxOf(1, tileW4 / 12)

                var bestDx4 = gx4
                var bestDy4 = gy4
                var bestSad4 = Long.MAX_VALUE
                for (oy in -2..2) {
                    for (ox in -2..2) {
                        val sad = computeRegionSad(refDs4, altDs4, ds4W, ds4H, x4Start, x4End, y4Start, y4End, gx4 + ox, gy4 + oy, stride4)
                        if (sad < bestSad4) {
                            bestSad4 = sad
                            bestDx4 = gx4 + ox
                            bestDy4 = gy4 + oy
                        }
                    }
                }

                // Stage B: Full 1x refinement around 4*bestDx4, 4*bestDy4
                val x1Start = tx * tileW1
                val x1End = if (tx == gridCols - 1) w else (tx + 1) * tileW1
                val y1Start = ty * tileH1
                val y1End = if (ty == gridRows - 1) h else (ty + 1) * tileH1
                val stride1 = maxOf(2, tileW1 / 24)

                var cx1 = bestDx4 * 4
                var cy1 = bestDy4 * 4
                var bestSad1 = Long.MAX_VALUE
                var bestDx1 = cx1
                var bestDy1 = cy1

                // 2px step search [-2, 0, +2] then 1px step search [-1, 0, +1]
                for (oy in -2..2 step 2) {
                    for (ox in -2..2 step 2) {
                        val sad = computeRegionSad(refY, altY, w, h, x1Start, x1End, y1Start, y1End, cx1 + ox, cy1 + oy, stride1)
                        if (sad < bestSad1) {
                            bestSad1 = sad
                            bestDx1 = cx1 + ox
                            bestDy1 = cy1 + oy
                        }
                    }
                }
                cx1 = bestDx1
                cy1 = bestDy1
                for (oy in -1..1) {
                    for (ox in -1..1) {
                        if (ox == 0 && oy == 0) continue
                        val sad = computeRegionSad(refY, altY, w, h, x1Start, x1End, y1Start, y1End, cx1 + ox, cy1 + oy, stride1)
                        if (sad < bestSad1) {
                            bestSad1 = sad
                            bestDx1 = cx1 + ox
                            bestDy1 = cy1 + oy
                        }
                    }
                }

                rawDx[tIdx] = bestDx1
                rawDy[tIdx] = bestDy1
            }
        }

        // Median outlier filtering so flat dark sky/wall patches cannot drift from surrounding mesh
        val sortedX = rawDx.sortedArray()
        val sortedY = rawDy.sortedArray()
        val medX = sortedX[sortedX.size / 2]
        val medY = sortedY[sortedY.size / 2]

        for (i in rawDx.indices) {
            if (abs(rawDx[i] - medX) > 14 || abs(rawDy[i] - medY) > 14) {
                outDx[i] = medX
                outDy[i] = medY
            } else {
                outDx[i] = rawDx[i]
                outDy[i] = rawDy[i]
            }
        }
    }

    private fun computeRegionSad(
        ref: ByteArray,
        alt: ByteArray,
        w: Int,
        h: Int,
        xStart: Int,
        xEnd: Int,
        yStart: Int,
        yEnd: Int,
        dx: Int,
        dy: Int,
        stride: Int
    ): Long {
        var sad = 0L
        var count = 0
        val padX0 = maxOf(xStart, -dx)
        val padX1 = minOf(xEnd, w - dx)
        val padY0 = maxOf(yStart, -dy)
        val padY1 = minOf(yEnd, h - dy)
        if (padX1 <= padX0 || padY1 <= padY0) return Long.MAX_VALUE

        var y = padY0
        while (y < padY1) {
            val rBase = y * w
            val aBase = (y + dy) * w + dx
            var x = padX0
            while (x < padX1) {
                val r = ref[rBase + x].toInt() and 0xFF
                val a = alt[aBase + x].toInt() and 0xFF
                sad += abs(r - a)
                count++
                x += stride
            }
            y += stride
        }
        return if (count == 0) Long.MAX_VALUE else (sad * 1024L) / count
    }

    private fun downsampleFactor4(src: ByteArray, w: Int, h: Int, dstW: Int, dstH: Int): ByteArray {
        val out = ByteArray(dstW * dstH)
        for (dy in 0 until dstH) {
            val sy = (dy * 4).coerceAtMost(h - 4).coerceAtLeast(0)
            val r0 = sy * w
            val r1 = (sy + 2).coerceAtMost(h - 1) * w
            val outBase = dy * dstW
            for (dx in 0 until dstW) {
                val sx = (dx * 4).coerceAtMost(w - 4).coerceAtLeast(0)
                val sx2 = (sx + 2).coerceAtMost(w - 1)
                val sum = (src[r0 + sx].toInt() and 0xFF) +
                    (src[r0 + sx2].toInt() and 0xFF) +
                    (src[r1 + sx].toInt() and 0xFF) +
                    (src[r1 + sx2].toInt() and 0xFF)
                out[outBase + dx] = (sum ushr 2).toByte()
            }
        }
        return out
    }

    private fun downsampleFactor2(src: ByteArray, w: Int, h: Int, dstW: Int, dstH: Int): ByteArray {
        val out = ByteArray(dstW * dstH)
        for (dy in 0 until dstH) {
            val sy = (dy * 2).coerceAtMost(h - 1)
            val sy2 = (sy + 1).coerceAtMost(h - 1)
            val r0 = sy * w
            val r1 = sy2 * w
            val outBase = dy * dstW
            for (dx in 0 until dstW) {
                val sx = (dx * 2).coerceAtMost(w - 1)
                val sx2 = (sx + 1).coerceAtMost(w - 1)
                val sum = (src[r0 + sx].toInt() and 0xFF) +
                    (src[r0 + sx2].toInt() and 0xFF) +
                    (src[r1 + sx].toInt() and 0xFF) +
                    (src[r1 + sx2].toInt() and 0xFF)
                out[outBase + dx] = (sum ushr 2).toByte()
            }
        }
        return out
    }

    private fun computeMeanLuma(ds8: ByteArray): Float {
        if (ds8.isEmpty()) return 64f
        var sum = 0L
        for (b in ds8) sum += (b.toInt() and 0xFF)
        return sum.toFloat() / ds8.size
    }

    private inline fun runParallelBands(totalRows: Int, crossinline task: (start: Int, end: Int) -> Unit) {
        if (totalRows < WORKER_THREADS * 4) {
            task(0, totalRows)
            return
        }
        val bands = WORKER_THREADS
        val latch = CountDownLatch(bands)
        val rowsPerBand = (totalRows + bands - 1) / bands
        for (b in 0 until bands) {
            val start = b * rowsPerBand
            val end = minOf(totalRows, start + rowsPerBand)
            if (start >= end) {
                latch.countDown()
                continue
            }
            workerPool.execute {
                try {
                    task(start, end)
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
    }
}
