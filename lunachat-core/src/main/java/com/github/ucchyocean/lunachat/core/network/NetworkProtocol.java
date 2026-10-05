package com.github.ucchyocean.lunachat.core.network;

/** Single source of truth for the production Paper/Velocity wire identity. */
public final class NetworkProtocol {
    // Wire 16 adds empty PRIVATE_REQUEST support for opening tell/reply state.
    // It also includes wire 14 translated variants and wire 15 demand snapshots.
    public static final int VERSION = 16;
    public static final String CHANNEL = "lunachat:network_v" + VERSION;

    private NetworkProtocol() {}
}
