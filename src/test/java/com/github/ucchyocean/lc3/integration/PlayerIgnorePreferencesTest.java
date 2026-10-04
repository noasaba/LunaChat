package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChat;
import com.github.ucchyocean.lc3.LunaChatMode;
import com.github.ucchyocean.lc3.LunaChatStandalone;
import com.github.ucchyocean.lc3.channel.ChannelManager;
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

    @Test public void standaloneIgnoreReadIncludesAdminEnforcedStateAfterNormalUnignore() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        var instanceField = LunaChat.class.getDeclaredField("instance");
        instanceField.setAccessible(true);
        Object previousInstance = instanceField.get(null);
        var modeField = LunaChat.class.getDeclaredField("mode");
        modeField.setAccessible(true);
        Object previousMode = modeField.get(null);
        PaperIntegrationService integration = null;
        try {
            LunaChatStandalone plugin = new LunaChatStandalone(temporary.newFolder());
            plugin.onEnable();
            integration = new PaperIntegrationService((ChannelManager) plugin.getLunaChatAPI(),
                    Runnable::run, Logger.getLogger(getClass().getName()));
            integration.updateAdminPlayerIgnore(owner, target, true).join();

            var beforeUnignore = integration.playerIgnorePreferences(owner).join();
            assertEquals(Set.of(target), beforeUnignore.preferences().adminIgnoredPlayers());
            assertTrue(integration.isPlayerIgnoring(owner, target));

            var afterUnignore = integration.updatePlayerIgnore(owner, target, false).join();
            assertTrue(afterUnignore.preferences().ignoredPlayers().isEmpty());
            assertEquals(Set.of(target), afterUnignore.preferences().adminIgnoredPlayers());
            assertTrue("normal unignore must not clear the admin-enforced hide", integration.isPlayerIgnoring(owner, target));
        } finally {
            if (integration != null) integration.stop();
            instanceField.set(null, previousInstance);
            modeField.set(null, previousMode);
        }
    }
}
