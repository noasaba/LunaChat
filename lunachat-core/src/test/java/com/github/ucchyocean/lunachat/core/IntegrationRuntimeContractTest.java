package com.github.ucchyocean.lunachat.core;

import com.github.ucchyocean.lunachat.api.*;
import com.github.ucchyocean.lunachat.testkit.IntegrationApiContract;
import org.junit.jupiter.api.AfterEach;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

public final class IntegrationRuntimeContractTest extends IntegrationApiContract {
    private final ChannelDescriptor descriptor = new ChannelDescriptor(ChannelId.random(), "global", Set.of("g"), true);
    private final InMemoryChannelDirectory directory = new InMemoryChannelDirectory();
    private final IntegrationRuntime authority;
    private final IntegrationRuntime edge;
    public IntegrationRuntimeContractTest() {
        directory.put(descriptor);
        authority = IntegrationRuntime.authority(RuntimeRole.STANDALONE_AUTHORITY, directory,
                message -> CompletableFuture.completedFuture(message), Clock.systemUTC(), "paper-1", 32, 128);
        edge = IntegrationRuntime.edge(directory, Clock.systemUTC());
    }
    @Override protected LunaChatIntegrationApi authority() { return authority; }
    @Override protected LunaChatIntegrationApi edge() { return edge; }
    @Override protected ChannelDescriptor externalChannel() { return descriptor; }
    @AfterEach void close() { authority.close(); edge.close(); }

    @org.junit.jupiter.api.Test void externalTranslationDemandIsOptionalAndChannelScoped() {
        assertTrue(authority.capabilities().contains(Capability.EXTERNAL_TRANSLATION_DEMANDS));
        assertFalse(authority.isExternalTranslationDemanded(descriptor.id(), "ja"));
        authority.updateExternalTranslationDemand("lunabridge.discord",
                Map.of(descriptor.id().value(), Set.of("ja")));
        assertTrue(authority.isExternalTranslationDemanded(descriptor.id(), "ja-JP"));
        assertFalse(authority.isExternalTranslationDemanded(ChannelId.random(), "ja"));
        authority.updateExternalTranslationDemand("lunabridge.discord", Map.of());
        assertFalse(authority.isExternalTranslationDemanded(descriptor.id(), "ja"));
    }
}
