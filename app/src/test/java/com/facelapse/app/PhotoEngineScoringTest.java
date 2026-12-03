package com.facelapse.app;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class PhotoEngineScoringTest {

    @Test
    public void hermesQualityGatesCatchBlurBlinkHeadTurnAndLowCoverage() {
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);

        PhotoEngine.Choice clean = PhotoEngine.score(null, reference, reference, reference);
        assertNull(clean.cue());
        assertTrue(clean.weighted());
        assertEquals(1.002, clean.score(), 1e-4);

        PhotoEngine.Pose blurry = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 1.2f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Choice blurryChoice = PhotoEngine.score(null, blurry, reference, reference);
        assertNotNull(blurryChoice.cue());
        assertTrue(blurryChoice.score() < clean.score() - 0.5);

        PhotoEngine.Pose blinked = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.1f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Choice blinkChoice = PhotoEngine.score(null, blinked, reference, reference);
        assertNotNull(blinkChoice.cue());
        assertTrue(blinkChoice.score() < clean.score() - 0.5);

        PhotoEngine.Pose turnedHead = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 30f, 0f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Choice turnedChoice = PhotoEngine.score(null, turnedHead, reference, reference);
        assertNotNull(turnedChoice.cue());
        assertTrue(turnedChoice.score() < clean.score() - 0.5);

        // Eyes placed near the far edge of the frame cause low crop coverage.
        PhotoEngine.Pose clipped = HermesAlignmentTest.makePose(
                0.70f, 0.12f, 0.96f, 0.12f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Choice clippedChoice = PhotoEngine.score(null, clipped, reference, reference);
        assertNotNull(clippedChoice.cue());
        assertTrue(clippedChoice.score() < clean.score() - 0.5);
    }

    @Test
    public void cropCoverageUsesActualNullAlignmentTargetNotRawReference() {
        // Off-center reference photo (unframed default timeline passes target == null).
        PhotoEngine.Pose offCenterRef = HermesAlignmentTest.makePose(
                0.65f, 0.15f, 0.92f, 0.15f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        // When target == null, the renderer aligns to centered default eyes, so off-center source gets clipped.
        PhotoEngine.Choice evaluated = PhotoEngine.score(null, offCenterRef, offCenterRef, null);
        assertNotNull(evaluated.cue());
    }

    @Test
    public void legacyBaseplateWithoutAnchorsFlagsBaseplateUpgrade() {
        PhotoEngine.Pose legacyRef = new PhotoEngine.Pose(0.35f, 0.42f, 0.65f, 0.42f, 0, 0, 1, 10, 0.75f, null);
        PhotoEngine.Pose hermesShot = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.95f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Choice choice = PhotoEngine.score(null, hermesShot, legacyRef, null);
        assertTrue(choice.needsBaseplateUpgrade());
        assertNotNull(choice.cue());
    }

    @Test
    public void exposureNormalizedSharpnessHandlesDimAndBrightImagesSmoothly() {
        int w = 24;
        int h = 16;
        int[] bright = new int[w * h];
        int[] dim = new int[w * h];
        int[] flat = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean stripe = (x % 2 == 0);
                bright[y * w + x] = stripe ? 160 : 120;
                dim[y * w + x] = stripe ? 80 : 60;
                flat[y * w + x] = 100;
            }
        }
        float brightSharp = PhotoEngine.computeSharpnessFromLuma(bright, w, h);
        float dimSharp = PhotoEngine.computeSharpnessFromLuma(dim, w, h);
        float flatSharp = PhotoEngine.computeSharpnessFromLuma(flat, w, h);
        assertEquals(0f, flatSharp, 1e-4f);
        // Sub-linear exposure compensation boosts dim contrast above raw 0.5x without linearly amplifying noise.
        assertTrue(dimSharp > brightSharp * 0.65f && dimSharp < brightSharp * 0.80f);
    }

    @Test
    public void winnerConfirmationUsesCalibratedMargin() {
        PhotoEngine.Choice best = new PhotoEngine.Choice(null, null, null, 0.92, true);
        PhotoEngine.Choice closeSecond = new PhotoEngine.Choice(null, null, null, 0.91, true);
        PhotoEngine.Choice clearSecond = new PhotoEngine.Choice(null, null, null, 0.85, true);
        PhotoEngine.Choice cuedSecond = new PhotoEngine.Choice(null, null, "Hold steady", 0.919, true);

        assertTrue(PhotoEngine.needsWinnerConfirmation(best, closeSecond));
        assertFalse(PhotoEngine.needsWinnerConfirmation(best, clearSecond));
        assertFalse(PhotoEngine.needsWinnerConfirmation(best, cuedSecond));
    }

    @Test
    public void standaloneRankingWithoutBaseplatePrefersSharpFrontalShot() {
        PhotoEngine.Pose sharp = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.95f, 11f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose turned = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 16f, 0f, 0.95f, 11f, 0.75f, 0, 1.0, 0, 0, 0);

        PhotoEngine.Choice sharpChoice = PhotoEngine.score(null, sharp, null, null);
        PhotoEngine.Choice turnedChoice = PhotoEngine.score(null, turned, null, null);
        assertNull(sharpChoice.cue());
        assertTrue(sharpChoice.unreferenced());
        assertTrue(sharpChoice.score() > turnedChoice.score());
    }

    @Test
    public void activeFaceIndexMatchesExactAndLegacyOffset() {
        PhotoEngine.Pose leftFace = new PhotoEngine.Pose(0.15f, 0.40f, 0.30f, 0.40f, 0, 0, 1, 10, 0.75f, null);
        PhotoEngine.Pose rightFace = new PhotoEngine.Pose(0.60f, 0.40f, 0.75f, 0.40f, 0, 0, 1, 10, 0.75f, null);
        List<PhotoEngine.DetectedFace> faces = List.of(
                new PhotoEngine.DetectedFace(leftFace, new float[]{0.1f, 0.2f, 0.35f, 0.6f}, null, null),
                new PhotoEngine.DetectedFace(rightFace, new float[]{0.55f, 0.2f, 0.8f, 0.6f}, null, null)
        );

        assertEquals(1, PhotoEngine.activeFaceIndex(rightFace, faces));
        PhotoEngine.Pose legacySlightlyShifted = new PhotoEngine.Pose(0.603f, 0.401f, 0.752f, 0.401f, 0, 0, 1, 0, 0.75f, null);
        assertEquals(1, PhotoEngine.activeFaceIndex(legacySlightlyShifted, faces));
        assertEquals(-1, PhotoEngine.activeFaceIndex(null, faces));
    }

    @Test
    public void relativeBlinkThresholdAdaptsToNarrowEyedBaseplate() {
        PhotoEngine.Pose narrowRef = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.35f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose normalOpenForUser = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.26f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose trulyBlinked = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.10f, 10f, 0.75f, 0, 1.0, 0, 0, 0);

        PhotoEngine.Choice accepted = PhotoEngine.score(null, normalOpenForUser, narrowRef, narrowRef);
        assertNull("Shot matching user's baseline eye openness should not be flagged as closed", accepted.cue());

        PhotoEngine.Choice flagged = PhotoEngine.score(null, trulyBlinked, narrowRef, narrowRef);
        assertNotNull("Clear blink relative to user's baseline should still be flagged", flagged.cue());
    }

    @Test
    public void poseFromJsonRejectsInvalidAspectAndZeroEyeSpan() throws Exception {
        JSONObject badAspect = new JSONObject()
                .put("lx", 0.35).put("ly", 0.42).put("rx", 0.65).put("ry", 0.42)
                .put("aspect", 0.0);
        assertThrows(JSONException.class, () -> PhotoEngine.Pose.fromJson(badAspect));

        JSONObject zeroSpan = new JSONObject()
                .put("lx", 0.5).put("ly", 0.5).put("rx", 0.5).put("ry", 0.5)
                .put("aspect", 0.75);
        assertThrows(JSONException.class, () -> PhotoEngine.Pose.fromJson(zeroSpan));
    }

    @Test
    public void multipleFacesAndResidualCuesAreSpecificAndSharpnessTieBreaks() {
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 8f, 0.75f, 0, 1.0, 0, 0, 0);

        PhotoEngine.Choice multi = PhotoEngine.score(null, null, reference, reference, "multiple_faces");
        assertTrue(multi.cue().contains("Multiple faces"));

        PhotoEngine.Pose bigExpression = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.9f, 8f, 0.75f, 0, 1.0, 0, 0, 0.25);
        PhotoEngine.Choice exprChoice = PhotoEngine.score(null, bigExpression, reference, reference);
        assertNotNull(exprChoice.cue());
        assertTrue(exprChoice.cue().contains("Expression"));

        PhotoEngine.Pose softGood = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 6f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose crispGood = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 14f, 0.75f, 0, 1.0, 0, 0, 0);
        assertTrue(PhotoEngine.score(null, crispGood, reference, reference).score()
                > PhotoEngine.score(null, softGood, reference, reference).score());
    }

    @Test
    public void tieredQualityGatesRankMinorPoseMissAboveBlurAndBlink() {
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose mildTurn = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 25f, 0f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose blurry = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.9f, 1.2f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose blinked = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.08f, 10f, 0.75f, 0, 1.0, 0, 0, 0);

        double cleanScore = PhotoEngine.score(null, reference, reference, reference).score();
        double turnScore = PhotoEngine.score(null, mildTurn, reference, reference).score();
        double blurScore = PhotoEngine.score(null, blurry, reference, reference).score();
        double blinkScore = PhotoEngine.score(null, blinked, reference, reference).score();

        assertTrue(cleanScore > turnScore);
        assertTrue(turnScore > blurScore);
        assertTrue(blurScore > blinkScore);
    }
}
