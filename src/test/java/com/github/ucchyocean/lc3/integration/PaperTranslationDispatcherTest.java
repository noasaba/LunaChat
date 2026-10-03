package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class PaperTranslationDispatcherTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void doesNotCallProviderWhenThereAreNoRecipients() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  maximum-message-length: 512\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        AtomicInteger providerCalls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        });
                PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                        new TranslationProfile("test", "model", "test"), TranslationPhraseBook.empty())) {
            assertTrue(dispatcher.dispatchNormal("ja", "hello", List.of(), null,
                    "Alice", false, null, null));
        }
        assertEquals("an empty recipient set must never spend provider tokens", 0, providerCalls.get());
    }

    @Test
    public void doesNotCallProviderForAConfiguredCommonPhrase() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  maximum-message-length: 512\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationPhraseBook phrases = TranslationPhraseBook.of(List.of(new TranslationPhraseBook.Entry(
                LanguageTag.of("en"), "hi", LanguageTag.of("ja"), "こんにちは")));
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        });
                PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                        new TranslationProfile("test", "model", "test"), phrases)) {
            assertEquals("こんにちは", dispatcher.translate("hi", LanguageTag.of("en"), LanguageTag.of("ja"))
                    .join().text());
        }
        assertEquals(0, providerCalls.get());
    }

    @Test
    public void externalApiTranslationUsesTheSameRateLimitAndSkipsUrlOnlyMessages() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  maximum-message-length: 512\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationService.Config limited = new TranslationService.Config(32, 128,
                java.time.Duration.ofMinutes(5), java.time.Duration.ofSeconds(1),
                1, 8, 1, 1, 5, java.time.Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        }, limited);
                PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                        new TranslationProfile("test", "model", "test"), TranslationPhraseBook.empty())) {
            TranslationResult linkOnly = dispatcher.translate("https://example.test/a?x=1",
                    LanguageTag.of("en"), LanguageTag.of("ja")).join();
            assertEquals("https://example.test/a?x=1", linkOnly.text());
            assertEquals(TranslationResult.Status.SKIPPED_NO_TRANSLATABLE_TEXT, linkOnly.status());

            assertEquals("translated", dispatcher.translate("Discord hello", LanguageTag.of("en"),
                    LanguageTag.of("ja")).join().text());
            TranslationResult rateLimited = dispatcher.translate("Discord another", LanguageTag.of("en"),
                    LanguageTag.of("ja")).join();
            assertEquals("Discord another", rateLimited.text());
            assertEquals(TranslationResult.Status.FALLBACK_RATE_LIMITED, rateLimited.status());
            assertEquals(1, providerCalls.get());
        }
    }

    @Test
    public void parsesPerPaperTranslationCacheAndRateLimits() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  cache:\n    maximum-text-length: 47\n"
                        + "  rate-limit:\n    requests-per-minute: 9\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        assertEquals(47, config.getTranslationCacheMaximumTextLength());
        assertEquals(9, config.getTranslationRequestsPerMinute());
    }

    @Test
    public void defaultsGeminiToTheCurrentFlashLiteModel() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  providers:\n    gemini:\n      api-key-env: GEMINI_API_KEY\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        assertEquals("gemini-3.5-flash-lite", config.getTranslationGeminiModel());
    }

    @Test
    public void migratesRetiredGeminiTwoModelFromExistingConfig() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  providers:\n    gemini:\n      model: gemini-2.0-flash\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        assertEquals("gemini-3.5-flash-lite", config.getTranslationGeminiModel());
    }

    @Test
    public void appendsOriginalOnlyWhenTranslationSucceeded() {
        assertEquals("こんにちは(hello)", PaperTranslationDispatcher.translatedDisplay(
                TranslationResult.translated("こんにちは"), "hello"));
        assertEquals("hello", PaperTranslationDispatcher.translatedDisplay(
                TranslationResult.original("hello", TranslationResult.Status.FALLBACK_RATE_LIMITED), "hello"));
        assertEquals("hello", PaperTranslationDispatcher.translatedDisplay(
                TranslationResult.translated("hello"), "hello"));
    }

    @Test
    public void selectedLanguageOverrideSupportsBcp47AndUnsetUsesClientLocale() {
        assertEquals(LanguageTag.of("zh-Hant"), PaperTranslationDispatcher.selectedLanguage(
                java.util.Optional.of(LanguageTag.of("zh-Hant")), "en_us"));
        assertEquals(LanguageTag.of("ja"), PaperTranslationDispatcher.selectedLanguage(
                java.util.Optional.empty(), "ja_jp"));
        assertEquals(LanguageTag.of("fr-FR"), PaperTranslationDispatcher.selectedLanguage(
                java.util.Optional.empty(), "fr_fr"));
        assertEquals(LanguageTag.of("zh-Hant"), PaperTranslationDispatcher.sourceLanguage("zh-Hant"));
        assertTrue(PaperTranslationDispatcher.sameLanguage(LanguageTag.of("fr-FR"), LanguageTag.of("fr-CA")));
        assertFalse(PaperTranslationDispatcher.sameLanguage(LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant")));
    }
}
