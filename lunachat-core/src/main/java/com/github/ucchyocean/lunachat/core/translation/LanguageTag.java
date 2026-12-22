package com.github.ucchyocean.lunachat.core.translation;

import java.util.Collection;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/** A validated, canonical BCP-47 language tag used by the translation core. */
public record LanguageTag(String value) {
    public LanguageTag {
        value = canonicalize(Objects.requireNonNull(value, "value"));
        if (value.isBlank() || value.equalsIgnoreCase("und")) {
            throw new IllegalArgumentException("language tag must identify a language");
        }
        Locale locale = Locale.forLanguageTag(value);
        if (locale.getLanguage().isEmpty() || locale.toLanguageTag().equals("und")) {
            throw new IllegalArgumentException("invalid language tag: " + value);
        }
    }

    public static LanguageTag of(String value) {
        return new LanguageTag(value);
    }

    public static Optional<LanguageTag> parse(String value) {
        if (value == null || value.isBlank()) return Optional.empty();
        try {
            return Optional.of(of(value));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    /**
     * Resolves a user/client language tag to the canonical entry in an allow-list.
     * A region is not treated as a different language, but explicit, conflicting
     * scripts (for example {@code zh-Hans} and {@code zh-Hant}) remain distinct.
     */
    public static Optional<LanguageTag> matchAllowed(LanguageTag requested,
            Collection<LanguageTag> allowedLanguages) {
        if (requested == null || allowedLanguages == null || allowedLanguages.isEmpty()) {
            return Optional.empty();
        }
        Optional<LanguageTag> exact = allowedLanguages.stream()
                .filter(Objects::nonNull)
                .filter(requested::equals)
                .findFirst();
        if (exact.isPresent()) return exact;
        if (hasAmbiguousScript(requested, allowedLanguages)) return Optional.empty();
        return allowedLanguages.stream()
                .filter(Objects::nonNull)
                .filter(allowed -> sameLanguage(requested, allowed))
                .findFirst();
    }

    /** Languages match by primary language and compatible scripts; regions may differ. */
    public static boolean sameLanguage(LanguageTag first, LanguageTag second) {
        if (first == null || second == null) return false;
        Locale a = Locale.forLanguageTag(first.value());
        Locale b = Locale.forLanguageTag(second.value());
        return a.getLanguage().equalsIgnoreCase(b.getLanguage())
                && (a.getScript().isEmpty() || b.getScript().isEmpty()
                        || a.getScript().equalsIgnoreCase(b.getScript()));
    }

    private static boolean hasAmbiguousScript(LanguageTag requested, Collection<LanguageTag> allowedLanguages) {
        Locale requestedLocale = Locale.forLanguageTag(requested.value());
        if (!requestedLocale.getScript().isEmpty()) return false;
        return allowedLanguages.stream()
                .filter(Objects::nonNull)
                .filter(allowed -> Locale.forLanguageTag(allowed.value()).getLanguage()
                        .equalsIgnoreCase(requestedLocale.getLanguage()))
                .map(allowed -> Locale.forLanguageTag(allowed.value()).getScript())
                .filter(script -> !script.isEmpty())
                .distinct()
                .limit(2)
                .count() > 1;
    }

    /** Maps Minecraft's underscore locale IDs to supported translation languages. */
    public static Optional<LanguageTag> fromMinecraftLocale(String minecraftLocale) {
        if (minecraftLocale == null) return Optional.empty();
        return switch (minecraftLocale.strip().toLowerCase(Locale.ROOT).replace('-', '_')) {
            case "ja_jp", "ja" -> Optional.of(of("ja"));
            case "en_us", "en_gb", "en" -> Optional.of(of("en"));
            case "ko_kr", "ko" -> Optional.of(of("ko"));
            case "zh_cn", "zh_sg" -> Optional.of(of("zh-Hans"));
            case "zh_tw", "zh_hk" -> Optional.of(of("zh-Hant"));
            default -> Optional.empty();
        };
    }

    private static String canonicalize(String input) {
        String trimmed = input.strip().replace('_', '-');
        try {
            Locale locale = new Locale.Builder().setLanguageTag(trimmed).build();
            String canonical = locale.toLanguageTag();
            if (canonical.equals("und") || locale.getLanguage().isEmpty()) {
                throw new IllegalArgumentException("invalid language tag: " + input);
            }
            return canonical;
        } catch (java.util.IllformedLocaleException invalid) {
            throw new IllegalArgumentException("invalid language tag: " + input, invalid);
        }
    }
}
