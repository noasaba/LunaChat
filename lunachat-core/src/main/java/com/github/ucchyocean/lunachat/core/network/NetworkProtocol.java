package com.github.ucchyocean.lunachat.core.network;

/** Single source of truth for the production Paper/Velocity wire identity. */
public final class NetworkProtocol {
    // Wire 17 adds authenticated Paper-to-Velocity translation request/result frames.
    // It includes wire 16 features plus authenticated translation RPC (wire 17).
    public static final int VERSION = 17;
    public static final String CHANNEL = "lunachat:network_v" + VERSION;

    private NetworkProtocol() {}
}
