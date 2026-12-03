package com.facelapse.app;

import org.junit.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public final class ProjectDayTest {
    @Test
    public void lateNightBoundaryShiftsBeforeDayStart() {
        assertEquals(LocalDate.of(2026, 8, 3),
                ProjectDay.of(LocalDateTime.of(2026, 8, 4, 3, 59), ProjectDay.DEFAULT_START));
        assertEquals(LocalDate.of(2026, 8, 4),
                ProjectDay.of(LocalDateTime.of(2026, 8, 4, 4, 0), ProjectDay.DEFAULT_START));
        assertEquals(LocalDate.of(2026, 8, 4),
                ProjectDay.of(LocalDateTime.of(2026, 8, 4, 0, 0), 0));
    }

    @Test
    public void orderedSequenceRoundTripsAndValidatesBounds() {
        LocalDate first = ProjectDay.ordered(1);
        LocalDate last = ProjectDay.ordered(100_000);
        assertTrue(ProjectDay.isOrdered(first));
        assertTrue(ProjectDay.isOrdered(last));
        assertFalse(ProjectDay.isOrdered(LocalDate.of(2026, 12, 2)));
        assertEquals(1, ProjectDay.position(first));
        assertEquals(100_000, ProjectDay.position(last));
        assertThrows(IllegalArgumentException.class, () -> ProjectDay.ordered(0));
        assertThrows(IllegalArgumentException.class, () -> ProjectDay.ordered(100_001));
    }
}
