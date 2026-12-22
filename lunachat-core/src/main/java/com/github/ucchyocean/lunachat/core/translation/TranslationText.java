package com.github.ucchyocean.lunachat.core.translation;

import java.util.Objects;
import java.util.regex.Pattern;

/** Shared handling for message fragments that must never be translated. */
public final class TranslationText {
    private static final Pattern PROTECTED = Pattern.compile(
            "(?i)(?:§x(?:§[0-9a-f]){6}|&x(?:&[0-9a-f]){6}|§[0-9a-fk-or]|&[0-9a-fk-or]"
                    + "|&#[0-9a-f]{6}|#[0-9a-f]{3}(?:[0-9a-f]{3})?"
                    + "|(?:https?://|ftp://|www\\.)[^\\s<>]+"
                    + "|(?:[A-Za-z0-9-]+\\.)+[A-Za-z]{2,}(?::[0-9]{1,5})?(?:[/?#][^\\s<>]*)?)"
                    + "|(?m)(?<!\\S)/[A-Za-z][A-Za-z0-9_-]*(?:[ \\t]+[A-Za-z0-9_.:-]+)*"
                    + "|(?<![\\w])(?:[A-Za-z0-9_.-]+:)+[A-Za-z0-9_./-]+(?![\\w])");

    private TranslationText() {}

    /** Pattern used by providers to replace links, commands, identifiers, and formatting tokens. */
    public static Pattern protectedPattern() {
        return PROTECTED;
    }

    /**
     * Returns false for messages made only of protected literals, whitespace,
     * punctuation, numbers, or symbols, so those messages never incur a provider call.
     */
    public static boolean hasTranslatableText(String text) {
        Objects.requireNonNull(text, "text");
        String remaining = PROTECTED.matcher(text).replaceAll("");
        return remaining.codePoints().anyMatch(Character::isLetter);
    }
}
