package com.github.ucchyocean.lunachat.core.translation;

import java.util.Objects;

/** Identifies the provider configuration and prompt version for cache isolation. */
public record TranslationProfile(String provider, String model, String promptVersion, String cacheNamespace) {
    public TranslationProfile {
        provider = requireText(provider, "provider");
        model = Objects.requireNonNullElse(model, "").strip();
        promptVersion = requireText(promptVersion, "promptVersion");
        cacheNamespace = Objects.requireNonNullElse(cacheNamespace, "").strip();
    }

    /** Source-compatible constructor for provider profiles without an endpoint namespace. */
    public TranslationProfile(String provider, String model, String promptVersion) {
        this(provider, model, promptVersion, "");
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        String stripped = value.strip();
        if (stripped.isEmpty()) throw new IllegalArgumentException(name + " must not be blank");
        return stripped;
    }
}
