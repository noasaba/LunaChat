package com.github.ucchyocean.lunachat.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SourceLanguageDetectorTest {
    @Test void detectsJapaneseFromKanaAndMixedKanji() {
        assertEquals("ja", SourceLanguageDetector.detect("こんにちは、世界！").orElseThrow());
        assertEquals("ja", SourceLanguageDetector.detect("今日はMinecraftで遊びます").orElseThrow());
    }

    @Test void detectsEnglishFromShortChatAndSentenceSignals() {
        assertEquals("en", SourceLanguageDetector.detect("hello!").orElseThrow());
        assertEquals("en", SourceLanguageDetector.detect("hi there").orElseThrow());
        assertEquals("en", SourceLanguageDetector.detect("I am playing on the server").orElseThrow());
    }

    @Test void detectsInformalEnglishWithoutCallingAProvider() {
        assertEquals("en", SourceLanguageDetector.detect("i wanna take ur pictures").orElseThrow());
        assertEquals("en", SourceLanguageDetector.detect("u look cute").orElseThrow());
        assertEquals("en", SourceLanguageDetector.detect("let's go!").orElseThrow());
        assertEquals("en", SourceLanguageDetector.detect("yup").orElseThrow());
    }

    @Test void ignoresUrlsAndAbstainsOnUnsupportedOrAmbiguousText() {
        assertTrue(SourceLanguageDetector.detect("https://example.com/hello").isEmpty());
        assertTrue(SourceLanguageDetector.detect("東京").isEmpty());
        assertTrue(SourceLanguageDetector.detect("hola amigo").isEmpty());
        assertTrue(SourceLanguageDetector.detect("🙂").isEmpty());
        assertTrue(SourceLanguageDetector.detect("").isEmpty());
        assertTrue(SourceLanguageDetector.detect(null).isEmpty());
    }

    @Test void detectsTheDominantLanguageInMixedScriptText() {
        assertEquals("ja", SourceLanguageDetector.detect("hello こんにちは 世界").orElseThrow());
        assertEquals("en", SourceLanguageDetector.detect("hello world 日本語").orElseThrow());
    }
}
