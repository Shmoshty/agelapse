package com.agelapse.app.alignment

import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.FaceMetrics
import com.agelapse.app.model.LightingStats
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.Point3F
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class FaceOnlyBatchSelectorTest {

    private fun makePhoto(
        id: String,
        yaw: Float = 0f,
        pitch: Float = 0f,
        roll: Float = 0f,
        leftOpen: Float = 0.95f,
        rightOpen: Float = 0.95f,
        smiling: Float = 0.15f,
        sharpness: Float = 0.85f,
        lighting: LightingStats = LightingStats(0.5f, 0.5f, 0.5f, 0.5f),
        descriptor: FloatArray = floatArrayOf(0.8f, 0.5f, 0.2f),
        metrics: FaceMetrics? = null
    ): PhotoEntry {
        val align = FaceAlignment(
            leftEyeX = 440f,
            leftEyeY = 450f,
            rightEyeX = 560f,
            rightEyeY = 450f,
            eyeCenterX = 500f,
            eyeCenterY = 450f,
            effectiveEyeDist = 120f,
            rollDeg = roll,
            yawDeg = yaw,
            pitchDeg = pitch,
            used3DMesh = metrics?.has3DMesh ?: true,
            qualityScore = 0.92f
        )
        val face = DetectedFace(
            index = 0,
            box = FaceBox(350f, 300f, 650f, 650f),
            alignment = align,
            lighting = lighting,
            descriptor = descriptor,
            leftEyeOpenProb = leftOpen,
            rightEyeOpenProb = rightOpen,
            smilingProb = smiling,
            sharpnessScore = sharpness,
            metrics = metrics
        )
        return PhotoEntry(
            id = id,
            fileName = "$id.jpg",
            width = 1000,
            height = 1000,
            capturedAtMillis = 1000L,
            faces = listOf(face),
            selectedFaceIndex = 0
        )
    }

    private fun buildSyntheticMesh468(
        rollDeg: Float = 0f,
        scale: Float = 120f,
        tx: Float = 500f,
        ty: Float = 450f,
        noseOffsetX: Float = 0f,
        noseOffsetY: Float = 0f,
        yawZShift: Float = 0f,
        chinOffsetY: Float = 0f,
        mouthOpen: Float = 0.02f,
        browOffsetY: Float = 0f,
        leftLidScale: Float = 1f,
        rightLidScale: Float = 1f
    ): Pair<List<Point3F>, FaceAlignment> {
        val pts = MutableList(468) { Point3F(0f, 0f, 0f) }

        fun set(idx: Int, cx: Float, cy: Float, cz: Float) {
            pts[idx] = Point3F(cx, cy, cz)
        }

        // Rigid eye corners (canthi)
        set(33, -0.73f, 0.00f, 0.05f - yawZShift)
        set(133, -0.27f, 0.01f, 0.00f - yawZShift * 0.35f)
        set(362, 0.27f, 0.01f, 0.00f + yawZShift * 0.35f)
        set(263, 0.73f, 0.00f, 0.05f + yawZShift)

        // Moving eyelids (must NOT affect bony landmark alignment!)
        set(159, -0.50f, -0.065f * leftLidScale, -0.02f)
        set(145, -0.50f, 0.065f * leftLidScale, -0.02f)
        set(160, -0.58f, -0.055f * leftLidScale, -0.01f)
        set(144, -0.58f, 0.055f * leftLidScale, -0.01f)
        set(158, -0.42f, -0.055f * leftLidScale, -0.01f)
        set(153, -0.42f, 0.055f * leftLidScale, -0.01f)
        set(386, 0.50f, -0.065f * rightLidScale, -0.02f)
        set(374, 0.50f, 0.065f * rightLidScale, -0.02f)
        set(385, 0.42f, -0.055f * rightLidScale, -0.01f)
        set(380, 0.42f, 0.055f * rightLidScale, -0.01f)
        set(387, 0.58f, -0.055f * rightLidScale, -0.01f)
        set(373, 0.58f, 0.055f * rightLidScale, -0.01f)

        // Bony eye sockets / orbital rims
        set(130, -0.78f, 0.01f, 0.08f - yawZShift)
        set(359, 0.78f, 0.01f, 0.08f + yawZShift)
        set(226, -0.84f, 0.04f, 0.12f - yawZShift)
        set(446, 0.84f, 0.04f, 0.12f + yawZShift)
        set(118, -0.52f, 0.24f, 0.02f - yawZShift * 0.6f)
        set(347, 0.52f, 0.24f, 0.02f + yawZShift * 0.6f)
        set(117, -0.72f, 0.22f, 0.08f - yawZShift * 0.8f)
        set(346, 0.72f, 0.22f, 0.08f + yawZShift * 0.8f)

        // Rigid nose bone & cartilage
        set(168, 0.00f, -0.05f, -0.05f)
        set(6, 0.00f, 0.06f, -0.05f)
        set(197, noseOffsetX * 0.5f, 0.22f + noseOffsetY * 0.4f, -0.14f)
        set(195, noseOffsetX * 0.7f, 0.34f + noseOffsetY * 0.7f, -0.22f)
        set(4, noseOffsetX, 0.42f + noseOffsetY, -0.35f)
        set(2, noseOffsetX * 0.6f, 0.56f + noseOffsetY * 0.8f, -0.05f)
        set(98, -0.22f + noseOffsetX * 0.5f, 0.50f + noseOffsetY * 0.6f, -0.06f)
        set(327, 0.22f + noseOffsetX * 0.5f, 0.50f + noseOffsetY * 0.6f, -0.06f)

        // Upper cheekbone / zygomatic arch
        set(123, -0.96f, 0.32f, 0.26f - yawZShift)
        set(352, 0.96f, 0.32f, 0.26f + yawZShift)

        // Expression & lower face (must NOT affect rigid bony score!)
        set(152, 0.00f, 1.48f + chinOffsetY, 0.08f)
        set(13, 0.00f, 0.91f, -0.14f)
        set(14, 0.00f, 0.91f + mouthOpen, -0.14f)
        set(105, -0.50f, -0.30f + browOffsetY, -0.02f)
        set(107, -0.22f, -0.24f + browOffsetY, -0.04f)
        set(336, 0.22f, -0.24f + browOffsetY, -0.04f)
        set(334, 0.50f, -0.30f + browOffsetY, -0.02f)

        val rad = Math.toRadians(rollDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val transformed = pts.map { p ->
            val rx = (p.x * c - p.y * s) * scale + tx
            val ry = (p.x * s + p.y * c) * scale + ty
            val rz = p.z * scale
            Point3F(rx, ry, rz)
        }
        val align = ProcrustesAligner.alignFromMesh468(transformed, yawDeg = 0f, pitchDeg = 0f)!!
        return transformed to align
    }

    @Test
    fun scoreIsStrictlyInvariantToExpressionEyelidsLowerFaceLightingDescriptorAnd2DRoll() {
        val (meshBase, alignBase) = buildSyntheticMesh468()
        val baseMetrics = FaceMetricsExtractor.extractFromMesh468(meshBase, alignBase, faceSharpness = 0.85f)
        val baseplate = makePhoto(
            id = "base",
            roll = 0f,
            leftOpen = 0.96f,
            rightOpen = 0.96f,
            smiling = 0.10f,
            lighting = LightingStats(0.75f, 0.80f, 0.72f, 0.65f),
            descriptor = floatArrayOf(0.9f, 0.3f, 0.2f),
            metrics = baseMetrics
        )

        // Same bony skull structure, but squinted/uneven lids (not dead shut), raised brows,
        // wide-open mouth, big smile, aged chin, 20 deg roll, dark lighting, opposite descriptor!
        val (meshExpr, alignExpr) = buildSyntheticMesh468(
            rollDeg = 20f,
            scale = 180f,
            tx = 310f,
            ty = 620f,
            chinOffsetY = 0.40f,
            mouthOpen = 0.26f,
            browOffsetY = -0.18f,
            leftLidScale = 0.62f,
            rightLidScale = 1.25f
        )
        val exprMetrics = FaceMetricsExtractor.extractFromMesh468(meshExpr, alignExpr, faceSharpness = 0.85f)
        val sameBoneDifferentExpression = makePhoto(
            id = "diff_expression",
            roll = 20f,
            leftOpen = 0.48f,
            rightOpen = 0.98f,
            smiling = 0.95f,
            lighting = LightingStats(0.18f, 0.12f, 0.18f, 0.29f),
            descriptor = floatArrayOf(-0.9f, -0.3f, -0.2f),
            metrics = exprMetrics
        )
        val identicalClone = makePhoto(
            id = "identical",
            metrics = baseMetrics
        )

        val sExpr = BaseplateScorer.scoreCandidate(sameBoneDifferentExpression, baseplate)
        val sClone = BaseplateScorer.scoreCandidate(identicalClone, baseplate)
        assertEquals(
            "Expression (lids, brows, smile, mouth), lower face, roll, lighting, and descriptor must not change bony score",
            sClone,
            sExpr,
            1e-4f
        )
    }

    @Test
    fun bonyStructureBeatsTurnedHeadWhileDeadBlinkAndBlurStillPenalize() {
        val (meshBase, alignBase) = buildSyntheticMesh468()
        val baseMetrics = FaceMetricsExtractor.extractFromMesh468(meshBase, alignBase, faceSharpness = 0.85f)
        val base = makePhoto("base", metrics = baseMetrics)

        val goodMatch = makePhoto("good_structure", metrics = baseMetrics)
        val (meshTurned, alignTurned) = buildSyntheticMesh468(noseOffsetX = 0.09f, yawZShift = 0.16f)
        val turned = makePhoto(
            id = "turned",
            yaw = 9f,
            metrics = FaceMetricsExtractor.extractFromMesh468(meshTurned, alignTurned, faceSharpness = 0.85f)
        )
        val deadBlink = makePhoto(
            id = "dead_blink",
            leftOpen = 0.02f,
            rightOpen = 0.03f,
            metrics = baseMetrics.copy(leftEyeAspectRatio = 0.03f, rightEyeAspectRatio = 0.03f)
        )
        val blurry = makePhoto(
            id = "blurry",
            sharpness = 0.07f,
            metrics = baseMetrics.copy(faceSharpness = 0.07f)
        )

        val picked = BaseplateScorer.pickBest(listOf(turned, deadBlink, blurry, goodMatch), base)
        assertNotNull(picked)
        assertEquals("good_structure", picked!!.entry.id)
        assertTrue(BaseplateScorer.scoreCandidate(goodMatch, base) > BaseplateScorer.scoreCandidate(turned, base) + 0.12f)
        assertTrue(BaseplateScorer.scoreCandidate(goodMatch, base) > BaseplateScorer.scoreCandidate(deadBlink, base) + 0.25f)
        assertTrue(BaseplateScorer.scoreCandidate(goodMatch, base) > BaseplateScorer.scoreCandidate(blurry, base) + 0.15f)
    }

    @Test
    fun closeMatchShortlistIsDynamicNotFixedTopN() {
        val (meshBase, alignBase) = buildSyntheticMesh468()
        val baseMetrics = FaceMetricsExtractor.extractFromMesh468(meshBase, alignBase, faceSharpness = 0.85f)
        val base = makePhoto("base", metrics = baseMetrics)

        // Case 1: 1 runaway winner + 4 bad shots -> ONLY 1 close match
        val (mBad, aBad) = buildSyntheticMesh468(noseOffsetX = 0.14f, yawZShift = 0.22f)
        val badMetrics = FaceMetricsExtractor.extractFromMesh468(mBad, aBad, faceSharpness = 0.85f)
        val runaway = BaseplateScorer.selectCloseMatches(
            listOf(
                makePhoto("bad1", yaw = 14f, metrics = badMetrics),
                makePhoto("winner", metrics = baseMetrics),
                makePhoto("bad2", yaw = 16f, metrics = badMetrics),
                makePhoto("bad3", yaw = 18f, metrics = badMetrics)
            ),
            base
        )
        assertEquals(1, runaway.size)
        assertEquals("winner", runaway.first().entry.id)

        // Case 2: 3 genuinely close matches + 4 poor ones -> returns exactly 3 in ranked order
        val (mClose1, aClose1) = buildSyntheticMesh468(noseOffsetX = 0.015f, yawZShift = 0.02f)
        val (mClose2, aClose2) = buildSyntheticMesh468(noseOffsetX = 0.028f, yawZShift = 0.035f)
        val threeClose = BaseplateScorer.selectCloseMatches(
            listOf(
                makePhoto("bad1", yaw = 15f, metrics = badMetrics),
                makePhoto("rank2", metrics = FaceMetricsExtractor.extractFromMesh468(mClose1, aClose1, 0.85f)),
                makePhoto("bad2", yaw = 14f, metrics = badMetrics),
                makePhoto("rank1", metrics = baseMetrics),
                makePhoto("rank3", metrics = FaceMetricsExtractor.extractFromMesh468(mClose2, aClose2, 0.85f)),
                makePhoto("bad3", yaw = 18f, metrics = badMetrics)
            ),
            base
        )
        assertEquals(listOf("rank1", "rank2", "rank3"), threeClose.map { it.entry.id })

        // Case 3: 10 super-close shots -> returns ALL 10 (never truncated to top 5!)
        val tenCloseInputs = (0 until 10).map { i ->
            val shift = i * 0.002f
            val (m, a) = buildSyntheticMesh468(noseOffsetX = shift, yawZShift = shift)
            makePhoto("shot_$i", metrics = FaceMetricsExtractor.extractFromMesh468(m, a, 0.85f))
        }
        val tenClose = BaseplateScorer.selectCloseMatches(tenCloseInputs.reversed(), base)
        assertEquals(10, tenClose.size)
        assertEquals("shot_0", tenClose.first().entry.id)
        assertEquals("shot_9", tenClose.last().entry.id)
    }

    @Test
    fun innerFaceSharpnessIgnoresBackgroundAndLightingAndDetectsBlur() {
        val size = FaceMetricsExtractor.SHARPNESS_PATCH_SIZE
        val cx = size * 0.5
        val cy = size * FaceMetricsExtractor.SHARPNESS_EYE_Y.toDouble()
        val iod = size * FaceMetricsExtractor.SHARPNESS_EYE_FRACTION.toDouble()

        fun sampleSharpFace(x: Double, y: Double): Double {
            val lEye = -80.0 * exp(-(((x - (cx - 0.5 * iod)) / 3.2).let { it * it } + ((y - cy) / 2.0).let { it * it }))
            val rEye = -80.0 * exp(-(((x - (cx + 0.5 * iod)) / 3.2).let { it * it } + ((y - cy) / 2.0).let { it * it }))
            val lPupil = -75.0 * exp(-(((x - (cx - 0.5 * iod)) / 1.1).let { it * it } + ((y - cy) / 1.1).let { it * it }))
            val rPupil = -75.0 * exp(-(((x - (cx + 0.5 * iod)) / 1.1).let { it * it } + ((y - cy) / 1.1).let { it * it }))
            val lBrow = -45.0 * exp(-(((x - (cx - 0.5 * iod)) / 5.5).let { it * it } + ((y - (cy - 6.0)) / 1.1).let { it * it }))
            val rBrow = -45.0 * exp(-(((x - (cx + 0.5 * iod)) / 5.5).let { it * it } + ((y - (cy - 6.0)) / 1.1).let { it * it }))
            val nose = 35.0 * exp(-(((x - cx) / 2.2).let { it * it } + ((y - (cy + 10.0)) / 7.0).let { it * it }))
            val lashL = -30.0 * exp(-(((x - (cx - 0.5 * iod)) / 4.0).let { it * it } + ((y - (cy - 2.3)) / 0.65).let { it * it }))
            val lashR = -30.0 * exp(-(((x - (cx + 0.5 * iod)) / 4.0).let { it * it } + ((y - (cy - 2.3)) / 0.65).let { it * it }))
            return (155.0 + lEye + rEye + lPupil + rPupil + lBrow + rBrow + nose + lashL + lashR).coerceIn(10.0, 245.0)
        }

        val cleanFace = FloatArray(size * size)
        val busyBgFace = FloatArray(size * size)
        val dimSideLitFace = FloatArray(size * size)

        val maskCy = size * (FaceMetricsExtractor.SHARPNESS_EYE_Y + 0.06f)
        val outerRx = 0.86 * iod
        val outerRy = 0.72 * iod

        for (y in 0 until size) {
            for (x in 0 until size) {
                val baseVal = sampleSharpFace(x.toDouble(), y.toDouble()).toFloat()
                val idx = y * size + x
                cleanFace[idx] = baseVal

                val nx = (x - cx) / outerRx
                val ny = (y - maskCy) / outerRy
                busyBgFace[idx] = if (nx * nx + ny * ny > 1.02) {
                    if ((x + y) % 2 == 0) 255f else 0f
                } else {
                    baseVal
                }

                val ramp = ((x - cx) / size * 60.0).toFloat()
                dimSideLitFace[idx] = (baseVal * 0.55f + 22f + ramp).coerceIn(0f, 255f)
            }
        }

        val blurredFace = gaussianBlur(cleanFace, size, sigma = 2.0)

        val sClean = FaceMetricsExtractor.computeInnerFaceSharpnessFromGray(cleanFace, size)
        val sBusyBg = FaceMetricsExtractor.computeInnerFaceSharpnessFromGray(busyBgFace, size)
        val sSideLit = FaceMetricsExtractor.computeInnerFaceSharpnessFromGray(dimSideLitFace, size)
        val sBlurred = FaceMetricsExtractor.computeInnerFaceSharpnessFromGray(blurredFace, size)

        assertEquals("Pixels outside inner-face ellipse must have zero effect", sClean, sBusyBg, 1e-5f)
        assertTrue(abs(sClean - sSideLit) < 0.03f)
        assertTrue(sClean > sBlurred + 0.18f)
    }

    @Test
    fun noBaseplateModeIgnoresRollAndRejectsDegenerateNanMeshes() {
        val (meshFrontal, alignFrontal) = buildSyntheticMesh468(rollDeg = -17f)
        val frontalMetrics = FaceMetricsExtractor.extractFromMesh468(meshFrontal, alignFrontal, faceSharpness = 0.85f)
        val bestTilted = makePhoto("best_tilted", roll = -17f, metrics = frontalMetrics)

        val (meshTurned, alignTurned) = buildSyntheticMesh468(noseOffsetX = 0.14f, yawZShift = 0.20f)
        val levelTurned = makePhoto(
            "turned",
            yaw = 14f,
            roll = 0f,
            metrics = FaceMetricsExtractor.extractFromMesh468(meshTurned, alignTurned, faceSharpness = 0.85f)
        )

        val picked = BaseplateScorer.pickBest(listOf(levelTurned, bestTilted), baseplate = null)
        assertEquals("best_tilted", picked?.entry?.id)

        val nanMesh = List(468) { Point3F(Float.NaN, Float.NaN, Float.NaN) }
        val safeAlign = FaceAlignment.fromTwoEyes(440f, 450f, 560f, 450f)
        val safeMetrics = FaceMetricsExtractor.extractFromMesh468(nanMesh, safeAlign)
        assertTrue(safeMetrics.bonyLandmarks.all { it.isFinite() })
        assertTrue(safeMetrics.meshYawDeg.isFinite())
        assertTrue(safeMetrics.faceSharpness.isFinite())
    }

    @Test
    fun visualMatcherLocksUnderLightingAndBackgroundAndCatchesNosePoseWobble() {
        val size = BaseplateVisualMatcher.CANONICAL_SIZE
        val px = size * 0.5
        val py = size * 0.43

        fun renderFace(x: Double, y: Double, noseDx: Double = 0.0, noseDy: Double = 0.0): Double {
            val lEye = -105.0 * exp(-(((x - (px - 25.0)) / 7.5).let { it * it } + ((y - py) / 4.5).let { it * it }))
            val rEye = -105.0 * exp(-(((x - (px + 25.0)) / 7.5).let { it * it } + ((y - py) / 4.5).let { it * it }))
            val lPupil = -85.0 * exp(-(((x - (px - 25.0)) / 2.6).let { it * it } + ((y - py) / 2.6).let { it * it }))
            val rPupil = -85.0 * exp(-(((x - (px + 25.0)) / 2.6).let { it * it } + ((y - py) / 2.6).let { it * it }))
            val lBrow = -55.0 * exp(-(((x - (px - 25.0)) / 12.0).let { it * it } + ((y - (py - 11.5)) / 2.6).let { it * it }))
            val rBrow = -55.0 * exp(-(((x - (px + 25.0)) / 12.0).let { it * it } + ((y - (py - 11.5)) / 2.6).let { it * it }))
            val bridge = 45.0 * exp(-(((x - (px + noseDx * 0.4)) / 4.5).let { it * it } + ((y - (py + 15.0 + noseDy * 0.4)) / 11.0).let { it * it }))
            val tip = 60.0 * exp(-(((x - (px + noseDx)) / 5.5).let { it * it } + ((y - (py + 29.0 + noseDy)) / 6.0).let { it * it }))
            val nostL = -50.0 * exp(-(((x - (px - 7.5 + noseDx)) / 3.0).let { it * it } + ((y - (py + 34.0 + noseDy)) / 2.5).let { it * it }))
            val nostR = -50.0 * exp(-(((x - (px + 7.5 + noseDx)) / 3.0).let { it * it } + ((y - (py + 34.0 + noseDy)) / 2.5).let { it * it }))
            val cheekL = 25.0 * exp(-(((x - (px - 27.0 + noseDx * 0.3)) / 8.0).let { it * it } + ((y - (py + 20.0)) / 8.0).let { it * it }))
            val cheekR = 25.0 * exp(-(((x - (px + 27.0 + noseDx * 0.3)) / 8.0).let { it * it } + ((y - (py + 20.0)) / 8.0).let { it * it }))
            return (155.0 + lEye + rEye + lPupil + rPupil + lBrow + rBrow + bridge + tip + nostL + nostR + cheekL + cheekR)
                .coerceIn(10.0, 245.0)
        }

        val base = FloatArray(size * size)
        val warpedDimSideLitBg = FloatArray(size * size)
        val subtlePoseWobble = FloatArray(size * size)

        val trueTx = 2.8
        val trueTy = -2.2
        val trueDs = 0.035
        val trueTh = Math.toRadians(2.2)
        val s = 1.0 + trueDs
        val c = cos(trueTh)
        val sn = sin(trueTh)
        val faceMask = BaseplateVisualMatcher.buildFaceInteriorMask(size)

        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                base[idx] = renderFace(x.toDouble(), y.toDouble()).toFloat()

                // Candidate 1: exact same 3D face, but shifted/scaled/rolled + 0.55x darker + steep side-light + busy background!
                val dx = x - px - trueTx
                val dy = y - py - trueTy
                val bx = px + (c * dx + sn * dy) / s
                val by = py + (-sn * dx + c * dy) / s
                val sideLight = ((x - px) / size * 65.0)
                val litVal = (renderFace(bx, by) * 0.55 + 22.0 + sideLight).coerceIn(5.0, 250.0).toFloat()
                // Put extreme checkerboard clutter outside the face registration/interior region
                val distFromFace = kotlin.math.hypot((x - px) / 68.0, (y - (py + 12.0)) / 56.0)
                warpedDimSideLitBg[idx] = if (distFromFace > 1.05 && faceMask[idx] <= 0f) {
                    if ((x / 2 + y / 2) % 2 == 0) 250f else 10f
                } else {
                    litVal
                }

                // Candidate 2: identical eyes & lighting, but subtle 4px 3D nose/nostril shift (small yaw+pitch turn)
                subtlePoseWobble[idx] = renderFace(x.toDouble(), y.toDouble(), noseDx = 3.8, noseDy = -2.4).toFloat()
            }
        }

        val mGood = BaseplateVisualMatcher.evaluateCanonicalGray(base, warpedDimSideLitBg, size)
        val mWobble = BaseplateVisualMatcher.evaluateCanonicalGray(base, subtlePoseWobble, size)

        assertTrue(
            "Warped/dim/side-lit/busy-bg exact face (${mGood.visualScore}) must score high (>0.88)",
            mGood.visualScore > 0.88f
        )
        assertTrue(
            "Exact face under harsh lighting (${mGood.visualScore}, wobble=${mGood.wobblePx}px) must beat subtle 3D pose shift (${mWobble.visualScore}, wobble=${mWobble.wobblePx}px)",
            mGood.visualScore > mWobble.visualScore + 0.10f
        )
        assertTrue(
            "Subtle pose turn should produce noticeably larger pixel wobble (${mWobble.wobblePx} vs ${mGood.wobblePx})",
            mWobble.wobblePx > mGood.wobblePx + 1.0f
        )
    }

    private fun gaussianBlur(src: FloatArray, size: Int, sigma: Double): FloatArray {
        val radius = (sigma * 3).toInt().coerceAtLeast(1)
        val kernel = DoubleArray(radius * 2 + 1) { i ->
            val d = (i - radius).toDouble()
            exp(-(d * d) / (2.0 * sigma * sigma))
        }
        val kSum = kernel.sum()
        for (i in kernel.indices) kernel[i] /= kSum

        val tmp = FloatArray(size * size)
        val out = FloatArray(size * size)
        for (y in 0 until size) {
            val row = y * size
            for (x in 0 until size) {
                var acc = 0.0
                for (k in -radius..radius) {
                    acc += src[row + (x + k).coerceIn(0, size - 1)] * kernel[k + radius]
                }
                tmp[row + x] = acc.toFloat()
            }
        }
        for (x in 0 until size) {
            for (y in 0 until size) {
                var acc = 0.0
                for (k in -radius..radius) {
                    acc += tmp[(y + k).coerceIn(0, size - 1) * size + x] * kernel[k + radius]
                }
                out[y * size + x] = acc.toFloat()
            }
        }
        return out
    }
}
