package com.facelapse.app;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

final class ProjectDay {
    static final int DEFAULT_START = 4 * 60;
    static final int MAX_ORDERED_POSITION = 100_000;
    private static final LocalDate UNDATED_START = LocalDate.of(1, 1, 1);

    static LocalDate of(LocalDateTime capture, int startMinutes) {
        LocalTime start = LocalTime.of(startMinutes / 60, startMinutes % 60);
        LocalDate date = capture.toLocalDate();
        return capture.toLocalTime().isBefore(start) ? date.minusDays(1) : date;
    }

    static LocalDate ordered(int position) {
        if (position <= 0 || position > MAX_ORDERED_POSITION) {
            throw new IllegalArgumentException("Invalid sequence position");
        }
        return UNDATED_START.plusDays(position - 1L);
    }

    static boolean isOrdered(LocalDate date) {
        return date != null && date.getYear() < 300;
    }

    static int position(LocalDate date) {
        return Math.toIntExact(date.toEpochDay() - UNDATED_START.toEpochDay()) + 1;
    }
}
