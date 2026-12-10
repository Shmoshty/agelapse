package com.agelapse.app.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns

/**
 * Resolves raw photo source URIs (MediaStore, Android Photo Picker, SAF, or Share intents)
 * into verified local MediaStore image URIs safe to pass to [MediaStore.createDeleteRequest].
 *
 * Passing a non-MediaStore URI (such as a Photo Picker URI, cloud-only Google Photos URI,
 * or an already-deleted MediaStore ID) causes [MediaStore.createDeleteRequest] to throw
 * [IllegalArgumentException] and abort the entire batch.
 */
object MediaDeleteResolver {

    const val MAX_URIS_PER_DELETE_REQUEST = 100

    private val LOCAL_PICKER_PROVIDERS = setOf(
        "com.android.providers.media.photopicker",
        "com.android.providers.media.local"
    )

    data class ResolvedDeleteBatch(
        val localMediaUris: List<Uri>,
        val skippedCount: Int
    )

    internal data class SourceMetadata(
        val displayName: String?,
        val sizeBytes: Long?
    )

    /**
     * Returns true when [uriString] already points to an external local MediaStore image row
     * (e.g. `content://media/external/images/media/12345`).
     */
    internal fun isDirectLocalMediaStoreImageUri(uriString: String): Boolean {
        val lower = uriString.lowercase()
        if (!lower.startsWith("content://media/")) return false
        val path = uriString.substringAfter("content://media/", "")
        val segments = path.split('/').filter { it.isNotEmpty() }
        // Expected: <volume>/images/media/<numericId>
        if (segments.size < 4) return false
        val volume = segments[0].lowercase()
        if (volume != "external" && volume != "external_primary") return false
        if (segments[1].lowercase() != "images" || segments[2].lowercase() != "media") return false
        return segments[3].toLongOrNull() != null
    }

    /**
     * Extracts the local MediaStore `_ID` from an Android Photo Picker URI ONLY when its
     * authority segment is a local MediaProvider (`com.android.providers.media.photopicker` or
     * `com.android.providers.media.local`).
     *
     * Returns `null` for cloud Photo Picker URIs (such as `com.google.android.apps.photos.cloudpicker`)
     * so a cloud ID is never mistaken for an unrelated local MediaStore `_ID`.
     */
    internal fun parseLocalPhotoPickerMediaId(uriString: String): Long? {
        val lower = uriString.lowercase()
        if (!lower.startsWith("content://media/")) return null
        val path = uriString.substringAfter("content://media/", "").substringBefore('?')
        val segments = path.split('/').filter { it.isNotEmpty() }
        // Expected:
        //   picker/<userId>/<authority>/media/<id>
        //   picker_get_content/<userId>/<authority>/media/<id>
        //   picker/<authority>/media/<id> (older/variant layout)
        if (segments.size < 4) return null
        val root = segments[0].lowercase()
        if (root != "picker" && root != "picker_get_content") return null

        val mediaKeywordIdx = segments.indexOfLast { it.equals("media", ignoreCase = true) }
        if (mediaKeywordIdx < 2 || mediaKeywordIdx >= segments.lastIndex) return null
        val providerAuthority = segments[mediaKeywordIdx - 1].lowercase()
        if (providerAuthority !in LOCAL_PICKER_PROVIDERS) return null

        return segments[mediaKeywordIdx + 1].toLongOrNull()?.takeIf { it > 0L }
    }

    /**
     * Splits a list of URIs into fixed-size chunks so large imports never exceed Android's
     * Binder/IPC transaction size limits for [MediaStore.createDeleteRequest].
     */
    internal fun <T> chunkForDeletePrompt(items: List<T>, chunkSize: Int = MAX_URIS_PER_DELETE_REQUEST): List<List<T>> {
        if (items.isEmpty()) return emptyList()
        val safeSize = chunkSize.coerceAtLeast(1)
        return items.chunked(safeSize)
    }

    /**
     * Resolves [sourceUriStrings] to verified, existing local MediaStore image URIs.
     * Unresolvable or cloud-only URIs are excluded and tallied in [ResolvedDeleteBatch.skippedCount].
     */
    fun resolveLocalMediaStoreUris(
        context: Context,
        sourceUriStrings: List<String>
    ): ResolvedDeleteBatch {
        if (sourceUriStrings.isEmpty()) return ResolvedDeleteBatch(emptyList(), 0)
        val resolver = context.contentResolver
        val seenCanonical = LinkedHashSet<String>()
        val resolved = ArrayList<Uri>(sourceUriStrings.size)
        var skipped = 0

        for (raw in sourceUriStrings.distinct()) {
            val uri = runCatching { Uri.parse(raw) }.getOrNull()
            if (uri == null) {
                skipped++
                continue
            }
            val localUri = resolveSingleUri(context, resolver, uri, raw)
            if (localUri != null) {
                val key = localUri.toString()
                if (seenCanonical.add(key)) {
                    resolved.add(localUri)
                }
            } else {
                skipped++
            }
        }
        return ResolvedDeleteBatch(localMediaUris = resolved, skippedCount = skipped)
    }

    /**
     * Counts how many of [mediaUris] still exist as non-trashed rows in MediaStore.
     * Used after [MediaStore.createDeleteRequest] returns `RESULT_OK` to verify actual deletion.
     */
    fun countExistingMediaUris(context: Context, mediaUris: List<Uri>): Int {
        if (mediaUris.isEmpty()) return 0
        val resolver = context.contentResolver
        var remaining = 0
        for (uri in mediaUris) {
            if (mediaRowExists(resolver, uri)) {
                remaining++
            }
        }
        return remaining
    }

    private fun resolveSingleUri(
        context: Context,
        resolver: ContentResolver,
        uri: Uri,
        raw: String
    ): Uri? {
        val canQueryMediaStore = CameraRollScanner.hasMediaReadPermission(context)

        // 1. Direct external MediaStore image URI
        if (isDirectLocalMediaStoreImageUri(raw)) {
            return if (!canQueryMediaStore || mediaRowExists(resolver, uri)) uri else null
        }

        // 2. Local Android Photo Picker URI -> reconstruct MediaStore URI.
        // Only local MediaProvider picker authorities reach here (cloud picker URIs return null above).
        val pickerLocalId = parseLocalPhotoPickerMediaId(raw)
        if (pickerLocalId != null) {
            val candidate = ContentUris.withAppendedId(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                pickerLocalId
            )
            if (!canQueryMediaStore || mediaRowMatchesSource(resolver, candidate, uri)) {
                return candidate
            }
        }

        // 3. SAF / DocumentsProvider URI (e.g. com.android.providers.media.documents)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mediaUri = runCatching { MediaStore.getMediaUri(context, uri) }.getOrNull()
            if (mediaUri != null &&
                isDirectLocalMediaStoreImageUri(mediaUri.toString()) &&
                (!canQueryMediaStore || mediaRowExists(resolver, mediaUri))
            ) {
                return mediaUri
            }
        }

        // 4. Fallback for Share-to-Agelapse / Google Photos content provider / cloud picker URIs
        // that also have an unambiguous local copy on device storage.
        if (canQueryMediaStore) {
            val meta = querySourceMetadata(resolver, uri)
            if (!meta.displayName.isNullOrBlank() && meta.sizeBytes != null && meta.sizeBytes > 0L) {
                val matched = findUniqueLocalMediaStoreMatch(resolver, meta.displayName, meta.sizeBytes)
                if (matched != null) return matched
            }
        }

        return null
    }

    private fun mediaRowExists(resolver: ContentResolver, uri: Uri): Boolean {
        return runCatching {
            resolver.query(
                uri,
                arrayOf(MediaStore.Images.Media._ID),
                null,
                null,
                null
            )?.use { cursor -> cursor.moveToFirst() } ?: false
        }.getOrDefault(false)
    }

    private fun mediaRowMatchesSource(
        resolver: ContentResolver,
        candidateMediaUri: Uri,
        originalPickerUri: Uri
    ): Boolean {
        val candidateMeta = queryMediaStoreMetadata(resolver, candidateMediaUri) ?: return false
        val pickerMeta = querySourceMetadata(resolver, originalPickerUri)
        if (!pickerMeta.displayName.isNullOrBlank() && !candidateMeta.displayName.isNullOrBlank()) {
            if (!pickerMeta.displayName.equals(candidateMeta.displayName, ignoreCase = true)) {
                return false
            }
        }
        if (pickerMeta.sizeBytes != null && pickerMeta.sizeBytes > 0L &&
            candidateMeta.sizeBytes != null && candidateMeta.sizeBytes > 0L
        ) {
            if (pickerMeta.sizeBytes != candidateMeta.sizeBytes) {
                return false
            }
        }
        return true
    }

    private fun queryMediaStoreMetadata(resolver: ContentResolver, uri: Uri): SourceMetadata? {
        return runCatching {
            resolver.query(
                uri,
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.SIZE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                SourceMetadata(
                    displayName = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else null,
                    sizeBytes = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else null
                )
            }
        }.getOrNull()
    }

    private fun querySourceMetadata(resolver: ContentResolver, uri: Uri): SourceMetadata {
        return runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use SourceMetadata(null, null)
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                SourceMetadata(
                    displayName = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else null,
                    sizeBytes = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else null
                )
            } ?: SourceMetadata(null, null)
        }.getOrDefault(SourceMetadata(null, null))
    }

    private fun findUniqueLocalMediaStoreMatch(
        resolver: ContentResolver,
        displayName: String,
        sizeBytes: Long
    ): Uri? {
        return runCatching {
            val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND " +
                "${MediaStore.Images.Media.SIZE} = ? AND " +
                "${MediaStore.Images.Media.IS_PENDING} = 0"
            val args = arrayOf(displayName, sizeBytes.toString())
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                args,
                null
            )?.use { cursor ->
                if (cursor.count != 1 || !cursor.moveToFirst()) return@use null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            }
        }.getOrNull()
    }
}
