package com.github.ucchyocean.lc3.integration;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.Assert.*;

public class PlayerIgnorePreferencesTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void ignoreListsPersistPerOwnerAndCanBeCleared() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID ignored = UUID.randomUUID();
        File file = new File(temporary.getRoot(), "player-ignores.yml");
        PlayerIgnorePreferences preferences = PlayerIgnorePreferences.open(file, Logger.getLogger(getClass().getName()));

        preferences.replace(owner, Set.of(ignored));

        PlayerIgnorePreferences reloaded = PlayerIgnorePreferences.open(file, Logger.getLogger(getClass().getName()));
        assertTrue(reloaded.isLoaded(owner));
        assertTrue(reloaded.get(owner).contains(ignored));
        reloaded.replace(owner, Set.of());
        assertTrue(PlayerIgnorePreferences.open(file, Logger.getLogger(getClass().getName())).get(owner).isEmpty());
    }

    @Test public void regularAndAdminIgnoreListsRemainSeparateAndDurable() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID regular = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        File file = new File(temporary.getRoot(), "player-ignores.yml");
        PlayerIgnorePreferences preferences = PlayerIgnorePreferences.open(file, Logger.getLogger(getClass().getName()));
        preferences.replace(owner, Set.of(regular), Set.of(admin));

        PlayerIgnorePreferences reloaded = PlayerIgnorePreferences.open(file, Logger.getLogger(getClass().getName()));
        assertEquals(Set.of(regular), reloaded.get(owner));
        assertEquals(Set.of(admin), reloaded.getAdmin(owner));
        reloaded.replace(owner, Set.of());
        assertTrue(reloaded.get(owner).isEmpty());
        assertEquals(Set.of(admin), PlayerIgnorePreferences.open(file, Logger.getLogger(getClass().getName())).getAdmin(owner));
    }
}
