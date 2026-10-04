package com.github.ucchyocean.lunachat.core.network;

/** Single source of truth for the production Paper/Velocity wire identity. */
public final class NetworkProtocol {
    // Player preference frames require Velocity-owned state; Paper and Velocity
    // must upgrade together so ignores remain consistent across backend servers.
    public static final int VERSION = 10;
    public static final String CHANNEL = "lunachat:network_v" + VERSION;

    private NetworkProtocol() {}
}
