package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AuthorityPlayerPreferencesStoreTest {
    @TempDir Path directory;

    @Test void ignoresAreAtomicAndPersistAcrossAuthorityRestart() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        AuthorityPlayerPreferencesStore store = new AuthorityPlayerPreferencesStore(directory);
        assertEquals(Set.of(first), store.update(new PlayerPreferencesCodec.Mutation(owner, first, true)).ignoredPlayers());
        assertEquals(Set.of(first, second), store.update(new PlayerPreferencesCodec.Mutation(owner, second, true)).ignoredPlayers());

        AuthorityPlayerPreferencesStore restarted = new AuthorityPlayerPreferencesStore(directory);
        assertEquals(Set.of(first, second), restarted.ignoredPlayers(owner));
        assertEquals(Set.of(second), restarted.update(new PlayerPreferencesCodec.Mutation(owner, first, false)).ignoredPlayers());
        assertEquals(Set.of(second), new AuthorityPlayerPreferencesStore(directory).ignoredPlayers(owner));
    }

    @Test void rejectsUnknownSchemaWithoutOverwritingData() throws Exception {
        Files.writeString(directory.resolve("player-preferences.properties"), "schema=9\n");
        assertThrows(IOException.class, () -> new AuthorityPlayerPreferencesStore(directory));
        assertEquals("schema=9\n", Files.readString(directory.resolve("player-preferences.properties")));
    }

    @Test void schemaOneIgnoreDataMigratesAndNewPreferencesSurviveRestart() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID regular = UUID.randomUUID();
        UUID admin = UUID.randomUUID();
        Files.writeString(directory.resolve("player-preferences.properties"),
                "schema=1\nplayer." + owner + ".ignored=" + regular + "\n");

        AuthorityPlayerPreferencesStore migrated = new AuthorityPlayerPreferencesStore(directory);
        assertEquals(Set.of(regular), migrated.ignoredPlayers(owner));
        assertTrue(migrated.adminIgnoredPlayers(owner).isEmpty());
        migrated.update(PlayerPreferencesCodec.Mutation.adminIgnore(owner, admin, true));
        migrated.update(PlayerPreferencesCodec.Mutation.translationLanguage(owner, "ja"));
        migrated.update(PlayerPreferencesCodec.Mutation.translationEnabled(owner, false));

        AuthorityPlayerPreferencesStore restarted = new AuthorityPlayerPreferencesStore(directory);
        var preferences = restarted.get(owner);
        assertEquals(Set.of(regular), preferences.ignoredPlayers());
        assertEquals(Set.of(admin), preferences.adminIgnoredPlayers());
        assertEquals("ja", preferences.translationLanguage());
        assertFalse(preferences.translationEnabled());
        assertTrue(Files.readString(directory.resolve("player-preferences.properties")).contains("schema=2"));
    }

    @Test void enablingAllUpdatesOnlineAndOfflineSavedPreferencesWithoutChangingOtherFields() throws Exception {
        UUID offlineWithLocale = UUID.randomUUID();
        UUID offlineDisabled = UUID.randomUUID();
        UUID ignored = UUID.randomUUID();
        UUID adminIgnored = UUID.randomUUID();
        UUID onlineWithoutSavedRecord = UUID.randomUUID();
        AuthorityPlayerPreferencesStore store = new AuthorityPlayerPreferencesStore(directory);
        store.update(PlayerPreferencesCodec.Mutation.translationLanguage(offlineWithLocale, "ja"));
        store.update(PlayerPreferencesCodec.Mutation.translationEnabled(offlineDisabled, false));
        store.update(PlayerPreferencesCodec.Mutation.adminIgnore(offlineWithLocale, adminIgnored, true));
        store.update(new PlayerPreferencesCodec.Mutation(offlineDisabled, ignored, true));

        var onlineStates = store.enableTranslationForAll(Set.of(onlineWithoutSavedRecord));

        assertTrue(store.get(offlineWithLocale).translationEnabled());
        assertEquals("ja", store.get(offlineWithLocale).translationLanguage());
        assertEquals(Set.of(adminIgnored), store.get(offlineWithLocale).adminIgnoredPlayers());
        assertTrue(store.get(offlineDisabled).translationEnabled());
        assertEquals(Set.of(ignored), store.get(offlineDisabled).ignoredPlayers());
        assertTrue(onlineStates.get(onlineWithoutSavedRecord).translationEnabled());

        AuthorityPlayerPreferencesStore restarted = new AuthorityPlayerPreferencesStore(directory);
        assertTrue(restarted.get(offlineWithLocale).translationEnabled());
        assertEquals("ja", restarted.get(offlineWithLocale).translationLanguage());
        assertEquals(Set.of(adminIgnored), restarted.get(offlineWithLocale).adminIgnoredPlayers());
        assertTrue(restarted.get(offlineDisabled).translationEnabled());
        assertEquals(Set.of(ignored), restarted.get(offlineDisabled).ignoredPlayers());
        assertTrue(restarted.get(onlineWithoutSavedRecord).translationEnabled());
    }
}
