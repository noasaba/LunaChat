package com.github.ucchyocean.lunachat.velocity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VelocityTranslationConfigTest {
    @TempDir Path directory;

    @Test void firstRunConfigIsOptInUsesRpcCompatibleDeadlineAndProvidesDirectKeyFields() throws Exception {
        var values = VelocityTranslationConfig.load(directory);
        String contents = Files.readString(directory.resolve("translation.properties"));

        assertEquals("false", values.getProperty("enabled"));
        assertEquals("gemini-3.5-flash-lite", values.getProperty("model"));
        assertEquals("4000", values.getProperty("timeout-ms"));
        assertEquals("", values.getProperty("providers.gemini.api-key"));
        assertEquals("", values.getProperty("providers.openai.api-key"));
        assertEquals("", values.getProperty("providers.deepl.api-key"));
        assertEquals("", values.getProperty("providers.google.api-key"));
        assertEquals("", values.getProperty("providers.deepseek.api-key"));
        assertEquals("", values.getProperty("providers.openai-compatible.api-key"));
        assertTrue(contents.contains("API keys are read directly from this file"));
        assertFalse(contents.contains("providers.gemini.key-env="));
    }

    @Test void directGeminiKeyEnablesNetworkTranslationWithoutExposingItInStatus() throws Exception {
        String secret = "test-gemini-key-do-not-log";
        Files.writeString(directory.resolve("translation.properties"), """
                enabled=true
                provider=gemini
                model=gemini-3.5-flash-lite
                allowed-languages=en,ja
                timeout-ms=15000
                providers.gemini.api-key=%s
                cache.storage=sqlite
                cache.sqlite.file=translation-cache.db
                """.formatted(secret));

        var runtime = VelocityTranslationRuntime.load(directory,
                org.slf4j.LoggerFactory.getLogger(getClass()));
        try {
            assertTrue(runtime.status().contains("ready; provider=gemini"));
            assertTrue(runtime.status().contains("timeoutMs=15000"));
            assertFalse(runtime.status().contains(secret));
        } finally {
            runtime.close();
        }
    }

    @Test void timeoutIsCappedAtThirtySeconds() throws Exception {
        Files.writeString(directory.resolve("translation.properties"), "enabled=false\ntimeout-ms=30001\n");

        var runtime = VelocityTranslationRuntime.load(directory,
                org.slf4j.LoggerFactory.getLogger(getClass()));
        try {
            assertTrue(runtime.status().startsWith("invalid config"));
        } finally {
            runtime.close();
        }
    }

    @Test void authorityResolvesBaseAliasesAndRejectsAmbiguousScriptTags() throws Exception {
        Files.writeString(directory.resolve("translation.properties"), """
                enabled=false
                allowed-languages=ja-JP,zh-Hans,zh-Hant
                """);

        var runtime = VelocityTranslationRuntime.load(directory,
                org.slf4j.LoggerFactory.getLogger(getClass()));
        try {
            assertEquals(com.github.ucchyocean.lunachat.core.translation.LanguageTag.of("ja-JP"),
                    runtime.resolveAllowedLanguage(com.github.ucchyocean.lunachat.core.translation.LanguageTag.of("ja")));
            assertNull(runtime.resolveAllowedLanguage(
                    com.github.ucchyocean.lunachat.core.translation.LanguageTag.of("zh")));
        } finally {
            runtime.close();
        }
    }
}
