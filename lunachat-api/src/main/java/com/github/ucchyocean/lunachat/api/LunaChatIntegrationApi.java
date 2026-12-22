package com.github.ucchyocean.lunachat.api;

import java.util.Set;
import java.util.Map;

/** Entry point exposed by an initialized LunaChat runtime. */
public interface LunaChatIntegrationApi {
    ApiVersion apiVersion();
    RuntimeRole runtimeRole();
    Set<Capability> capabilities();
    ChannelQueryService channels();
    MessageGateway messages();
    NetworkStatusService networkStatus();

    /**
     * Replaces the external translation targets required by one integration.
     * Keys are stable LunaChat channel UUIDs and values are BCP 47 target
     * language tags. Integrations should send an empty map when they no longer
     * have outbound recipients. Older runtimes may ignore this optional demand
     * signal; callers that need compatibility should discover it reflectively.
     */
    default void updateExternalTranslationDemand(String integrationId,
            Map<String, Set<String>> targetLanguagesByChannelId) { }
}
