package com.github.ucchyocean.lunachat.api;

import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Accepted-message metadata for integrations that need language-aware output.
 * Translations are keyed by their BCP-47 target-language tag.
 */
public record AcceptedMessageContext(AcceptedMessage message, String sourceLanguage,
        Map<String, String> translations) {
    private static final Pattern LANGUAGE_TAG =
            Pattern.compile("(?i)[a-z]{2,8}(?:-[a-z0-9]{1,8})*");
    private static final int MAX_TRANSLATIONS = 8;

    public AcceptedMessageContext {
        Objects.requireNonNull(message, "message");
        sourceLanguage = normalizeLanguage(sourceLanguage, true);
        Objects.requireNonNull(translations, "translations");
        if (translations.size() > MAX_TRANSLATIONS) {
            throw new IllegalArgumentException("too many translated variants");
        }
        TreeMap<String, String> normalized = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        translations.forEach((language, text) -> {
            String target = normalizeLanguage(language, false);
            String content = ApiConstraints.content(text);
            if (normalized.putIfAbsent(target, content) != null) {
                throw new IllegalArgumentException("duplicate translation target language");
            }
        });
        translations = Collections.unmodifiableMap(normalized);
    }

    public AcceptedMessageContext(AcceptedMessage message, String sourceLanguage) {
        this(message, sourceLanguage, Map.of());
    }

    public Optional<String> translationFor(String targetLanguage) {
        String target = normalizeLanguage(targetLanguage, true);
        if (target.isEmpty()) return Optional.empty();
        return translations.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(target))
                .map(Map.Entry::getValue)
                .findFirst();
    }

    private static String normalizeLanguage(String value, boolean allowBlank) {
        if (value == null || value.isBlank()) {
            if (allowBlank) return "";
            throw new IllegalArgumentException("translation language is blank");
        }
        // Bukkit and some client-locale sources use the legacy underscore form
        // (for example ja_jp); normalize it to the canonical BCP-47 spelling.
        String normalized = value.strip().replace('_', '-');
        if (normalized.length() > 35 || !LANGUAGE_TAG.matcher(normalized).matches()) {
            throw new IllegalArgumentException("invalid BCP-47 language tag");
        }
        try {
            Locale locale = new Locale.Builder().setLanguageTag(normalized).build();
            String canonical = locale.toLanguageTag();
            if (locale.getLanguage().isEmpty() || canonical.equalsIgnoreCase("und")) {
                throw new IllegalArgumentException("invalid BCP-47 language tag");
            }
            return canonical;
        } catch (java.util.IllformedLocaleException invalid) {
            throw new IllegalArgumentException("invalid BCP-47 language tag", invalid);
        }
    }
}
