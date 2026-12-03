package com.facelapse.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class BatchShotAdviceTest {
    @Test
    public void adaptsAt80thPercentileWithinBoundsAndWindow() {
        assertEquals(4, BatchShotAdvice.suggest("[]"));
        assertEquals(4, BatchShotAdvice.suggest("invalid"));
        assertEquals(4, BatchShotAdvice.suggest("[1,2]"));
        assertEquals(3, BatchShotAdvice.suggest("[1,2,2,3,9]"));
        assertEquals(2, BatchShotAdvice.suggest("[1,1,1]"));
        assertEquals(14, BatchShotAdvice.suggest("[14,14,14]"));
        assertEquals(24, BatchShotAdvice.suggest("[32,32,32]"));

        String history = "[]";
        for (int i = 0; i < 20; i++) history = BatchShotAdvice.record(history, 10);
        for (int i = 0; i < 20; i++) history = BatchShotAdvice.record(history, 3);
        assertEquals(3, BatchShotAdvice.suggest(history));
    }
}
