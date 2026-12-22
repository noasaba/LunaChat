package com.github.ucchyocean.lunachat.core.translation;

import java.util.Objects;

public record TranslationResult(String text, Status status) {
    public enum Status {
        TRANSLATED,
        SAME_LANGUAGE,
        SKIPPED_NO_TRANSLATABLE_TEXT,
        FALLBACK_TIMEOUT,
        FALLBACK_PROVIDER_ERROR,
        FALLBACK_RATE_LIMITED,
        FALLBACK_CIRCUIT_OPEN,
        FALLBACK_OVERLOADED,
        FALLBACK_CLOSED,
        FALLBACK_CACHE_UNAVAILABLE
    }

    public TranslationResult {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(status, "status");
    }

    public static TranslationResult translated(String text) {
        return new TranslationResult(text, Status.TRANSLATED);
    }

    public static TranslationResult original(String text, Status reason) {
        if (reason == Status.TRANSLATED || reason == Status.SAME_LANGUAGE) {
            throw new IllegalArgumentException("fallback reason required");
        }
        return new TranslationResult(text, reason);
    }
}
