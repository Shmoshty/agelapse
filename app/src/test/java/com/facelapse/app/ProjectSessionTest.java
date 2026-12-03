package com.facelapse.app;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class ProjectSessionTest {

    @Test
    public void activeJobClaimsDeliveryAtMostOnceAcrossRotationRace() {
        AtomicInteger deliveries = new AtomicInteger();
        ProjectSession.ActiveJob<String> first = new ProjectSession.ActiveJob<>(
                "Saving", "Working…", true,
                (live, result) -> deliveries.incrementAndGet(),
                (live, error) -> deliveries.incrementAndGet());

        // Simulated race: reattachActiveJob delivers synchronously, then main.post fires later.
        assertTrue(first.claimDelivery());
        first.onComplete.accept(null, "ok");
        assertFalse(first.claimDelivery());
        if (first.claimDelivery()) {
            first.onComplete.accept(null, "ok");
        }
        assertEquals(1, deliveries.get());

        // Second independent job started by a completion callback gets its own clean delivery claim.
        ProjectSession.ActiveJob<String> chained = new ProjectSession.ActiveJob<>(
                "Chained", "Working…", false,
                (live, result) -> deliveries.incrementAndGet(),
                (live, error) -> {});
        assertTrue(chained.claimDelivery());
        chained.onComplete.accept(null, "next");
        assertFalse(chained.claimDelivery());
        assertEquals(2, deliveries.get());
    }

    @Test
    public void prefetchWindowRetainsOverlappingPlaybackFramesAndDropsStaleScrubs() {
        java.util.Set<String> step1Window = java.util.Set.of("f2.jpg", "f3.jpg", "f4.jpg", "f5.jpg");
        java.util.Set<String> step2Window = java.util.Set.of("f3.jpg", "f4.jpg", "f5.jpg", "f6.jpg");
        java.util.Set<String> jumpedWindow = java.util.Set.of("f50.jpg", "f51.jpg", "f52.jpg");

        // Advancing one frame keeps overlapping upcoming frames eligible to finish decoding.
        assertTrue(ProjectSession.shouldPrefetchKey(step1Window, "f3.jpg"));
        assertTrue(ProjectSession.shouldPrefetchKey(step2Window, "f3.jpg"));
        assertFalse(ProjectSession.shouldPrefetchKey(step2Window, "f2.jpg"));

        // Scrubbing far away drops obsolete frames immediately.
        assertFalse(ProjectSession.shouldPrefetchKey(jumpedWindow, "f3.jpg"));
        assertTrue(ProjectSession.shouldPrefetchKey(jumpedWindow, "f50.jpg"));
    }
}
