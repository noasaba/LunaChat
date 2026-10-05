package com.github.ucchyocean.lunachat.api;

import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A small, deterministic source-language recognizer for common English and
 * Japanese chat messages. It performs no network or provider calls.
 * <p>
 * This is intentionally conservative: unsupported, ambiguous, or non-prose
 * input returns {@link Optional#empty()} so callers can preserve the original
 * message instead of guessing and potentially translating it incorrectly.
 * The result is a BCP-47 language tag ({@code en} or {@code ja}).
 */
public final class SourceLanguageDetector {
    private static final Pattern URL = Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+");
    private static final Pattern WORD = Pattern.compile("[\\p{L}]+(?:['’][\\p{L}]+)?");
    private static final Set<String> SHORT_ENGLISH = Set.of(
            "hi", "hey", "hello", "test", "ok", "okay", "thanks", "thx", "welcome",
            "yes", "nope", "goodbye", "bye", "sorry", "please", "help", "gg", "lol",
            "yep", "yeah", "yup", "nice", "cool", "great", "awesome", "testing");
    private static final Set<String> SHORT_ENGLISH_PHRASES = Set.of(
            "let's go", "lets go", "got it", "all good", "no worries", "sounds good",
            "i think so", "what's up", "whats up");
    private static final Set<String> ENGLISH_SIGNALS = Set.of(
            "a", "an", "the", "and", "but", "or", "if", "because", "as", "at", "by",
            "for", "from", "in", "into", "of", "on", "to", "with", "without", "it",
            "this", "that", "these", "those", "i", "you", "he", "she", "we", "they",
            "me", "my", "your", "his", "her", "our", "their", "is", "am", "are", "was",
            "were", "be", "been", "being", "do", "does", "did", "can", "could", "will",
            "would", "should", "have", "has", "had", "not", "never", "please", "hello",
            "thanks", "thank", "good", "morning", "night", "today", "tomorrow", "help",
            "where", "what", "when", "who", "why", "how", "server", "minecraft",
            // Common informal chat spellings and everyday content words. These
            // help distinguish conversational English from unsupported Latin-
            // script languages without making an API call for language detection.
            "u", "ur", "im", "ive", "youre", "theyre", "dont", "cant", "wont", "didnt",
            "isnt", "arent", "wanna", "gonna", "gotta", "take", "picture", "pictures",
            "pic", "pics", "photo", "photos", "love", "like", "want", "need", "look",
            "cool", "nice", "great", "cute", "play", "playing", "game", "games");

    private SourceLanguageDetector() { }

    /**
     * Detects common English or Japanese text without making a provider/API
     * request. URLs and non-letter characters do not contribute to the result.
     *
     * @param text input text, or {@code null}
     * @return {@code "en"}, {@code "ja"}, or empty when the input is
     *         unsupported, too short, or ambiguous
     */
    public static Optional<String> detect(String text) {
        if (text == null || text.isBlank()) return Optional.empty();

        String prose = URL.matcher(text).replaceAll(" ").toLowerCase(Locale.ROOT);
        String normalizedProse = prose.replace('’', '\'')
                .replaceAll("[^\\p{L}\\p{M}' ]+", " ")
                .replaceAll("\\s+", " ").strip();
        if (SHORT_ENGLISH_PHRASES.contains(normalizedProse)) return Optional.of("en");
        int latin = 0;
        int kana = 0;
        int han = 0;
        int otherLetters = 0;
        for (int offset = 0; offset < prose.length();) {
            int codePoint = prose.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (!Character.isLetter(codePoint)) continue;
            switch (Character.UnicodeScript.of(codePoint)) {
                case LATIN -> latin++;
                case HIRAGANA, KATAKANA -> kana++;
                case HAN -> han++;
                default -> otherLetters++;
            }
        }

        int totalLetters = latin + kana + han + otherLetters;
        if (totalLetters == 0 || otherLetters > 0) return Optional.empty();

        int japaneseLetters = kana + han;
        if (kana > 0 && japaneseLetters * 5 >= totalLetters * 2) {
            return Optional.of("ja");
        }
        // Han-dominant text may be Japanese or Chinese, so do not guess.
        if (japaneseLetters * 5 >= totalLetters * 2 || otherLetters > 0 || latin == 0) {
            return Optional.empty();
        }

        Set<String> words = new HashSet<>();
        var matcher = WORD.matcher(prose);
        while (matcher.find()) words.add(matcher.group());
        if (words.size() == 1 && SHORT_ENGLISH.contains(words.iterator().next())) {
            return Optional.of("en");
        }

        long signals = words.stream()
                .filter(word -> ENGLISH_SIGNALS.contains(word) || SHORT_ENGLISH.contains(word))
                .count();
        if (words.size() >= 2 && (signals >= 2 || (signals >= 1 && words.size() <= 4))) {
            return Optional.of("en");
        }
        return Optional.empty();
    }
}
