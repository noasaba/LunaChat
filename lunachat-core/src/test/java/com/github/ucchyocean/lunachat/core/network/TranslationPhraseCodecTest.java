package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TranslationPhraseCodecTest {
    private final TranslationPhraseCodec codec = new TranslationPhraseCodec();

    @Test
    void roundTripsPhraseMutationsAndPagedStates() throws Exception {
        var entry = new TranslationPhraseBook.Entry(LanguageTag.of("en"), "hello", LanguageTag.of("ja"), "こんにちは");
        var add = TranslationPhraseCodec.Request.add(entry);
        assertEquals(add, codec.decodeRequest(codec.encodeRequest(add)));
        assertEquals(TranslationPhraseCodec.Request.list(20),
                codec.decodeRequest(codec.encodeRequest(TranslationPhraseCodec.Request.list(20))));
        assertEquals(TranslationPhraseCodec.Request.remove(entry.source(), entry.target(), entry.text()),
                codec.decodeRequest(codec.encodeRequest(
                        TranslationPhraseCodec.Request.remove(entry.source(), entry.target(), entry.text()))));
        var state = new TranslationPhraseCodec.State("OK", 1, List.of(entry));
        assertEquals(state, codec.decodeState(codec.encodeState(state)));
    }

    @Test
    void rejectsOverlongFieldsAndTooLargePages() {
        assertThrows(IllegalArgumentException.class, () -> new TranslationPhraseCodec.Request(
                TranslationPhraseCodec.Action.ADD, 0, "en", "ja", "x".repeat(257), "訳"));
        assertThrows(IllegalArgumentException.class, () -> new TranslationPhraseCodec.State(
                "OK", 21, java.util.Collections.nCopies(21,
                        new TranslationPhraseBook.Entry(LanguageTag.of("en"), "hello", LanguageTag.of("ja"), "こんにちは"))));
    }
}
