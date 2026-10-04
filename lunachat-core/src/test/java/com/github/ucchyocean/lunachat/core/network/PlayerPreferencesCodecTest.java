package com.github.ucchyocean.lunachat.core.network;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerPreferencesCodecTest {
    private final PlayerPreferencesCodec codec = new PlayerPreferencesCodec();

    @Test void roundTripsRequestsMutationsAndStates() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        assertEquals(owner, codec.decodeRequest(codec.encodeRequest(owner)));
        assertEquals(new PlayerPreferencesCodec.Mutation(owner, target, true),
                codec.decodeMutation(codec.encodeMutation(new PlayerPreferencesCodec.Mutation(owner, target, true))));
        var adminMutation = PlayerPreferencesCodec.Mutation.adminIgnore(owner, target, true);
        assertEquals(adminMutation, codec.decodeMutation(codec.encodeMutation(adminMutation)));
        var clearLanguage = PlayerPreferencesCodec.Mutation.translationLanguage(owner, null);
        assertEquals(clearLanguage, codec.decodeMutation(codec.encodeMutation(clearLanguage)));
        var disableTranslation = PlayerPreferencesCodec.Mutation.translationEnabled(owner, false);
        assertEquals(disableTranslation, codec.decodeMutation(codec.encodeMutation(disableTranslation)));
        var enableAllTranslations = PlayerPreferencesCodec.Mutation.adminTranslationEnableAll(owner);
        assertEquals(enableAllTranslations,
                codec.decodeMutation(codec.encodeMutation(enableAllTranslations)));
        var state = new PlayerPreferencesCodec.State("OK",
                new PlayerPreferencesCodec.Preferences(owner, Set.of(target), Set.of(UUID.randomUUID()),
                        "zh-Hans", false));
        assertEquals(state, codec.decodeState(codec.encodeState(state)));
    }

    @Test void rejectsTruncatedAndOversizedPreferences() {
        assertThrows(IOException.class, () -> codec.decodeRequest(new byte[]{1}));
        assertThrows(IllegalArgumentException.class, () -> new PlayerPreferencesCodec.Preferences(
                UUID.randomUUID(), java.util.stream.IntStream.range(0, 1025)
                        .mapToObj(ignored -> UUID.randomUUID()).collect(java.util.stream.Collectors.toSet())));
    }
}
