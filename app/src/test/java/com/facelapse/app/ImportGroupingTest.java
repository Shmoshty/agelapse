package com.facelapse.app;

import org.junit.Test;

import java.io.File;
import java.time.LocalDate;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class ImportGroupingTest {

    @Test
    public void undatedArchiveBypassesQualityAndCloseWinnerReview() {
        LocalDate u1 = ProjectDay.ordered(1);
        LocalDate u2 = ProjectDay.ordered(2);
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        PhotoEngine.Pose blurry = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 1.0f, 0.75f, 0, 1, 0, 0, 0);

        List<ProjectStore.Candidate> photos = List.of(
                new ProjectStore.Candidate(new File("a.jpg"), "undated-000001.jpg", u1, "d1", null, true, false),
                new ProjectStore.Candidate(new File("b.jpg"), "undated-000002.jpg", u2, "d2", blurry, true, false)
        );

        ImportController.GroupingPlan plan = ImportController.planGrouping(photos, reference, reference);
        assertEquals(2, plan.queue().size());
        assertTrue(plan.closeWinners().isEmpty());
        assertTrue(plan.qualityFlagged().isEmpty());
    }

    @Test
    public void singlePhotoQualityIssueFlagsQualityNotBatchCloseWinner() {
        LocalDate d1 = LocalDate.of(2026, 8, 1);
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        PhotoEngine.Pose blurry = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 1.0f, 0.75f, 0, 1, 0, 0, 0);

        List<ProjectStore.Candidate> photos = List.of(
                new ProjectStore.Candidate(new File("blur.jpg"), "2026-08-01.jpg", d1, "d1", blurry, false, false)
        );

        ImportController.GroupingPlan plan = ImportController.planGrouping(photos, reference, reference);
        assertFalse(plan.closeWinners().contains(d1));
        assertTrue(plan.qualityFlagged().contains(d1));
    }

    @Test
    public void multiShotCloseWinnersAndAmbiguousLateNightDaysGroupCorrectly() {
        LocalDate d1 = LocalDate.of(2026, 8, 1);
        LocalDate d2 = LocalDate.of(2026, 8, 2);
        PhotoEngine.Pose reference = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);
        PhotoEngine.Pose nearMatch = HermesAlignmentTest.makePose(
                0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0.005);

        List<ProjectStore.Candidate> photos = List.of(
                new ProjectStore.Candidate(new File("s1.jpg"), "s1.jpg", d1, "h1", reference, false, false),
                new ProjectStore.Candidate(new File("s2.jpg"), "s2.jpg", d1, "h2", nearMatch, false, false),
                new ProjectStore.Candidate(new File("dateOnly.jpg"), "2026-08-02.jpg", d2, "h3", reference, true, false),
                new ProjectStore.Candidate(new File("late.jpg"), "late.jpg", d2, "h4", reference, false, true)
        );

        ImportController.GroupingPlan plan = ImportController.planGrouping(photos, reference, reference);
        assertTrue(plan.closeWinners().contains(d1));
        assertEquals(2, plan.alternativesByGroup().get(d1).size());
        // Ambiguous d2 enqueues both the non-shifted and shifted representatives.
        assertEquals(3, plan.queue().size());
        assertEquals(1, plan.alternativesCount());
    }

    @Test
    public void nextUndatedSequencePositionContinuesAfterExistingAndIncoming() {
        List<ProjectStore.Frame> existing = List.of(
                new ProjectStore.Frame(LocalDate.of(2026, 8, 1), "f1", "d1", null),
                new ProjectStore.Frame(ProjectDay.ordered(3), "f2", "d2", null));
        java.util.Set<LocalDate> incoming = java.util.Set.of(ProjectDay.ordered(5));
        assertEquals(6, ImportController.nextUndatedSequencePosition(existing, incoming));
        assertEquals(1, ImportController.nextUndatedSequencePosition(List.of(), java.util.Set.of()));
    }

    @Test
    public void undatedAppendValidatesCapacityLimitInsteadOfThrowing() {
        List<ProjectStore.Frame> atLimit = List.of(
                new ProjectStore.Frame(ProjectDay.ordered(ProjectDay.MAX_ORDERED_POSITION), "f1", "d1", null));
        org.junit.Assert.assertNull(ImportController.allocateUndatedAppendSlots(atLimit, java.util.Set.of(), 1));

        List<ProjectStore.Frame> oneLeft = List.of(
                new ProjectStore.Frame(ProjectDay.ordered(ProjectDay.MAX_ORDERED_POSITION - 1), "f1", "d1", null));
        List<LocalDate> single = ImportController.allocateUndatedAppendSlots(oneLeft, java.util.Set.of(), 1);
        assertEquals(List.of(ProjectDay.ordered(ProjectDay.MAX_ORDERED_POSITION)), single);
        org.junit.Assert.assertNull(ImportController.allocateUndatedAppendSlots(oneLeft, java.util.Set.of(), 2));
    }
}
