package com.github.ucchyocean.lc3.bukkit;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BukkitEventListenerTest {

    @Test
    public void legacyBungeePassThroughIsIgnoredAtNetworkEdge() {
        assertFalse(BukkitEventListener.shouldUseLegacyBungeePassThrough(true, true));
    }

    @Test
    public void legacyBungeePassThroughRemainsAvailableOutsideNetworkEdge() {
        assertTrue(BukkitEventListener.shouldUseLegacyBungeePassThrough(true, false));
        assertFalse(BukkitEventListener.shouldUseLegacyBungeePassThrough(false, false));
    }
}
