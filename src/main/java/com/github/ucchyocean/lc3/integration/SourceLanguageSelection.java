package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.api.SourceLanguageDetector;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;

import java.util.Collection;
import java.util.Locale;

/** Resolves one message's source without changing the player's saved language preference. */
public final class SourceLanguageSelection {
    private SourceLanguageSelection() { }

    /**
     * An explicit one-message override wins. Otherwise, a confident local text
     * detection wins when allowed; ambiguous or disallowed text falls back to
     * the player's configured/client locale.
     */
    public static String resolve(String explicitSource, String text, String fallbackSource,
            Collection<LanguageTag> allowedLanguages) {
        if (explicitSource != null && !explicitSource.isBlank()) return explicitSource;

        String detected = SourceLanguageDetector.detect(text).orElse(null);
        if (detected != null && isAllowed(detected, allowedLanguages)) return detected;
        return fallbackSource == null ? "" : fallbackSource;
    }

    private static boolean isAllowed(String detected, Collection<LanguageTag> allowedLanguages) {
        if (allowedLanguages == null || allowedLanguages.isEmpty()) return false;
        Locale detectedLocale = Locale.forLanguageTag(detected);
        return allowedLanguages.stream().anyMatch(allowed -> {
            Locale allowedLocale = Locale.forLanguageTag(allowed.value());
            return detectedLocale.getLanguage().equalsIgnoreCase(allowedLocale.getLanguage())
                    && (detectedLocale.getScript().isEmpty() || allowedLocale.getScript().isEmpty()
                            || detectedLocale.getScript().equalsIgnoreCase(allowedLocale.getScript()));
        });
    }
}
