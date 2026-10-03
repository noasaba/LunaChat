package com.github.ucchyocean.lunachat.core.translation;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranslationTextTest {
    @Test
    void recognizesJapaneseAndEnglishAsTranslatableText() {
        assertTrue(TranslationText.hasTranslatableText("こんにちは https://example.test/path"));
        assertTrue(TranslationText.hasTranslatableText("Please visit example.test/help"));
    }

    @Test
    void skipsOnlyProtectedOrNonlinguisticContent() {
        assertFalse(TranslationText.hasTranslatableText("https://example.test/a?x=1!"));
        assertFalse(TranslationText.hasTranslatableText("example.test/help"));
        assertFalse(TranslationText.hasTranslatableText("/home spawn"));
        assertFalse(TranslationText.hasTranslatableText("minecraft:stone"));
        assertFalse(TranslationText.hasTranslatableText("12345 !?"));
    }
}
