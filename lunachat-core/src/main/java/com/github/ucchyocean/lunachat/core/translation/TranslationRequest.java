package com.github.ucchyocean.lunachat.core.translation;

import java.util.Objects;

public record TranslationRequest(String text, LanguageTag sourceLanguage, LanguageTag targetLanguage,
        TranslationProfile profile) {
    public TranslationRequest {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(sourceLanguage, "sourceLanguage");
        Objects.requireNonNull(targetLanguage, "targetLanguage");
        Objects.requireNonNull(profile, "profile");
    }
}
