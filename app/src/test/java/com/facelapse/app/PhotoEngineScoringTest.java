package com.facelapse.app;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class PhotoEngineScoringTest {

    @Test
    public void hermesQualityGatesCatchBlurBlinkAndLowCoverage() {
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);

        PhotoEngine.Choice clean = PhotoEngine.score(null, reference, reference, reference);
        assertNull(clean.cue());
        assertTrue(clean.weighted());
        assertEquals(1.0, clean.score(), 1e-5);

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

        // Eyes placed near the far edge of the frame cause low crop coverage.
        PhotoEngine.Pose clipped = HermesAlignmentTest.makePose(
                0.70f, 0.12f, 0.96f, 0.12f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Choice clippedChoice = PhotoEngine.score(null, clipped, reference, reference);
        assertNotNull(clippedChoice.cue());
        assertTrue(clippedChoice.score() < clean.score() - 0.5);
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
    public void standaloneRankingWithoutBaseplatePrefersSharpOpenShot() {
        PhotoEngine.Pose sharp = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.95f, 11f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose soft = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.40f, 3.0f, 0.75f, 0, 1.0, 0, 0, 0);

        PhotoEngine.Choice sharpChoice = PhotoEngine.score(null, sharp, null, null);
        PhotoEngine.Choice softChoice = PhotoEngine.score(null, soft, null, null);
        assertNull(sharpChoice.cue());
        assertTrue(sharpChoice.unreferenced());
        assertTrue(sharpChoice.score() > softChoice.score());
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
}
