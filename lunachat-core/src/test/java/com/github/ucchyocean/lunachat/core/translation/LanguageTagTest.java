package com.github.ucchyocean.lunachat.core.translation;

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
}
