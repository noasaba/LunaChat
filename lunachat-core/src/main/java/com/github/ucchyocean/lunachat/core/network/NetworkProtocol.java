package com.github.ucchyocean.lunachat.core.network;

/** Single source of truth for the production Paper/Velocity wire identity. */
public final class NetworkProtocol {
    // Wire 14 carries source-language metadata and external translation variants
    // in routed messages. Paper and Velocity must upgrade together.
    public static final int VERSION = 14;
    public static final String CHANNEL = "lunachat:network_v" + VERSION;

    private NetworkProtocol() {}
}
