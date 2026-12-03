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
}
