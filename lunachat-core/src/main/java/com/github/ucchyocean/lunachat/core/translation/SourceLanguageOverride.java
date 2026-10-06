package com.github.ucchyocean.lunachat.core.translation;

import java.util.Optional;

/** Parses an optional one-message source-language prefix such as {@code !en hello}. */
public final class SourceLanguageOverride {
    public record ParsedMessage(LanguageTag sourceLanguage, String text) {}

    private SourceLanguageOverride() {}

    public static Optional<ParsedMessage> parse(String message) {
        if (message == null || message.length() < 4 || message.charAt(0) != '!') return Optional.empty();
        int separator = 1;
        while (separator < message.length() && !Character.isWhitespace(message.charAt(separator))) separator++;
        if (separator == message.length()) return Optional.empty();

        LanguageTag language = LanguageTag.fromMinecraftLocale(message.substring(1, separator)).orElse(null);
        if (language == null) return Optional.empty();

        int textStart = separator;
        while (textStart < message.length() && Character.isWhitespace(message.charAt(textStart))) textStart++;
        if (textStart == message.length()) return Optional.empty();
        return Optional.of(new ParsedMessage(language, message.substring(textStart)));
    }

    /** Uses a one-message explicit source before the sender's saved/client language. */
    public static String preferExplicitSource(String explicitSource, String fallbackSource) {
        return explicitSource == null || explicitSource.isBlank() ? fallbackSource : explicitSource;
    }
}
