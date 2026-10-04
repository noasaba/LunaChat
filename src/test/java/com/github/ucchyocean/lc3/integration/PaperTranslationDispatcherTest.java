package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lc3.util.ClickableFormat;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationCache;
import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import com.github.ucchyocean.lunachat.integration.translation.provider.GeminiTranslationProvider;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.chat.BaseComponent;

import java.nio.file.Files;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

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
        }
        assertEquals(1, providerCalls.get());
    }

    @Test
    public void reportsProviderFallbackWithoutLoggingChatOrCredentialsAndRateLimitsWarnings() {
        Logger logger = Logger.getLogger("LunaChatTranslationTest-" + java.util.UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        List<LogRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);

        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new IllegalStateException("API_KEY_SENTINEL PRIVATE_CHAT_SENTINEL"));
        }); PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(null, service,
                new TranslationProfile("gemini", "gemini-test-model", "test"),
                TranslationPhraseBook.empty(), PlayerTranslationPreferences.inMemory(), logger)) {
            TranslationResult first = dispatcher.translate("PRIVATE_CHAT_SENTINEL", LanguageTag.of("en"),
                    LanguageTag.of("ja")).join();
            TranslationResult second = dispatcher.translate("PRIVATE_CHAT_SENTINEL-2", LanguageTag.of("en"),
                    LanguageTag.of("ja")).join();

            assertEquals(TranslationResult.Status.FALLBACK_PROVIDER_ERROR, first.status());
            assertEquals(TranslationResult.Status.FALLBACK_PROVIDER_ERROR, second.status());
            assertEquals(2, calls.get());
            assertEquals("one warning per failure type per minute", 1, records.size());
            String warning = records.get(0).getMessage();
            assertEquals(Level.WARNING, records.get(0).getLevel());
            assertTrue(warning.contains("provider=gemini"));
            assertTrue(warning.contains("model=gemini-test-model"));
            assertTrue(warning.contains("status=FALLBACK_PROVIDER_ERROR"));
            assertFalse(warning.contains("API_KEY_SENTINEL"));
            assertFalse(warning.contains("PRIVATE_CHAT_SENTINEL"));
        } finally {
            logger.removeHandler(handler);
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
    public void permanentCacheRetentionDisablesCapacityEviction() throws Exception {
        java.io.File permanentDirectory = temporary.newFolder("permanent-cache");
        Files.writeString(permanentDirectory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  cache:\n    enabled: true\n"
                        + "    maximum-size: 2\n    expire-after-days: -1\nngword: []\n");
        LunaChatConfig permanent = new LunaChatConfig(permanentDirectory, null);
        var permanentSizes = PaperTranslationDispatcher.translationCacheCapacities(permanent);
        assertEquals(Integer.MAX_VALUE, permanentSizes.inMemoryMaximumSize());
        assertEquals(0, permanentSizes.persistentMaximumSize());

        java.io.File finiteDirectory = temporary.newFolder("finite-cache");
        Files.writeString(finiteDirectory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  cache:\n    enabled: true\n"
                        + "    maximum-size: 2\n    expire-after-days: 30\nngword: []\n");
        LunaChatConfig finite = new LunaChatConfig(finiteDirectory, null);
        var finiteSizes = PaperTranslationDispatcher.translationCacheCapacities(finite);
        assertEquals(2, finiteSizes.inMemoryMaximumSize());
        assertEquals(2, finiteSizes.persistentMaximumSize());
    }

    @Test
    public void defaultsGeminiToTheCurrentFlashLiteModel() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  providers:\n    gemini:\n      api-key-env: GEMINI_API_KEY\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        assertEquals("gemini-3.5-flash-lite", config.getTranslationGeminiModel());
    }

    @Test
    public void geminiPromptChangeDoesNotReuseOldCachedJsonWrappers() {
        assertEquals("lunachat-gemini-translation-v2",
                PaperTranslationDispatcher.translationPromptVersion("gemini"));
        assertEquals("lunachat-translation-v1",
                PaperTranslationDispatcher.translationPromptVersion("openai"));
    }

    @Test
    public void geminiStructuredWrapperDoesNotEscapeToChatOrReuseStaleCache() throws Exception {
        HttpServer mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger providerRequests = new AtomicInteger();
        AtomicReference<String> responseMimeType = new AtomicReference<>();
        mock.createContext("/", exchange -> {
            providerRequests.incrementAndGet();
            JsonObject requestBody = new com.google.gson.JsonParser()
                    .parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                    .getAsJsonObject();
            responseMimeType.set(requestBody.getAsJsonObject("generationConfig")
                    .get("responseMimeType").getAsString());

            JsonObject responsePart = new JsonObject();
            responsePart.addProperty("text", "{\"translated_text\":\"こんにちは\"}");
            JsonArray parts = new JsonArray();
            parts.add(responsePart);
            JsonObject content = new JsonObject();
            content.add("parts", parts);
            JsonObject candidate = new JsonObject();
            candidate.add("content", content);
            candidate.addProperty("finishReason", "STOP");
            JsonArray candidates = new JsonArray();
            candidates.add(candidate);
            JsonObject response = new JsonObject();
            response.add("candidates", candidates);
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        mock.start();

        String model = "gemini-3.5-flash-lite";
        TranslationProfile profile = new TranslationProfile("gemini", model,
                PaperTranslationDispatcher.translationPromptVersion("gemini"));
        ConcurrentHashMap<TranslationCache.Key, TranslationCache.Entry> cacheEntries = new ConcurrentHashMap<>();
        TranslationCache cache = new TranslationCache() {
            @Override public Entry get(Key key) { return cacheEntries.get(key); }
            @Override public void put(Key key, String translatedText, long storedAtMillis) {
                cacheEntries.put(key, new Entry(translatedText, storedAtMillis));
            }
            @Override public void remove(Key key) { cacheEntries.remove(key); }
        };
        cache.put(new TranslationCache.Key("hello", "en", "ja", "gemini", model,
                "lunachat-translation-v1"), "{\"translated_text\":\"STALE CACHE WRAPPER\"}",
                System.currentTimeMillis());
        TranslationService.Config serviceConfig = new TranslationService.Config(8, 128, Duration.ofHours(1),
                Duration.ofSeconds(2), 1, 8, 1, 0, 3, Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(new GeminiTranslationProvider(
                HttpClient.newHttpClient(), URI.create("http://127.0.0.1:" + mock.getAddress().getPort()),
                "test-only-key", model, Duration.ofSeconds(2)), serviceConfig, cache);
                PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(null, service, profile,
                        TranslationPhraseBook.empty())) {
            TranslationResult result = dispatcher.translate("hello", LanguageTag.of("en"), LanguageTag.of("ja"))
                    .join();
            assertEquals("こんにちは§7(hello)§r", PaperTranslationDispatcher.translatedDisplay(result, "hello"));
        } finally {
            mock.stop(0);
        }
        assertEquals(1, providerRequests.get());
        assertEquals("text/plain", responseMimeType.get());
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
        assertEquals("こんにちは§7(hello)§r", PaperTranslationDispatcher.translatedDisplay(
                TranslationResult.translated("こんにちは"), "hello"));
        assertEquals("hello", PaperTranslationDispatcher.translatedDisplay(
                TranslationResult.original("hello", TranslationResult.Status.FALLBACK_RATE_LIMITED), "hello"));
        assertEquals("hello", PaperTranslationDispatcher.translatedDisplay(
                TranslationResult.translated("hello"), "hello"));
    }

    @Test
    public void clickableChatRendersOnlyOriginalAndParenthesesInGray() {
        ClickableFormat format = ClickableFormat.makeFormat("%msg", null);
        format.replace("%msg", PaperTranslationDispatcher.translatedDisplay(
                TranslationResult.translated("こんにちは"), "hello"));

        BaseComponent[] components = format.makeTextComponent();

        assertEquals("§fこんにちは§7(hello)§f", BaseComponent.toLegacyText(components));
        assertTrue(List.of(components).stream().anyMatch(component ->
                "こんにちは".equals(component.toPlainText()) && ChatColor.WHITE.equals(component.getColor())));
        assertTrue(List.of(components).stream().anyMatch(component ->
                "(hello)".equals(component.toPlainText()) && ChatColor.GRAY.equals(component.getColor())));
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

    @Test
    public void allowedLanguageListDefaultsToEnglishAndJapaneseAndBlocksOtherApiTargets() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  maximum-message-length: 512\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        assertEquals(List.of(LanguageTag.of("en"), LanguageTag.of("ja")), config.getTranslationAllowedLanguages());

        AtomicInteger providerCalls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        });
                PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                        new TranslationProfile("test", "model", "test"), TranslationPhraseBook.empty())) {
            TranslationResult disallowed = dispatcher.translate("hello", LanguageTag.of("en"),
                    LanguageTag.of("ko")).join();
            assertEquals("hello", disallowed.text());
            assertEquals(TranslationResult.Status.FALLBACK_CLOSED, disallowed.status());
            assertNull(PaperTranslationDispatcher.selectedLanguage(java.util.Optional.empty(), "ko_kr",
                    config.getTranslationAllowedLanguages()));
            assertNull(PaperTranslationDispatcher.selectedLanguage(java.util.Optional.of(LanguageTag.of("fr")),
                    "ja_jp", config.getTranslationAllowedLanguages()));
            assertEquals(LanguageTag.of("ja"), PaperTranslationDispatcher.selectedLanguage(
                    java.util.Optional.empty(), "ja_jp", config.getTranslationAllowedLanguages()));
        }
        assertEquals("blocked language pairs must never reach the provider", 0, providerCalls.get());
    }

    @Test
    public void configuredLanguageCandidatesAreParsedAndRestrictTranslationPairs() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  allowed-languages: [en, ja, zh-Hans, fr]\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        assertEquals(List.of(LanguageTag.of("en"), LanguageTag.of("ja"), LanguageTag.of("zh-Hans"),
                LanguageTag.of("fr")),
                config.getTranslationAllowedLanguages());
        assertEquals("A region-specific client locale should collapse to its permitted base language",
                LanguageTag.of("fr"), PaperTranslationDispatcher.selectedLanguage(
                        java.util.Optional.empty(), "fr_fr", config.getTranslationAllowedLanguages()));
    }
}
