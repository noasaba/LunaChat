package com.github.ucchyocean.lc3.integration;

import org.junit.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PaperNetworkEdgeLeaseTest {
    @Test
    public void authorityLeaseExpiresSoBukkitPresenceCanFallBack() {
        long response = 1_000_000L;
        assertTrue(PaperNetworkEdge.authorityLeaseValid(response, response + 10_000L));
        assertFalse(PaperNetworkEdge.authorityLeaseValid(response, response + 25_001L));
        assertFalse(PaperNetworkEdge.authorityLeaseValid(0L, response));
    }

    @Test
    public void staleLeaseRequiresPlayerPreferencesToBeRevalidated() {
        long response = 1_000_000L;
        assertTrue(PaperNetworkEdge.authorityLeaseExpired(response, response + 25_001L));
        assertFalse(PaperNetworkEdge.authorityLeaseExpired(response, response + 25_000L));
        assertFalse(PaperNetworkEdge.authorityLeaseExpired(0L, response));
    }

    @Test
    public void timedOutPreferenceResponseIdStaysCancelledForTheResponseLifetime() {
        Instant requestExpiry = Instant.parse("2026-10-04T12:00:15Z");
        Instant timedOutAt = requestExpiry.plusMillis(100);
        UUID requestId = UUID.randomUUID();
        Map<UUID, Instant> cancelled = new HashMap<>();

        PaperNetworkEdge.rememberCancelledPreferenceResponse(cancelled, requestId, requestExpiry, timedOutAt);

        assertEquals(requestExpiry.plusSeconds(15), cancelled.get(requestId));
        assertTrue("a late but still-valid request reply must be recognized as cancelled",
                PaperNetworkEdge.consumeCancelledPreferenceResponse(cancelled, requestId,
                        requestExpiry.plusSeconds(14)));
        assertFalse(cancelled.containsKey(requestId));
    }

    @Test
    public void randomIdPreferencePushIsNotMistakenForACancelledRequest() {
        Map<UUID, Instant> cancelled = new HashMap<>();
        assertFalse("unsolicited admin preference pushes use their own random IDs",
                PaperNetworkEdge.consumeCancelledPreferenceResponse(cancelled, UUID.randomUUID(), Instant.now()));
    }
}
