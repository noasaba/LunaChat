package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.Assert.*;

public class PlayerTranslationPreferencesTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void languageAndTranslationSwitchPersistAndResetIndependently() throws Exception {
        File file = new File(temporary.getRoot(), "translation-preferences.yml");
        UUID player = UUID.randomUUID();
        PlayerTranslationPreferences preferences = PlayerTranslationPreferences.open(file,
                Logger.getLogger(getClass().getName()));

        preferences.set(player, LanguageTag.of("en"));
        preferences.setTranslationEnabled(player, false);

        PlayerTranslationPreferences reloaded = PlayerTranslationPreferences.open(file,
                Logger.getLogger(getClass().getName()));
        assertEquals(Optional.of(LanguageTag.of("en")), reloaded.get(player));
        assertFalse(reloaded.isTranslationEnabled(player));

        assertTrue(reloaded.reset(player));
        PlayerTranslationPreferences afterLanguageReset = PlayerTranslationPreferences.open(file,
                Logger.getLogger(getClass().getName()));
        assertTrue(afterLanguageReset.get(player).isEmpty());
        assertFalse(afterLanguageReset.isTranslationEnabled(player));

        afterLanguageReset.setTranslationEnabled(player, true);
        PlayerTranslationPreferences afterEnable = PlayerTranslationPreferences.open(file,
                Logger.getLogger(getClass().getName()));
        assertTrue(afterEnable.isTranslationEnabled(player));
        assertTrue(afterEnable.get(player).isEmpty());
    }

    @Test
    public void unsetLanguageUsesClientLocaleAndExplicitSelectionOverridesIt() {
        assertEquals("ja_jp", PlayerTranslationPreferences.languageOrClient(Optional.empty(), "ja_jp"));
        assertEquals("en", PlayerTranslationPreferences.languageOrClient(
                Optional.of(LanguageTag.of("en")), "ja_jp"));
    }

    @Test
    public void networkCacheFailsClosedUntilAuthorityStateArrivesAndDoesNotWriteLocalData() throws Exception {
        File shouldNotExist = new File(temporary.getRoot(), "network-cache.yml");
        UUID player = UUID.randomUUID();
        PlayerTranslationPreferences preferences = PlayerTranslationPreferences.networkCache();
        assertFalse(preferences.isTranslationEnabled(player));
        assertFalse(preferences.isLoaded(player));

        preferences.replaceNetwork(player, LanguageTag.of("ja"), false);
        assertTrue(preferences.isLoaded(player));
        assertEquals(Optional.of(LanguageTag.of("ja")), preferences.get(player));
        assertFalse(preferences.isTranslationEnabled(player));
        assertFalse(shouldNotExist.exists());

        preferences.markUnloaded(player);
        assertFalse(preferences.isLoaded(player));
        assertFalse(preferences.isTranslationEnabled(UUID.randomUUID()));
    }

    @Test
    public void networkCacheDiscardsStaleTranslationPermissionAndLocaleUntilReloaded() {
        UUID player = UUID.randomUUID();
        PlayerTranslationPreferences preferences = PlayerTranslationPreferences.networkCache();
        preferences.replaceNetwork(player, LanguageTag.of("en"), true);
        assertTrue(preferences.isTranslationEnabled(player));
        assertEquals(Optional.of(LanguageTag.of("en")), preferences.get(player));

        preferences.markUnloaded(player);

        assertFalse("stale ON must not trigger paid translations during re-sync", preferences.isTranslationEnabled(player));
        assertTrue("stale locale must not override the current client locale", preferences.get(player).isEmpty());

        preferences.replaceNetwork(player, LanguageTag.of("ja"), false);
        assertFalse(preferences.isTranslationEnabled(player));
        assertEquals(Optional.of(LanguageTag.of("ja")), preferences.get(player));
    }
}
