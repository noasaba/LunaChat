package com.github.ucchyocean.lunachat.core.network;

import java.util.Set;
import java.util.UUID;

/** Directed ignore policy: only the viewer's preference controls delivery. */
public final class PlayerIgnorePolicy {
    private PlayerIgnorePolicy() {}

    public static boolean hides(UUID viewer, UUID speaker, Set<UUID> ignoredPlayers) {
        return viewer != null && speaker != null && !viewer.equals(speaker)
                && ignoredPlayers != null && ignoredPlayers.contains(speaker);
    }
}
