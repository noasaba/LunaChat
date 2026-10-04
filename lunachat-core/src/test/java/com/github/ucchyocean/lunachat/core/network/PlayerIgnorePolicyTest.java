package com.github.ucchyocean.lunachat.core.network;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerIgnorePolicyTest {
    @Test void ignoreIsDirectedAndDoesNotRestrictSpeakerOrOtherViewers() {
        UUID viewer = UUID.randomUUID();
        UUID ignored = UUID.randomUUID();
        UUID otherViewer = UUID.randomUUID();

        assertTrue(PlayerIgnorePolicy.hides(viewer, ignored, Set.of(ignored)));
        assertFalse(PlayerIgnorePolicy.hides(ignored, viewer, Set.of()));
        assertFalse(PlayerIgnorePolicy.hides(otherViewer, ignored, Set.of()));
        assertFalse(PlayerIgnorePolicy.hides(viewer, viewer, Set.of(viewer)));
    }
}
