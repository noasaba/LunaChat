package com.github.ucchyocean.lunachat.core.translation;

import java.util.List;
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
    void shortLanguageAliasMatchesAConfiguredRegionalTag() {
        SourceLanguageOverride.ParsedMessage parsed = SourceLanguageOverride.parse("!ja こんにちは",
                List.of(LanguageTag.of("en-US"), LanguageTag.of("ja-JP"))).orElseThrow();

        assertEquals(LanguageTag.of("ja-JP"), parsed.sourceLanguage());
        assertEquals("こんにちは", parsed.text());
    }

    @Test
    void ambiguousScriptAliasDoesNotSilentlyChooseOneVariant() {
        assertTrue(SourceLanguageOverride.parse("!zh hello",
                List.of(LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant"))).isEmpty());
        assertEquals(LanguageTag.of("zh-Hant"), SourceLanguageOverride.parse("!zh-Hant 你好",
                List.of(LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant"))).orElseThrow().sourceLanguage());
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
