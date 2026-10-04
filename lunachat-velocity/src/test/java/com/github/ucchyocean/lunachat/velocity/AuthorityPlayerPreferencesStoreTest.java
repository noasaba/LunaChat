package com.github.ucchyocean.lunachat.velocity;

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
        assertEquals(Set.of(first), store.update(owner, first, true));
        assertEquals(Set.of(first, second), store.update(owner, second, true));

        AuthorityPlayerPreferencesStore restarted = new AuthorityPlayerPreferencesStore(directory);
        assertEquals(Set.of(first, second), restarted.ignoredPlayers(owner));
        assertEquals(Set.of(second), restarted.update(owner, first, false));
        assertEquals(Set.of(second), new AuthorityPlayerPreferencesStore(directory).ignoredPlayers(owner));
    }

    @Test void rejectsUnknownSchemaWithoutOverwritingData() throws Exception {
        Files.writeString(directory.resolve("player-preferences.properties"), "schema=9\n");
        assertThrows(IOException.class, () -> new AuthorityPlayerPreferencesStore(directory));
        assertEquals("schema=9\n", Files.readString(directory.resolve("player-preferences.properties")));
    }
}
