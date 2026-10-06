package com.github.ucchyocean.lunachat.core.network;

import java.util.UUID;

/** Single source of truth for the production Paper/Velocity wire identity. */
public final class NetworkProtocol {
    // Wire 18 distinguishes ordinary STATE heartbeats from presence-directory rebuilds.
    // It includes wire 17 features plus acknowledged presence resynchronization.
    public static final int VERSION = 18;
    public static final String CHANNEL = "lunachat:network_v" + VERSION;
    /** Optional STATE-frame correlation marker requesting a presence-directory rebuild. */
    public static final UUID PRESENCE_RESYNC_STATE_MARKER = new UUID(0L, 1L);

    private NetworkProtocol() {}
}
