package com.github.ucchyocean.lunachat.core.translation;

import java.text.Normalizer;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.List;

/** Exact, administrator-authored translations that take precedence over provider calls. */
public final class TranslationPhraseBook {
    public record Entry(LanguageTag source, String text, LanguageTag target, String translation) {
        public Entry {
            Objects.requireNonNull(source, "source");
            Objects.requireNonNull(target, "target");
            text = normalize(Objects.requireNonNull(text, "text"));
            translation = normalize(Objects.requireNonNull(translation, "translation"));
            if (text.isEmpty() || translation.isEmpty()) {
                throw new IllegalArgumentException("phrase text and translation must not be blank");
            }
        }
    }

    private record Key(String text, LanguageTag source, LanguageTag target) {}

    private static final TranslationPhraseBook EMPTY = new TranslationPhraseBook(Map.of());
    private final Map<Key, Entry> phrases;

    private TranslationPhraseBook(Map<Key, Entry> phrases) {
        this.phrases = Map.copyOf(phrases);
    }

    public static TranslationPhraseBook empty() {
        return EMPTY;
    }

    public static TranslationPhraseBook of(Collection<Entry> entries) {
        Objects.requireNonNull(entries, "entries");
        if (entries.isEmpty()) return EMPTY;
        Map<Key, Entry> phrases = new LinkedHashMap<>();
        for (Entry entry : entries) {
            Objects.requireNonNull(entry, "entry");
            phrases.put(new Key(entry.text(), entry.source(), entry.target()), entry);
        }
        return new TranslationPhraseBook(phrases);
    }

    public String find(String text, LanguageTag source, LanguageTag target) {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        Entry entry = phrases.get(new Key(normalize(text), source, target));
        return entry == null ? null : entry.translation();
    }

    public boolean isEmpty() {
        return phrases.isEmpty();
    }

    public List<Entry> entries() {
        return List.copyOf(phrases.values());
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text.replace("\r\n", "\n").replace('\r', '\n').strip(),
                Normalizer.Form.NFC);
    }
}
