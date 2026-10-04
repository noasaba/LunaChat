package com.github.ucchyocean.lunachat.core.network;

/** Single source of truth for the production Paper/Velocity wire identity. */
public final class NetworkProtocol {
    // Player preference frames carry regular/admin ignores, translation settings,
    // administrator translation bulk updates, and acknowledged snapshot delivery.
    // The payload is incompatible with older backends; Paper and Velocity must upgrade together.
    public static final int VERSION = 13;
    public static final String CHANNEL = "lunachat:network_v" + VERSION;

    private NetworkProtocol() {}
}
