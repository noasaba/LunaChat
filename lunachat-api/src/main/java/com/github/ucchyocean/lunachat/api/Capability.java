package com.github.ucchyocean.lunachat.api;

/** Explicit operations advertised by a runtime; callers check before use. */
public enum Capability {
    QUERY_CHANNELS,
    OBSERVE_ACCEPTED_MESSAGES,
    OBSERVE_ACCEPTED_MESSAGE_CONTEXTS,
    PUBLISH_EXTERNAL_MESSAGES,
    QUERY_NETWORK_STATUS,
    EXTERNAL_TRANSLATION_DEMANDS
}
