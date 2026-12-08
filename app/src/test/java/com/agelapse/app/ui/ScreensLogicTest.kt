package com.agelapse.app.ui

import com.agelapse.app.data.CameraRollScanner
import com.agelapse.app.model.AppSettings
import com.agelapse.app.model.CameraAspectRatio
import com.agelapse.app.model.CameraFlashMode
import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.Project
import com.agelapse.app.ui.screens.buildComparableFrames
import com.agelapse.app.ui.screens.computeFitViewportSize
import com.agelapse.app.ui.screens.computeGhostFaceSize
import com.agelapse.app.ui.screens.formatZoomLabel
import com.agelapse.app.ui.screens.resolveInitialComparePair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreensLogicTest {

    private fun alignedPhoto(id: String, millis: Long): PhotoEntry {
        val align = FaceAlignment.fromTwoEyes(440f, 450f, 560f, 450f, isManual = false)
        return PhotoEntry(
            id = id,
            fileName = "$id.jpg",
            width = 1000,
            height = 1000,
            capturedAtMillis = millis,
            faces = listOf(DetectedFace(0, FaceBox(350f, 300f, 650f, 650f), align)),
            selectedFaceIndex = 0
        )
    }

    @Test
    fun computeFitViewportSizeMaximizesAreaWithoutOverflow() {
        // Tall portrait container (400 x 600) with 1:1 square -> fills full width (400 x 400)
        val (sqW, sqH) = computeFitViewportSize(400f, 600f, 1f)
        assertEquals(400f, sqW, 0.01f)
        assertEquals(400f, sqH, 0.01f)

        // Tall portrait container (400 x 600) with 9:16 -> fills full height (337.5 x 600)
        val (storyW, storyH) = computeFitViewportSize(400f, 600f, 9f / 16f)
        assertEquals(337.5f, storyW, 0.1f)
        assertEquals(600f, storyH, 0.01f)

        // Tall portrait container (400 x 600) with 3:4 -> fills full width (400 x 533.33)
        val (p34W, p34H) = computeFitViewportSize(400f, 600f, 3f / 4f)
        assertEquals(400f, p34W, 0.01f)
        assertEquals(533.33f, p34H, 0.1f)

        // Landscape container (800 x 300) with 16:9 -> fills full height (533.33 x 300)
        val (landW, landH) = computeFitViewportSize(800f, 300f, 16f / 9f)
        assertEquals(533.33f, landW, 0.1f)
        assertEquals(300f, landH, 0.01f)
    }

    @Test
    fun compareFramesIncludesStandaloneBaseplateAndResolvesAnyPair() {
        val p1 = alignedPhoto("p1", 1_000L)
        val p2 = alignedPhoto("p2", 2_000L)
        val p3 = alignedPhoto("p3", 3_000L)
        val unaligned = PhotoEntry(id = "u", fileName = "u.jpg", width = 1000, height = 1000, capturedAtMillis = 4_000L)
        val standalone = alignedPhoto("sb", 500L)

        val project = Project(
            name = "Test",
            photos = listOf(p2, unaligned, p3, p1),
            standaloneBaseplate = standalone
        )

        val frames = buildComparableFrames(project)
        assertEquals(listOf("sb", "p1", "p2", "p3"), frames.map { it.photo.id })
        assertEquals(true, frames.first().isStandaloneBaseplate)

        // Default pair: active baseplate vs newest aligned photo
        val defaultPair = resolveInitialComparePair(frames, project.activeBaseplate?.id, null, null)
        assertEquals("sb" to "p3", defaultPair)

        // Explicit pair from multi-select: p1 vs p2
        val explicitPair = resolveInitialComparePair(frames, project.activeBaseplate?.id, "p1", "p2")
        assertEquals("p1" to "p2", explicitPair)

        // Opened on the baseplate itself -> pairs with newest other photo
        val fromBase = resolveInitialComparePair(frames, "sb", null, "sb")
        assertNotNull(fromBase)
        assertEquals("p3" to "sb", fromBase)

        // Fewer than 2 aligned frames returns null
        val singleProject = Project(name = "One", photos = listOf(p1, unaligned))
        assertNull(resolveInitialComparePair(buildComparableFrames(singleProject), "p1", null, null))
    }

    @Test
    fun cameraDefaultsMatchNativeAndroidCameraAndZoomLabelsFormatCleanly() {
        val defaults = AppSettings()
        assertEquals(CameraAspectRatio.RATIO_3_4, defaults.cameraAspectRatio)
        assertEquals(CameraFlashMode.OFF, defaults.cameraFlashMode)
        assertEquals(true, defaults.cameraPreferHdr)

        assertEquals("1", formatZoomLabel(1.0f))
        assertEquals("2", formatZoomLabel(2.0f))
        assertEquals("0.5", formatZoomLabel(0.5f))
        assertEquals("0.7", formatZoomLabel(0.68f))

        // Natural arm's-length selfie (eye span 15% of width) stays at 15%
        assertEquals(0.15f, computeGhostFaceSize(3000, 4000, 450f, 1.0f), 0.001f)
        // Tightly cropped close-up baseplate (eye span 35% of width) clamps down to comfortable selfie size (18%)
        assertEquals(0.18f, computeGhostFaceSize(1000, 1000, 350f, 1.0f), 0.001f)
        // User Size slider scales cleanly
        assertEquals(0.12f, computeGhostFaceSize(3000, 4000, 450f, 0.8f), 0.001f)
    }

    @Test
    fun cameraRollPathFilterAcceptsDcimCameraAndRejectsScreenshotsAndDownloads() {
        assertTrue(CameraRollScanner.isCameraRollPath("DCIM/Camera/"))
        assertTrue(CameraRollScanner.isCameraRollPath("dcim/camera"))
        assertTrue(CameraRollScanner.isCameraRollPath("DCIM/100ANDRO/"))
        assertFalse(CameraRollScanner.isCameraRollPath("Pictures/Screenshots/"))
        assertFalse(CameraRollScanner.isCameraRollPath("DCIM/Screenshots/"))
        assertFalse(CameraRollScanner.isCameraRollPath("Download/"))
        assertFalse(CameraRollScanner.isCameraRollPath(null))

        val defaults = AppSettings()
        assertTrue(defaults.useNativeCameraByDefault)
        assertFalse(defaults.autoDetectCameraRoll)
        assertTrue(defaults.offerTrashRejectedShots)
    }
}
