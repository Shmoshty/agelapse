package com.agelapse.app.data

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat

data class CameraRollPhoto(
    val mediaId: Long,
    val uri: Uri,
    val displayName: String,
    val takenMillis: Long,
    val isPending: Boolean = false
)

data class CameraSessionScan(
    val readyPhotos: List<CameraRollPhoto>,
    val hasPendingPhotos: Boolean
)

object CameraRollScanner {

    fun mediaReadPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun hasMediaReadPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, mediaReadPermission()) == PackageManager.PERMISSION_GRANTED

    internal fun isCameraRollPath(relativePath: String?): Boolean {
        if (relativePath.isNullOrBlank()) return false
        val normalized = relativePath.replace('\\', '/').trim().lowercase()
        if (normalized.contains("screenshot")) return false
        return normalized.startsWith("dcim/camera") ||
            normalized.startsWith("dcim/100") ||
            normalized == "dcim/" ||
            normalized == "dcim"
    }

    /**
     * Captures the latest camera-roll MediaStore IDs right before launching the phone's camera app
     * so we can deterministically isolate only newly taken photos on return.
     */
    fun snapshotRecentCameraIds(context: Context, limit: Int = 50): Set<Long> {
        if (!hasMediaReadPermission(context)) return emptySet()
        return queryCameraPhotos(context, sinceMillis = 0L, limit = limit, includePending = true)
            .map { it.mediaId }
            .toSet()
    }

    /**
     * Finds newly captured camera-roll photos taken after [startedAtMillis] that were not
     * present in [baselineIds]. Reports [CameraSessionScan.hasPendingPhotos] when Pixel Camera
     * is still finishing HDR+ processing so the caller can briefly re-check.
     */
    fun querySessionPhotos(
        context: Context,
        startedAtMillis: Long,
        baselineIds: Set<Long>
    ): CameraSessionScan {
        if (!hasMediaReadPermission(context)) {
            return CameraSessionScan(emptyList(), hasPendingPhotos = false)
        }
        val windowStart = (startedAtMillis - 6_000L).coerceAtLeast(0L)
        val recent = queryCameraPhotos(context, sinceMillis = windowStart, limit = 40, includePending = true)
            .filter { it.mediaId !in baselineIds }
        val hasPending = recent.any { it.isPending }
        val ready = recent
            .filterNot { it.isPending }
            .sortedBy { it.takenMillis }
        return CameraSessionScan(readyPhotos = ready, hasPendingPhotos = hasPending)
    }

    /**
     * Queries finished camera-roll photos from the last [lookbackDays] days (newest first).
     */
    fun queryRecentCameraPhotos(
        context: Context,
        lookbackDays: Int = 7,
        limit: Int = 36
    ): List<CameraRollPhoto> {
        if (!hasMediaReadPermission(context)) return emptyList()
        val sinceMillis = System.currentTimeMillis() - lookbackDays.coerceIn(1, 30) * 24L * 60L * 60L * 1000L
        return queryCameraPhotos(context, sinceMillis = sinceMillis, limit = limit, includePending = false)
    }

    private fun queryCameraPhotos(
        context: Context,
        sinceMillis: Long,
        limit: Int,
        includePending: Boolean
    ): List<CameraRollPhoto> {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.IS_PENDING
        )
        val selectionParts = mutableListOf<String>()
        val selectionArgs = mutableListOf<String>()

        if (!includePending) {
            selectionParts.add("${MediaStore.Images.Media.IS_PENDING} = 0")
        }
        if (sinceMillis > 0L) {
            val sinceSec = sinceMillis / 1000L
            selectionParts.add(
                "(${MediaStore.Images.Media.DATE_TAKEN} >= ? OR ${MediaStore.Images.Media.DATE_ADDED} >= ?)"
            )
            selectionArgs.add(sinceMillis.toString())
            selectionArgs.add(sinceSec.toString())
        }
        selectionParts.add("${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?")
        selectionArgs.add("DCIM/%")

        val selection = selectionParts.joinToString(" AND ")
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"

        val results = ArrayList<CameraRollPhoto>()
        runCatching {
            val cursor = if (includePending && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs.toTypedArray())
                    putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sortOrder)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    queryArgs,
                    null
                )
            } else {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs.toTypedArray(),
                    sortOrder
                )
            }
            cursor?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val pendingCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.IS_PENDING)

                while (cursor.moveToNext() && results.size < limit) {
                    val relPath = cursor.getString(pathCol)
                    if (!isCameraRollPath(relPath)) continue
                    val id = cursor.getLong(idCol)
                    val displayName = cursor.getString(nameCol) ?: "IMG_$id.jpg"
                    val dateTaken = cursor.getLong(takenCol)
                    val dateAddedMs = cursor.getLong(addedCol) * 1000L
                    val effectiveTime = when {
                        dateTaken > 946684800000L -> dateTaken
                        else -> ImageUtils.parseTimestampFromFileName(displayName) ?: dateAddedMs
                    }
                    if (sinceMillis > 0L && effectiveTime < sinceMillis && dateAddedMs < sinceMillis) {
                        continue
                    }
                    val isPending = cursor.getInt(pendingCol) != 0
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    results.add(
                        CameraRollPhoto(
                            mediaId = id,
                            uri = uri,
                            displayName = displayName,
                            takenMillis = effectiveTime,
                            isPending = isPending
                        )
                    )
                }
            }
        }
        return results
    }
}
