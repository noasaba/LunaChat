package com.github.ucchyocean.lunachat.core.translation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SourceLanguageOverrideTest {
    @Test
    void parsesSupportedOneMessageLanguageOverride() {
        SourceLanguageOverride.ParsedMessage parsed = SourceLanguageOverride.parse("!en hello world").orElseThrow();

        assertEquals(LanguageTag.of("en"), parsed.sourceLanguage());
        assertEquals("hello world", parsed.text());
    }

    @Test
    void preservesMessagesThatAreNotOverrides() {
        assertTrue(SourceLanguageOverride.parse("!hello world").isEmpty());
        assertTrue(SourceLanguageOverride.parse("!en").isEmpty());
        assertTrue(SourceLanguageOverride.parse("!en   ").isEmpty());
        assertTrue(SourceLanguageOverride.parse("!fr bonjour").isEmpty());
        assertTrue(SourceLanguageOverride.parse("hello world").isEmpty());
    }

    @Test
    void explicitMessageLanguageTakesPrecedenceOverSenderLocale() {
        assertEquals("en", SourceLanguageOverride.preferExplicitSource("en", "ja"));
        assertEquals("ja", SourceLanguageOverride.preferExplicitSource(" ", "ja"));
        assertEquals("ja", SourceLanguageOverride.preferExplicitSource(null, "ja"));
    }
}
