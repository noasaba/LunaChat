package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VelocityTranslationPhraseStoreTest {
    @TempDir Path directory;

    @Test
    void phraseMutationsAreAtomicSharedAndSurviveRestart() throws Exception {
        var logger = LoggerFactory.getLogger(getClass());
        var store = new VelocityTranslationPhraseStore(directory, logger);
        var add = TranslationPhraseCodec.Request.add(new com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook.Entry(
                LanguageTag.of("en"), " hello ", LanguageTag.of("ja"), "こんにちは"));
        assertEquals("OK", store.add(add).status());
        assertEquals("こんにちは", store.find("hello", LanguageTag.of("en"), LanguageTag.of("ja")));

        var restarted = new VelocityTranslationPhraseStore(directory, logger);
        assertEquals(1, restarted.list(0).total());
        assertEquals("こんにちは", restarted.find("hello", LanguageTag.of("en"), LanguageTag.of("ja")));
        assertEquals("OK", store.add(TranslationPhraseCodec.Request.add(
                new com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook.Entry(
                        LanguageTag.of("en"), "good morning", LanguageTag.of("ja"), "おはよう"))).status());
        assertEquals(2, restarted.reload());
        assertEquals("おはよう", restarted.find("good morning", LanguageTag.of("en"), LanguageTag.of("ja")));
        assertEquals("OK", restarted.remove(TranslationPhraseCodec.Request.remove(
                LanguageTag.of("en"), LanguageTag.of("ja"), "hello")).status());
        assertNull(restarted.find("hello", LanguageTag.of("en"), LanguageTag.of("ja")));
    }

    @Test
    void firstRunConfigKeepsProviderDisabledAndHasDirectCredentialField() throws Exception {
        var values = VelocityTranslationConfig.load(directory);
        assertEquals("false", values.getProperty("enabled"));
        assertEquals("", values.getProperty("providers.gemini.api-key"));
        String content = java.nio.file.Files.readString(directory.resolve("translation.properties"));
        assertTrue(content.contains("# Available language examples"));
        assertFalse(content.contains("AIza"));
    }
}
