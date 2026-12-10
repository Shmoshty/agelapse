package com.agelapse.app.ui.components

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.EdgeFillStyle
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.render.FrameCompositor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Loads either a fast original thumbnail or a face-aligned square thumbnail asynchronously,
 * backed by [ImageUtils] LRU memory cache for smooth 60fps scrolling.
 */
@Composable
fun PhotoGridThumbnail(
    projectId: String,
    photo: PhotoEntry,
    file: File,
    aligned: Boolean,
    sizePx: Int = 340,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cacheDir = context.cacheDir
    val alignment = photo.activeAlignment
    val lastMod = remember(file.absolutePath, photo.fileName, photo.extraRotationDeg) {
        file.lastModified()
    }
    val cacheKey = remember(projectId, photo.id, aligned, alignment, sizePx, lastMod) {
        if (aligned && alignment != null) {
            "$projectId:${photo.id}:aligned:${alignment.eyeCenterX.toInt()}:${alignment.eyeCenterY.toInt()}:${alignment.effectiveEyeDist.toInt()}:${alignment.rollDeg.toInt()}:$sizePx:$lastMod"
        } else {
            "$projectId:${photo.id}:orig:$sizePx:$lastMod"
        }
    }

    var bitmap by remember(cacheKey) { mutableStateOf(ImageUtils.getCachedBitmap(cacheKey)) }

    LaunchedEffect(cacheKey, file) {
        if (bitmap != null) return@LaunchedEffect
        val loaded = withContext(Dispatchers.Default) {
            ImageUtils.getCachedBitmap(cacheKey)?.let { return@withContext it }
            ImageUtils.getDiskCachedThumbnail(cacheDir, cacheKey)?.let { return@withContext it }

            val src = ImageUtils.decodeSampledBitmap(file, if (aligned) sizePx * 2 else sizePx)
                ?: return@withContext null
            val result = if (aligned && alignment != null) {
                try {
                    val scaleX = src.width.toFloat() / photo.width.coerceAtLeast(1)
                    val scaleY = src.height.toFloat() / photo.height.coerceAtLeast(1)
                    val scaledAlign = alignment.copy(
                        leftEyeX = alignment.leftEyeX * scaleX,
                        leftEyeY = alignment.leftEyeY * scaleY,
                        rightEyeX = alignment.rightEyeX * scaleX,
                        rightEyeY = alignment.rightEyeY * scaleY,
                        eyeCenterX = alignment.eyeCenterX * scaleX,
                        eyeCenterY = alignment.eyeCenterY * scaleY,
                        effectiveEyeDist = alignment.effectiveEyeDist * ((scaleX + scaleY) * 0.5f)
                    )
                    FrameCompositor.renderFrame(
                        src = src,
                        alignment = scaledAlign,
                        lighting = photo.activeLighting,
                        lightingRef = null,
                        config = RenderConfig(
                            faceSize = 0.28f,
                            eyeVerticalAnchor = 0.43f,
                            edgeFillStyle = EdgeFillStyle.LARGE_BLUR,
                            lightingStrength = 0f
                        ),
                        outWidth = sizePx,
                        outHeight = sizePx
                    )
                } finally {
                    src.recycle()
                }
            } else {
                src
            }
            ImageUtils.putCachedBitmap(cacheKey, result)
            ImageUtils.putDiskCachedThumbnail(cacheDir, cacheKey, result)
            result
        }
        bitmap = loaded
    }

    Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
fun FileThumbnail(
    file: File,
    maxEdgePx: Int = 512,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop
) {
    val cacheKey = remember(file.absolutePath, file.lastModified(), maxEdgePx) {
        "file:${file.absolutePath}:${file.lastModified()}:$maxEdgePx"
    }
    var bitmap by remember(cacheKey) { mutableStateOf(ImageUtils.getCachedBitmap(cacheKey)) }

    LaunchedEffect(cacheKey) {
        if (bitmap != null) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            ImageUtils.decodeSampledBitmap(file, maxEdgePx)?.also {
                ImageUtils.putCachedBitmap(cacheKey, it)
            }
        }
        bitmap = loaded
    }

    Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
fun UriThumbnail(
    uri: Uri,
    maxEdgePx: Int = 200,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop
) {
    val context = LocalContext.current
    val cacheKey = remember(uri, maxEdgePx) { "uri:$uri:$maxEdgePx" }
    var bitmap by remember(cacheKey) { mutableStateOf(ImageUtils.getCachedBitmap(cacheKey)) }

    LaunchedEffect(cacheKey) {
        if (bitmap != null) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            ImageUtils.decodeUprightSampledFromUri(context.contentResolver, uri, maxEdgePx)?.also {
                ImageUtils.putCachedBitmap(cacheKey, it)
            }
        }
        bitmap = loaded
    }

    Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        bitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}
