package com.github.ucchyocean.lunachat.core.translation;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LanguageTagTest {
    @Test
    void mapsSupportedMinecraftLocalesAndRejectsUnsupportedOnes() {
        assertEquals("ja", LanguageTag.fromMinecraftLocale("ja_jp").orElseThrow().value());
        assertEquals("en", LanguageTag.fromMinecraftLocale("en_us").orElseThrow().value());
        assertEquals("en", LanguageTag.fromMinecraftLocale("en_gb").orElseThrow().value());
        assertEquals("ko", LanguageTag.fromMinecraftLocale("ko_kr").orElseThrow().value());
        assertEquals("zh-Hans", LanguageTag.fromMinecraftLocale("zh_cn").orElseThrow().value());
        assertEquals("zh-Hant", LanguageTag.fromMinecraftLocale("zh_tw").orElseThrow().value());
        assertTrue(LanguageTag.fromMinecraftLocale("fr_fr").isEmpty());
        assertTrue(LanguageTag.parse("not a tag").isEmpty());
    }

    @Test
    void canonicalizesGeneralBcp47LanguageTags() {
        assertEquals("zh-Hant-TW", LanguageTag.of("zh_hant_tw").value());
        assertEquals("en-US", LanguageTag.of("EN_us").value());
    }

    @Test
    void matchesRegionalAliasesButDoesNotGuessBetweenScriptVariants() {
        assertEquals(LanguageTag.of("ja-JP"), LanguageTag.matchAllowed(LanguageTag.of("ja"),
                List.of(LanguageTag.of("en-US"), LanguageTag.of("ja-JP"))).orElseThrow());
        assertTrue(LanguageTag.matchAllowed(LanguageTag.of("zh"),
                List.of(LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant"))).isEmpty());
        assertEquals(LanguageTag.of("zh-Hant"), LanguageTag.matchAllowed(LanguageTag.of("zh-Hant"),
                List.of(LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant"))).orElseThrow());
    }
}
