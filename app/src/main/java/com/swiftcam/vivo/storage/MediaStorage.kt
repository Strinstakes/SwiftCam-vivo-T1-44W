package com.swiftcam.vivo.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PendingMediaTarget(
    val uri: Uri,
    val pfd: ParcelFileDescriptor
)

data class SavedMediaResult(
    val uri: Uri,
    val isVideo: Boolean
)

object MediaStorage {

    private const val ALBUM_FOLDER = "DCIM/SwiftCam"

    private fun timestampName(prefix: String): String {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
        return "${prefix}_${fmt.format(Date())}"
    }

    /**
     * Streams JPEG bytes directly into MediaStore without touching app cacheDir.
     */
    fun saveJpegBytes(context: Context, jpegBytes: ByteArray): Uri? {
        val resolver = context.contentResolver
        val fileName = "${timestampName("IMG")}.jpg"
        val nowMs = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM_FOLDER)
            put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jpegBytes)
                out.flush()
            } ?: throw IllegalStateException("Failed to open MediaStore output stream")

            values.clear()
            putImageDimensionsIfValid(values, jpegBytes)
            values.put(MediaStore.Images.Media.SIZE, jpegBytes.size.toLong())
            values.put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /**
     * Streams HDR fused JPEG bytes directly to MediaStore and copies EXIF tags (orientation,
     * shutter speed, ISO, focal length) from [referenceExifBytes] via the FileDescriptor.
     */
    fun saveJpegBytesWithExifFrom(
        context: Context,
        jpegBytes: ByteArray,
        referenceExifBytes: ByteArray
    ): Uri? {
        val resolver = context.contentResolver
        val fileName = "${timestampName("HDR")}.jpg"
        val nowMs = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM_FOLDER)
            put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jpegBytes)
                out.flush()
            } ?: throw IllegalStateException("Failed to open MediaStore output stream")

            var orientationDeg: Int? = null
            runCatching {
                val src = ExifInterface(ByteArrayInputStream(referenceExifBytes))
                orientationDeg = when (src.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
                resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    val dst = ExifInterface(pfd.fileDescriptor)
                    val tags = arrayOf(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.TAG_MAKE,
                        ExifInterface.TAG_MODEL,
                        ExifInterface.TAG_DATETIME,
                        ExifInterface.TAG_DATETIME_ORIGINAL,
                        ExifInterface.TAG_EXPOSURE_TIME,
                        ExifInterface.TAG_F_NUMBER,
                        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                        ExifInterface.TAG_FOCAL_LENGTH
                    )
                    for (tag in tags) {
                        src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
                    }
                    dst.saveAttributes()
                }
            }

            values.clear()
            putImageDimensionsIfValid(values, jpegBytes)
            orientationDeg?.let { values.put(MediaStore.Images.Media.ORIENTATION, it) }
            values.put(MediaStore.Images.Media.SIZE, jpegBytes.size.toLong())
            values.put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    fun yuv420888ToJpegBytes(image: Image, jpegQuality: Int = 96): ByteArray? {
        val width = image.width
        val height = image.height
        val planes = image.planes
        if (width <= 0 || height <= 0 || planes.size < 3) return null

        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        val ySize = width * height
        val uvSize = (width / 2) * (height / 2)
        val nv21 = ByteArray(ySize + uvSize * 2)

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        if (yPixelStride == 1 && yRowStride == width) {
            yBuf.get(nv21, 0, ySize)
        } else {
            val rowBytes = ByteArray(yRowStride)
            var outPos = 0
            for (row in 0 until height) {
                yBuf.position(row * yRowStride)
                val toRead = minOf(yRowStride, yBuf.remaining())
                yBuf.get(rowBytes, 0, toRead)
                if (yPixelStride == 1) {
                    System.arraycopy(rowBytes, 0, nv21, outPos, width)
                    outPos += width
                } else {
                    for (col in 0 until width) {
                        nv21[outPos++] = rowBytes[col * yPixelStride]
                    }
                }
            }
        }

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride
        val chromaHeight = height / 2
        val chromaWidth = width / 2
        var uvOut = ySize

        val uRow = ByteArray(uRowStride)
        val vRow = ByteArray(vRowStride)
        for (row in 0 until chromaHeight) {
            vBuf.position(row * vRowStride)
            vBuf.get(vRow, 0, minOf(vRowStride, vBuf.remaining()))
            uBuf.position(row * uRowStride)
            uBuf.get(uRow, 0, minOf(uRowStride, uBuf.remaining()))

            for (col in 0 until chromaWidth) {
                nv21[uvOut++] = vRow[col * vPixelStride]
                nv21[uvOut++] = uRow[col * uPixelStride]
            }
        }

        val baos = ByteArrayOutputStream(ySize / 3)
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val ok = yuvImage.compressToJpeg(Rect(0, 0, width, height), jpegQuality.coerceIn(75, 100), baos)
        return if (ok) baos.toByteArray() else null
    }

    fun saveYuvJpegBytesWithExif(
        context: Context,
        jpegBytes: ByteArray,
        jpegOrientation: Int,
        exposureNs: Long?,
        iso: Int?
    ): Uri? {
        val resolver = context.contentResolver
        val fileName = "${timestampName("IMG")}.jpg"
        val nowMs = System.currentTimeMillis()
        val normalizedOri = (jpegOrientation % 360 + 360) % 360
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM_FOLDER)
            put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            put(MediaStore.Images.Media.ORIENTATION, normalizedOri)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jpegBytes)
                out.flush()
            } ?: throw IllegalStateException("Failed to open MediaStore output stream")

            runCatching {
                val exifOri = when (normalizedOri) {
                    90 -> ExifInterface.ORIENTATION_ROTATE_90
                    180 -> ExifInterface.ORIENTATION_ROTATE_180
                    270 -> ExifInterface.ORIENTATION_ROTATE_270
                    else -> ExifInterface.ORIENTATION_NORMAL
                }
                resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    val exif = ExifInterface(pfd.fileDescriptor)
                    exif.setAttribute(ExifInterface.TAG_ORIENTATION, exifOri.toString())
                    exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                    exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                    val dateStr = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(nowMs))
                    exif.setAttribute(ExifInterface.TAG_DATETIME, dateStr)
                    exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateStr)
                    if (exposureNs != null && exposureNs > 0L) {
                        exif.setAttribute(
                            ExifInterface.TAG_EXPOSURE_TIME,
                            String.format(Locale.US, "%.6f", exposureNs / 1_000_000_000.0)
                        )
                    }
                    if (iso != null && iso > 0) {
                        exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
                    }
                    exif.saveAttributes()
                }
            }

            values.clear()
            putImageDimensionsIfValid(values, jpegBytes)
            values.put(MediaStore.Images.Media.ORIENTATION, normalizedOri)
            values.put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
            values.put(MediaStore.Images.Media.SIZE, jpegBytes.size.toLong())
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun putImageDimensionsIfValid(values: ContentValues, jpegBytes: ByteArray) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) {
            values.put(MediaStore.Images.Media.WIDTH, opts.outWidth)
            values.put(MediaStore.Images.Media.HEIGHT, opts.outHeight)
        }
    }

    /**
     * Streams a RAW DNG capture directly to MediaStore via DngCreator.
     */
    fun saveRawDng(
        context: Context,
        characteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult,
        rawImage: Image,
        jpegOrientation: Int
    ): Uri? {
        val resolver = context.contentResolver
        val fileName = "${timestampName("RAW")}.dng"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, ALBUM_FOLDER)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            val exifOri = when ((jpegOrientation % 360 + 360) % 360) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            resolver.openOutputStream(uri)?.use { out ->
                DngCreator(characteristics, captureResult).use { dng ->
                    dng.setOrientation(exifOri)
                    dng.writeImage(out, rawImage)
                }
            } ?: throw IllegalStateException("Failed to open DNG output stream")

            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    fun createPendingVideoTarget(context: Context): PendingMediaTarget? {
        val resolver = context.contentResolver
        val fileName = "${timestampName("VID")}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, ALBUM_FOLDER)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val pfd = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
        if (pfd == null) {
            runCatching { resolver.delete(uri, null, null) }
            return null
        }
        return PendingMediaTarget(uri, pfd)
    }

    fun finalizePendingVideo(context: Context, target: PendingMediaTarget): Uri? {
        runCatching { target.pfd.close() }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        return try {
            resolver.update(target.uri, values, null, null)
            target.uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(target.uri, null, null) }
            null
        }
    }

    fun discardPendingVideo(context: Context, target: PendingMediaTarget?) {
        if (target == null) return
        runCatching { target.pfd.close() }
        runCatching { context.contentResolver.delete(target.uri, null, null) }
    }

    /**
     * Sweeps any orphaned 0-byte pending videos owned by this app (e.g., if OS killed app while idle).
     */
    fun sweepOrphanPendingMedia(context: Context) {
        val resolver = context.contentResolver
        val pkg = context.packageName
        runCatching {
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.SIZE,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME
            )
            val selection = "${MediaStore.MediaColumns.IS_PENDING} = 1 AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?"
            val queryUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            // Include pending rows explicitly via MATCH_INCLUDE
            val bundle = android.os.Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(pkg))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(queryUri, projection, bundle, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                while (cursor.moveToNext()) {
                    val size = cursor.getLong(sizeCol)
                    if (size <= 0L) {
                        val id = cursor.getLong(idCol)
                        val rowUri = ContentUris.withAppendedId(queryUri, id)
                        runCatching { resolver.delete(rowUri, null, null) }
                    }
                }
            }
        }
    }

    /**
     * Decodes a tiny in-memory circular preview thumbnail without caching anything on disk.
     */
    fun decodeMicroThumbnail(
        jpegBytes: ByteArray,
        targetSizePx: Int = 128,
        fallbackRotationDeg: Float = 0f
    ): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, boundsOpts)
        val w = boundsOpts.outWidth
        val h = boundsOpts.outHeight
        if (w <= 0 || h <= 0) return null

        var sample = 1
        while (w / sample > targetSizePx * 2 && h / sample > targetSizePx * 2) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts) ?: return null

        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(jpegBytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
        }.getOrDefault(ExifInterface.ORIENTATION_UNDEFINED)

        val deg = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            ExifInterface.ORIENTATION_NORMAL -> 0f
            else -> fallbackRotationDeg
        }
        if (deg == 0f) return bmp

        val matrix = Matrix().apply { postRotate(deg) }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        if (rotated !== bmp) bmp.recycle()
        return rotated
    }

    fun loadLatestMedia(context: Context): SavedMediaResult? {
        val resolver = context.contentResolver
        var latestPhotoUri: Uri? = null
        var latestPhotoDate = -1L
        var latestVideoUri: Uri? = null
        var latestVideoDate = -1L

        val imgProj = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED)
        val imgBundle = android.os.Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SORT_COLUMNS,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )
            putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
        }
        runCatching {
            resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imgProj, imgBundle, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        latestPhotoDate = c.getLong(1)
                        latestPhotoUri = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                    }
                }
        }

        val vidProj = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DATE_ADDED)
        val vidBundle = android.os.Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SORT_COLUMNS,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )
            putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
        }
        runCatching {
            resolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, vidProj, vidBundle, null)
                ?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        latestVideoDate = c.getLong(1)
                        latestVideoUri = ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                    }
                }
        }

        return when {
            latestPhotoUri == null && latestVideoUri == null -> null
            latestVideoDate > latestPhotoDate && latestVideoUri != null ->
                SavedMediaResult(latestVideoUri!!, isVideo = true)
            latestPhotoUri != null ->
                SavedMediaResult(latestPhotoUri!!, isVideo = false)
            else -> latestVideoUri?.let { SavedMediaResult(it, isVideo = true) }
        }
    }

    fun loadMicroThumbnailFromUri(context: Context, uri: Uri, sizePx: Int = 128): Bitmap? {
        return runCatching {
            context.contentResolver.loadThumbnail(uri, android.util.Size(sizePx, sizePx), null)
        }.getOrNull()
    }
}
