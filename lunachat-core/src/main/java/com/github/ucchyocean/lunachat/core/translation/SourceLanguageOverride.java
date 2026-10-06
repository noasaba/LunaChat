package com.github.ucchyocean.lunachat.core.translation;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Parses an optional one-message source-language prefix such as {@code !en hello}. */
public final class SourceLanguageOverride {
    public record ParsedMessage(LanguageTag sourceLanguage, String text) {}

    private static final List<LanguageTag> LEGACY_SUPPORTED_LANGUAGES = List.of(
            LanguageTag.of("en"), LanguageTag.of("ja"), LanguageTag.of("ko"),
            LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant"));

    private SourceLanguageOverride() {}

    /**
     * Parses the historically supported language prefixes. Runtime chat paths should use the
     * overload that supplies their configured allow-list, so unconfigured text such as {@code !tp}
     * is never consumed as a translation directive.
     */
    public static Optional<ParsedMessage> parse(String message) {
        return parse(message, LEGACY_SUPPORTED_LANGUAGES);
    }

    /**
     * Parses a one-message source-language override only when its valid BCP-47 tag is permitted.
     * The prefix must be the first token, followed by whitespace and a non-empty body. The body is
     * returned intact apart from the separator whitespace, so text beginning with {@code !} is not
     * interpreted recursively.
     */
    public static Optional<ParsedMessage> parse(String message, Collection<LanguageTag> allowedLanguages) {
        if (message == null || message.length() < 4 || message.charAt(0) != '!'
                || allowedLanguages == null || allowedLanguages.isEmpty()) return Optional.empty();
        int separator = 1;
        while (separator < message.length() && !Character.isWhitespace(message.charAt(separator))) separator++;
        if (separator == message.length()) return Optional.empty();

        String rawTag = message.substring(1, separator);
        // Locale-style underscores are accepted by some Minecraft APIs but are not BCP-47 syntax.
        if (rawTag.indexOf('_') >= 0) return Optional.empty();
        LanguageTag language = LanguageTag.parse(rawTag).orElse(null);
        if (!isAllowed(language, allowedLanguages)) {
            language = LanguageTag.fromMinecraftLocale(rawTag).orElse(language);
        }
        if (!isAllowed(language, allowedLanguages)) return Optional.empty();

        int textStart = separator;
        while (textStart < message.length() && Character.isWhitespace(message.charAt(textStart))) textStart++;
        if (textStart == message.length()) return Optional.empty();
        return Optional.of(new ParsedMessage(language, message.substring(textStart)));
    }

    private static boolean sameLanguage(LanguageTag first, LanguageTag second) {
        if (second == null) return false;
        Locale requested = Locale.forLanguageTag(first.value());
        Locale allowed = Locale.forLanguageTag(second.value());
        if (!requested.getLanguage().equalsIgnoreCase(allowed.getLanguage())) return false;
        if (allowed.getScript().isEmpty() && allowed.getCountry().isEmpty()) return true;
        return requested.toLanguageTag().equalsIgnoreCase(allowed.toLanguageTag());
    }

    private static boolean isAllowed(LanguageTag language, Collection<LanguageTag> allowedLanguages) {
        return language != null && allowedLanguages.stream()
                .anyMatch(allowed -> sameLanguage(language, allowed));
    }

    /** Uses a one-message explicit source before the sender's saved/client language. */
    public static String preferExplicitSource(String explicitSource, String fallbackSource) {
        return explicitSource == null || explicitSource.isBlank() ? fallbackSource : explicitSource;
    }
}
