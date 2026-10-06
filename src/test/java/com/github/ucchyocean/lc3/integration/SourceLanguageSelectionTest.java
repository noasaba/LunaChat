package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class SourceLanguageSelectionTest {
    private static final List<LanguageTag> ENGLISH_AND_JAPANESE = List.of(
            LanguageTag.of("en"), LanguageTag.of("ja"));

    @Test
    public void confidentMessageLanguageCanDifferFromClientLocaleAndChangesPerMessage() {
        assertEquals("en", SourceLanguageSelection.resolve(null, "hello there", "ja_jp",
                ENGLISH_AND_JAPANESE));
        assertEquals("ja", SourceLanguageSelection.resolve(null, "こんにちは", "en_us",
                ENGLISH_AND_JAPANESE));
    }

    @Test
    public void explicitOneMessageLanguageWinsOverDetection() {
        assertEquals("en", SourceLanguageSelection.resolve("en", "こんにちは", "ja_jp",
                ENGLISH_AND_JAPANESE));
    }

    @Test
    public void ambiguousOrDisallowedDetectionFallsBackToLocale() {
        assertEquals("ja_jp", SourceLanguageSelection.resolve(null, "12345", "ja_jp",
                ENGLISH_AND_JAPANESE));
        assertEquals("fr_fr", SourceLanguageSelection.resolve(null, "hello there", "fr_fr",
                List.of(LanguageTag.of("ja"))));
    }

    @Test
    public void detectionDoesNotInventFallbackWhenLocaleIsMissing() {
        assertEquals("", SourceLanguageSelection.resolve(null, "...", null,
                ENGLISH_AND_JAPANESE));
    }
}
