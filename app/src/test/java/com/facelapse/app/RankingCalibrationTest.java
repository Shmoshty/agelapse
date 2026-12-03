package com.facelapse.app;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Synthetic competing-batch benchmark evaluating top-1 pick agreement, bad-pick rejection,
 * and close-winner confirmation behavior across realistic daily selfie variations.
 */
public final class RankingCalibrationTest {

    @Test
    public void competingBatchesAchieveFullAgreementAndZeroMissedBadPicks() {
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.88f, 10f, 0.75f, 0, 1.0, 0, 0, 0);

        List<List<PhotoEngine.Pose>> batches = List.of(
                // 1. Clean vs blinked + blurry
                List.of(
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 2f, -1f, 0.86f, 9.5f, 0.75f, 0.05, 1.02, 0.01, 0, 0.004),
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.12f, 10f, 0.75f, 0, 1.0, 0, 0, 0),
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.88f, 1.4f, 0.75f, 0, 1.0, 0, 0, 0)
                ),
                // 2. Clean vs turned head + clipped frame
                List.of(
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 1f, 2f, 0.85f, 8.5f, 0.75f, -0.04, 0.98, 0, 0.01, 0.005),
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 29f, 0f, 0.90f, 11f, 0.75f, 0, 1.0, 0, 0, 0),
                        HermesAlignmentTest.makePose(0.70f, 0.12f, 0.96f, 0.12f, 0f, 0f, 0.90f, 11f, 0.75f, 0, 1.0, 0, 0, 0)
                ),
                // 3. Neutral expression vs open-mouth expression
                List.of(
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.88f, 9f, 0.75f, 0, 1.0, 0, 0, 0.003),
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.88f, 11f, 0.75f, 0, 1.0, 0, 0, 0.08)
                ),
                // 4. Crisp focus vs slightly soft focus (same pose)
                List.of(
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.88f, 13f, 0.75f, 0, 1.0, 0, 0, 0),
                        HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.88f, 3.0f, 0.75f, 0, 1.0, 0, 0, 0)
                )
        );

        int agreed = 0;
        int confirmationPrompts = 0;
        for (List<PhotoEngine.Pose> batch : batches) {
            PhotoEngine.Pose expectedWinner = batch.get(0);
            List<PhotoEngine.Choice> scored = new ArrayList<>();
            for (PhotoEngine.Pose candidate : batch) {
                scored.add(PhotoEngine.score(null, candidate, reference, reference));
            }
            scored.sort(PhotoEngine.bestFirst(PhotoEngine.Choice::score));
            PhotoEngine.Choice top = scored.get(0);
            assertNull("Expected clean winner with no quality cue", top.cue());
            if (expectedWinner.equals(top.pose())) agreed++;
            if (scored.size() > 1 && PhotoEngine.needsWinnerConfirmation(top, scored.get(1))) {
                confirmationPrompts++;
            }
        }
        assertEquals(batches.size(), agreed);
        assertEquals("Clear winners should not trigger unnecessary confirmation prompts", 0, confirmationPrompts);

        // Near-tie between two clean shots DOES trigger confirmation.
        PhotoEngine.Choice tieA = PhotoEngine.score(null, reference, reference, reference);
        PhotoEngine.Choice tieB = PhotoEngine.score(null,
                HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.88f, 9.8f, 0.75f, 0, 1.0, 0, 0, 0.002),
                reference, reference);
        assertTrue(PhotoEngine.needsWinnerConfirmation(tieA, tieB));

        // Clear winner vs cued shot does NOT trigger confirmation.
        PhotoEngine.Choice blinked = PhotoEngine.score(null,
                HermesAlignmentTest.makePose(0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.08f, 10f, 0.75f, 0, 1.0, 0, 0, 0),
                reference, reference);
        assertFalse(PhotoEngine.needsWinnerConfirmation(tieA, blinked));
    }
}
