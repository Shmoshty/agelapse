package com.agelapse.app.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max

object ImageUtils {

    private const val MAX_STORED_LONG_EDGE = 2048
    private const val MAX_DISK_THUMB_CACHE_BYTES = 32L * 1024L * 1024L
    private const val DISK_THUMB_CACHE_DIR = "thumb_cache_v1"
    private val FILENAME_TIMESTAMP_REGEX = Regex("""(20\d{2})(\d{2})(\d{2})[_T-](\d{2})(\d{2})(\d{2})""")
    private val diskCacheWriteCount = java.util.concurrent.atomic.AtomicInteger(0)

    private val memoryCache: LruCache<String, Bitmap> by lazy {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
        val cacheKb = (maxKb / 6).coerceIn(16 * 1024, 96 * 1024)
        object : LruCache<String, Bitmap>(cacheKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    fun getCachedBitmap(key: String): Bitmap? {
        val bmp = memoryCache.get(key)
        return if (bmp != null && !bmp.isRecycled) bmp else null
    }

    fun putCachedBitmap(key: String, bitmap: Bitmap) {
        if (!bitmap.isRecycled) {
            memoryCache.put(key, bitmap)
        }
    }

    fun evictCachePrefix(prefix: String) {
        val snapshot = memoryCache.snapshot()
        for (k in snapshot.keys) {
            if (k.startsWith(prefix)) {
                memoryCache.remove(k)
            }
        }
    }

    fun clearCache() {
        memoryCache.evictAll()
    }

    private fun diskThumbFile(cacheDir: File, cacheKey: String): File {
        val dir = File(cacheDir, DISK_THUMB_CACHE_DIR)
        val digest = MessageDigest.getInstance("SHA-256").digest(cacheKey.toByteArray(Charsets.UTF_8))
        val hex = buildString(32) {
            for (i in 0 until 16) {
                val b = digest[i].toInt() and 0xFF
                append("0123456789abcdef"[b ushr 4])
                append("0123456789abcdef"[b and 0x0F])
            }
        }
        return File(dir, "$hex.jpg")
    }

    fun getDiskCachedThumbnail(cacheDir: File, cacheKey: String): Bitmap? {
        val file = diskThumbFile(cacheDir, cacheKey)
        if (!file.exists()) return null
        val bmp = runCatching {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            )
        }.getOrNull()
        if (bmp != null) {
            runCatching { file.setLastModified(System.currentTimeMillis()) }
            putCachedBitmap(cacheKey, bmp)
        } else {
            runCatching { file.delete() }
        }
        return bmp
    }

    fun putDiskCachedThumbnail(cacheDir: File, cacheKey: String, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val file = diskThumbFile(cacheDir, cacheKey)
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            if (diskCacheWriteCount.incrementAndGet() % 32 == 0) {
                pruneDiskThumbCache(file.parentFile)
            }
        }
    }

    fun clearDiskThumbnailCache(cacheDir: File) {
        runCatching { File(cacheDir, DISK_THUMB_CACHE_DIR).deleteRecursively() }
    }

    private fun pruneDiskThumbCache(dir: File?) {
        if (dir == null || !dir.isDirectory) return
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= MAX_DISK_THUMB_CACHE_BYTES) return
        val targetBytes = (MAX_DISK_THUMB_CACHE_BYTES * 3L) / 4L
        for (f in files.sortedBy { it.lastModified() }) {
            if (totalBytes <= targetBytes) break
            val len = f.length()
            if (f.delete()) {
                totalBytes -= len
            }
        }
    }

    data class ImportedImageResult(
        val width: Int,
        val height: Int,
        val capturedAtMillis: Long,
        val hasReliableDate: Boolean,
        val analysisBitmap: Bitmap? = null
    )

    data class NormalizedFileResult(
        val width: Int,
        val height: Int,
        val capturedAtMillis: Long,
        val analysisBitmap: Bitmap? = null
    )

    private data class ExifMetadata(
        val orientation: Int,
        val capturedAtMillis: Long?
    )

    /**
     * Decodes a source URI into an upright, high-resolution JPEG stored at [destFile],
     * returning dimensions, capture timestamp, and whether a real capture date was found.
     * When [analysisMaxLongEdge] > 0, also returns an in-memory downscaled bitmap so callers
     * can run face analysis immediately without re-decoding the JPEG from disk.
     */
    fun importUriToJpeg(
        contentResolver: ContentResolver,
        uri: Uri,
        destFile: File,
        analysisMaxLongEdge: Int = 0
    ): ImportedImageResult? {
        val meta = readExifMetadata(contentResolver, uri)
        val orientation = meta.orientation
        val parsedDate = meta.capturedAtMillis
        val hasReliableDate = parsedDate != null
        val capturedAt = parsedDate ?: System.currentTimeMillis()

        // Bounds pass
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, MAX_STORED_LONG_EDGE)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null

        val upright = applyExifOrientationAndCap(raw, orientation, MAX_STORED_LONG_EDGE)
        if (upright !== raw) raw.recycle()

        var transferOwnership = false
        return try {
            destFile.parentFile?.mkdirs()
            FileOutputStream(destFile).use { out ->
                upright.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            val analysisBmp = if (analysisMaxLongEdge > 0) {
                val scaled = scaleDownIfExceeds(upright, analysisMaxLongEdge)
                if (scaled === upright) transferOwnership = true
                scaled
            } else {
                null
            }
            ImportedImageResult(
                width = upright.width,
                height = upright.height,
                capturedAtMillis = capturedAt,
                hasReliableDate = hasReliableDate,
                analysisBitmap = analysisBmp
            )
        } finally {
            if (!transferOwnership) {
                upright.recycle()
            }
        }
    }

    /**
     * Normalizes an already-saved file (e.g. from CameraX capture) to upright orientation and max edge.
     */
    fun normalizeFileInPlace(file: File): Triple<Int, Int, Long>? {
        val res = normalizeFileInPlaceWithBitmap(file, analysisMaxLongEdge = 0) ?: return null
        return Triple(res.width, res.height, res.capturedAtMillis)
    }

    fun normalizeFileInPlaceWithBitmap(
        file: File,
        analysisMaxLongEdge: Int = 1400
    ): NormalizedFileResult? {
        val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull()
        val orientation = exif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        ) ?: ExifInterface.ORIENTATION_NORMAL
        val capturedAt = parseExifDate(exif) ?: file.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis()

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val sampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, MAX_STORED_LONG_EDGE)
        val raw = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return null

        val upright = applyExifOrientationAndCap(raw, orientation, MAX_STORED_LONG_EDGE)
        if (upright !== raw) raw.recycle()

        var transferOwnership = false
        return try {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                upright.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            val analysisBmp = if (analysisMaxLongEdge > 0) {
                val scaled = scaleDownIfExceeds(upright, analysisMaxLongEdge)
                if (scaled === upright) transferOwnership = true
                scaled
            } else {
                null
            }
            NormalizedFileResult(
                width = upright.width,
                height = upright.height,
                capturedAtMillis = capturedAt,
                analysisBitmap = analysisBmp
            )
        } finally {
            if (!transferOwnership) {
                upright.recycle()
            }
        }
    }

    private fun scaleDownIfExceeds(src: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = max(src.width, src.height)
        if (longEdge <= maxEdge) return src
        val scale = maxEdge.toFloat() / longEdge.toFloat()
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    /**
     * Rotates a stored image file by [degrees] (90, 180, 270) in place and returns new (w, h).
     */
    fun rotateFileInPlace(file: File, degrees: Int): Pair<Int, Int>? {
        val raw = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (rotated !== raw) raw.recycle()
        return try {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                rotated.compress(Bitmap.CompressFormat.JPEG, 93, out)
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            rotated.width to rotated.height
        } finally {
            rotated.recycle()
        }
    }

    fun decodeSampledBitmap(
        file: File,
        maxLongEdge: Int,
        preferredConfig: Bitmap.Config = Bitmap.Config.ARGB_8888
    ): Bitmap? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxLongEdge)
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = preferredConfig
            }
        )
    }

    /**
     * Decodes a content [uri] into an upright, small in-memory bitmap for fast camera-roll scanning
     * or thumbnails without writing temporary files to disk.
     */
    fun decodeUprightSampledFromUri(
        contentResolver: ContentResolver,
        uri: Uri,
        maxLongEdge: Int
    ): Bitmap? {
        val orientation = readExifOrientation(contentResolver, uri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxLongEdge)
        val raw = runCatching {
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                )
            }
        }.getOrNull() ?: return null

        val upright = applyExifOrientationAndCap(raw, orientation, maxLongEdge)
        if (upright !== raw) raw.recycle()
        return upright
    }

    private fun computeInSampleSize(width: Int, height: Int, maxLongEdge: Int): Int {
        var inSampleSize = 1
        var longEdge = max(width, height)
        while (longEdge / 2 >= maxLongEdge) {
            inSampleSize *= 2
            longEdge /= 2
        }
        return inSampleSize
    }

    private fun applyExifOrientationAndCap(src: Bitmap, orientation: Int, maxEdge: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
        }
        val longEdge = max(src.width, src.height)
        if (longEdge > maxEdge) {
            val scale = maxEdge.toFloat() / longEdge.toFloat()
            matrix.postScale(scale, scale)
        }
        if (matrix.isIdentity) return src
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }

    private fun readExifOrientation(cr: ContentResolver, uri: Uri): Int {
        return runCatching {
            cr.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
    }

    private fun readExifMetadata(cr: ContentResolver, uri: Uri): ExifMetadata {
        var orientation = ExifInterface.ORIENTATION_NORMAL
        var exifDate: Long? = null
        runCatching {
            cr.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
                exifDate = parseExifDate(exif)
            }
        }
        if (exifDate != null) {
            return ExifMetadata(orientation = orientation, capturedAtMillis = exifDate)
        }

        // Fallback to MediaStore DATE_TAKEN, DISPLAY_NAME timestamp, then DATE_MODIFIED
        val fallbackDate = runCatching {
            cr.query(
                uri,
                arrayOf(
                    MediaStore.Images.Media.DATE_TAKEN,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATE_MODIFIED
                ),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val taken = c.getLong(0)
                    if (taken > 946684800000L) return@use taken
                    val displayName = c.getString(1)
                    parseTimestampFromFileName(displayName)?.let { return@use it }
                    val mod = c.getLong(2) * 1000L
                    if (mod > 946684800000L) return@use mod
                }
                null
            }
        }.getOrNull() ?: parseTimestampFromFileName(uri.lastPathSegment)

        return ExifMetadata(orientation = orientation, capturedAtMillis = fallbackDate)
    }

    /**
     * Parses common camera/export filename timestamps like:
     *   PXL_20260907_001256123.jpg, IMG_20260907_001256.jpg, capture-20260907T001256-113.jpg
     */
    internal fun parseTimestampFromFileName(name: String?): Long? {
        if (name.isNullOrBlank()) return null
        val match = FILENAME_TIMESTAMP_REGEX.find(name)
            ?: return null
        val (y, mo, d, h, mi, s) = match.destructured
        val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
            isLenient = false
        }
        return runCatching { sdf.parse("$y$mo$d$h$mi$s")?.time }
            .getOrNull()
            ?.takeIf { it > 946684800000L }
    }

    private fun parseExifDate(exif: ExifInterface?): Long? {
        if (exif == null) return null
        val raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            ?: return null
        val formats = listOf("yyyy:MM:dd HH:mm:ss", "yyyy-MM-dd HH:mm:ss")
        for (pattern in formats) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getDefault()
            }
            val parsed = runCatching { sdf.parse(raw.trim())?.time }.getOrNull()
            if (parsed != null && parsed > 946684800000L) return parsed
        }
        return null
    }
}
