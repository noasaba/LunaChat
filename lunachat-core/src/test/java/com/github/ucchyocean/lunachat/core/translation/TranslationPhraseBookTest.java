package com.github.ucchyocean.lunachat.core.translation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TranslationPhraseBookTest {
    @Test
    void exactPhraseMatchesNormalizedTextAndLanguagePair() {
        TranslationPhraseBook book = TranslationPhraseBook.of(List.of(
                new TranslationPhraseBook.Entry(LanguageTag.of("en"), " hi ", LanguageTag.of("ja"), "こんにちは")));

        assertEquals("こんにちは", book.find("hi\r\n", LanguageTag.of("en"), LanguageTag.of("ja")));
        assertNull(book.find("Hi", LanguageTag.of("en"), LanguageTag.of("ja")));
        assertNull(book.find("hi", LanguageTag.of("en"), LanguageTag.of("ko")));
        assertNull(book.find("hi", LanguageTag.of("ja"), LanguageTag.of("en")));
    }

    @Test
    void rejectsBlankEntriesAndReportsEmptyBook() {
        assertTrue(TranslationPhraseBook.empty().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new TranslationPhraseBook.Entry(
                LanguageTag.of("en"), " ", LanguageTag.of("ja"), "こんにちは"));
        assertThrows(IllegalArgumentException.class, () -> new TranslationPhraseBook.Entry(
                LanguageTag.of("en"), "hi", LanguageTag.of("ja"), " "));
    }
}
