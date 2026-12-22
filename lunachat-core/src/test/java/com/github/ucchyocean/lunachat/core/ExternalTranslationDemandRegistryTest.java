package com.github.ucchyocean.lunachat.core;

import com.github.ucchyocean.lunachat.api.ChannelId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ExternalTranslationDemandRegistryTest {
    @Test void aggregatesProvidersAndRemovesOnlyTheUpdatingProvidersDemand() {
        ExternalTranslationDemandRegistry registry = new ExternalTranslationDemandRegistry();
        ChannelId channel = ChannelId.random();
        registry.update("bridge-one", Map.of(channel.value(), Set.of("ja")));
        registry.update("bridge-two", Map.of(channel.value(), Set.of("fr")));

        assertTrue(registry.isRequired(channel, "ja-JP"));
        assertTrue(registry.isRequired(channel, "fr"));

        registry.update("bridge-one", Map.of());
        assertFalse(registry.isRequired(channel, "ja"));
        assertTrue(registry.isRequired(channel, "fr"));
        registry.update("bridge-two", Map.of());
        assertTrue(registry.snapshot().isEmpty());
    }

    @Test void observersReceiveInitialAndChangedImmutableSnapshots() throws Exception {
        ExternalTranslationDemandRegistry registry = new ExternalTranslationDemandRegistry();
        ChannelId channel = ChannelId.random();
        var observed = new java.util.ArrayList<Map<ChannelId, Set<String>>>();
        AutoCloseable subscription = registry.observe(observed::add);
        registry.update("lunabridge.discord", Map.of(channel.value(), Set.of("ja")));
        subscription.close();
        registry.update("lunabridge.discord", Map.of());

        assertEquals(List.of(Map.of(), Map.of(channel, Set.of("ja"))), observed);
        assertThrows(UnsupportedOperationException.class,
                () -> observed.get(1).put(ChannelId.random(), Set.of("fr")));
    }

    @Test void rejectsMalformedOrUnboundedDemand() {
        ExternalTranslationDemandRegistry registry = new ExternalTranslationDemandRegistry();
        assertThrows(IllegalArgumentException.class,
                () -> registry.update("bridge", Map.of("not-a-uuid", Set.of("ja"))));
        assertThrows(IllegalArgumentException.class,
                () -> registry.update("bridge", Map.of(ChannelId.random().value(), Set.of("ja--JP"))));
        assertThrows(IllegalArgumentException.class,
                () -> registry.update("lunachat.network-authority", Map.of()));
    }
}
