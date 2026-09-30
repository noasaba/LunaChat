package com.github.ucchyocean.lunachat.core.network;

/** Single source of truth for the production Paper/Velocity wire identity. */
public final class NetworkProtocol {
    // Source-language metadata changes MESSAGE and private-message payloads.
    // These payloads are not backward compatible; Paper and Velocity must upgrade together.
    public static final int VERSION = 9;
    public static final String CHANNEL = "lunachat:network_v" + VERSION;

    private NetworkProtocol() {}
}
