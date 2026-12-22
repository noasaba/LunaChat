package com.github.ucchyocean.lc3.integration;

import org.junit.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PaperNetworkEdgeTranslationTimeoutTest {
    @Test
    public void rpcWindowKeepsGeminiResultThatArrivesAfterTheFormerFiveSecondDeadline() {
        Instant sentAt = Instant.parse("2026-10-06T00:00:00Z");
        Duration configuredProviderTimeout = Duration.ofSeconds(15);
        Instant delayedGeminiResultAt = sentAt.plusMillis(10_700);

        Instant deadline = PaperNetworkEdge.translationRpcDeadline(sentAt, configuredProviderTimeout);

        assertTrue("the old five-second request deadline would discard this valid response",
                sentAt.plusSeconds(5).isBefore(delayedGeminiResultAt));
        assertTrue("the RPC deadline must allow the configured Gemini timeout plus transport margin",
                deadline.isAfter(delayedGeminiResultAt));
        assertEquals(sentAt.plusSeconds(20), deadline);
        assertEquals(400L, PaperNetworkEdge.translationRpcTimeoutTicks(configuredProviderTimeout));
    }

    @Test
    public void rpcWindowCoversVelocitysMaximumProviderTimeout() {
        Duration maximumProviderTimeout = Duration.ofSeconds(30);

        assertEquals(Duration.ofSeconds(35), PaperNetworkEdge.translationRpcLifetime(maximumProviderTimeout));
        assertEquals(700L, PaperNetworkEdge.translationRpcTimeoutTicks(maximumProviderTimeout));
    }
}
