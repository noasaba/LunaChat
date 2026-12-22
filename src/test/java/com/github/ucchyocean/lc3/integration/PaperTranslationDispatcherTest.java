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
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
        TranslationService.Config withoutRateLimit = new TranslationService.Config(10_000, 128,
                java.time.Duration.ofHours(24), java.time.Duration.ofSeconds(2),
                4, 128, 4, 0, 5, java.time.Duration.ofSeconds(30));
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new IllegalStateException("API_KEY_SENTINEL PRIVATE_CHAT_SENTINEL"));
        }, withoutRateLimit); PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(null, service,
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
    public void parsesSharedMysqlTranslationCacheSettingsAndDefaultsSafely() throws Exception {
        java.io.File configuredDirectory = temporary.newFolder("mysql-cache-config");
        Files.writeString(configuredDirectory.toPath().resolve("config.yml"),
                "translation:\n  cache:\n    storage: mariadb\n    mysql:\n"
                        + "      jdbc-url: jdbc:mariadb://db.example:3306/lunachat?sslMode=verify-full\n"
                        + "      username: chat_cache\n      password-env: CHAT_DB_PASSWORD\n"
                        + "      table-name: custom_translation_cache\n      pool-size: 12\nngword: []\n");
        LunaChatConfig configured = new LunaChatConfig(configuredDirectory, null);
        assertEquals("mariadb", configured.getTranslationCacheStorage());
        assertEquals("jdbc:mariadb://db.example:3306/lunachat?sslMode=verify-full",
                configured.getTranslationCacheMysqlJdbcUrl());
        assertEquals("chat_cache", configured.getTranslationCacheMysqlUsername());
        assertEquals("CHAT_DB_PASSWORD", configured.getTranslationCacheMysqlPasswordEnv());
        assertEquals("custom_translation_cache", configured.getTranslationCacheMysqlTableName());
        assertEquals(12, configured.getTranslationCacheMysqlPoolSize());
        IllegalArgumentException missingPassword = assertThrows(IllegalArgumentException.class,
                () -> PaperTranslationDispatcher.createTranslationCache(configured,
                        configuredDirectory, new PaperTranslationDispatcher.TranslationCacheCapacities(10, 10),
                        name -> null));
        assertTrue(missingPassword.getMessage().contains("CHAT_DB_PASSWORD"));

        java.io.File defaultDirectory = temporary.newFolder("default-cache-config");
        Files.writeString(defaultDirectory.toPath().resolve("config.yml"), "translation:\n  cache: {}\nngword: []\n");
        LunaChatConfig defaults = new LunaChatConfig(defaultDirectory, null);
        assertEquals("sqlite", defaults.getTranslationCacheStorage());
        assertEquals("LUNACHAT_TRANSLATION_DB_PASSWORD", defaults.getTranslationCacheMysqlPasswordEnv());
        assertEquals(8, defaults.getTranslationCacheMysqlPoolSize());
    }

    @Test
    public void mysqlCacheRejectsUnsafeConfigurationBeforeConnecting() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new MySqlTranslationCache(
                "jdbc:mysql://db.example/lunachat", "user", "password", "cache_table", 100, 4));
        assertThrows(IllegalArgumentException.class, () -> new MySqlTranslationCache(
                "jdbc:mariadb://db.example/lunachat", "user", "password", "cache-table; DROP TABLE x", 100, 4));
        assertThrows(IllegalArgumentException.class, () -> new MySqlTranslationCache(
                "jdbc:mariadb://db.example/lunachat?password=leaked", "user", "password", "cache_table", 100, 4));
        assertThrows(IllegalArgumentException.class, () -> new MySqlTranslationCache(
                "jdbc:mariadb://db.example/lunachat?api-key=leaked", "user", "password", "cache_table", 100, 4));
        assertThrows(IllegalArgumentException.class, () -> new MySqlTranslationCache(
                "jdbc:mariadb://db.example/lunachat?access_token=leaked", "user", "password", "cache_table", 100, 4));
        assertThrows(IllegalArgumentException.class, () -> MySqlTranslationCache.buildConnectionUrl(
                "jdbc:mariadb://cache-user:cache-password@db.example/lunachat", 4, 2000));
    }

    @Test
    public void mysqlCacheBoundsConnectionAndSocketTimeoutsWithoutLosingNonSecretRoutingOptions() {
        String bounded = MySqlTranslationCache.buildConnectionUrl(
                "jdbc:mariadb://db.example/lunachat?sslMode=verify-full&socketTimeout=9000&deployment=blue",
                4, 1500);
        assertTrue(bounded.contains("connectTimeout=1500"));
        assertTrue(bounded.contains("socketTimeout=1500"));
        assertTrue(bounded.contains("sslMode=verify-full"));
        assertTrue(bounded.contains("deployment=blue"));

        String tighterUserBound = MySqlTranslationCache.buildConnectionUrl(
                "jdbc:mariadb://db.example/lunachat?connectTimeout=250&socketTimeout=100", 4, 1500);
        assertTrue(tighterUserBound.contains("connectTimeout=250"));
        assertTrue(tighterUserBound.contains("socketTimeout=100"));
    }

    @Test
    public void endpointCacheNamespaceIncludesRoutingQueryAndExcludesCredentialValues() {
        String first = PaperTranslationDispatcher.endpointCacheNamespace(
                "https://gateway.example/v1?deployment=blue&api_key=secret-one");
        String sameDeployment = PaperTranslationDispatcher.endpointCacheNamespace(
                "https://gateway.example/v1?api_key=secret-two&deployment=blue");
        String differentDeployment = PaperTranslationDispatcher.endpointCacheNamespace(
                "https://gateway.example/v1?deployment=green&api_key=secret-one");

        assertEquals(first, sameDeployment);
        assertNotEquals(first, differentDeployment);
        assertFalse(first.contains("secret-one"));
        assertFalse(first.contains("blue"));
    }

    @Test
    public void concurrentMysqlMigrationTreatsAColumnCreatedByAnotherPaperAsSuccess() throws Exception {
        AtomicInteger schemaChecks = new AtomicInteger();
        AtomicInteger alterAttempts = new AtomicInteger();
        ResultSet columns = proxy(ResultSet.class, (method, args) -> switch (method.getName()) {
            case "next" -> schemaChecks.incrementAndGet() >= 2;
            case "close" -> null;
            default -> defaultValue(method.getReturnType());
        });
        PreparedStatement query = proxy(PreparedStatement.class, (method, args) -> switch (method.getName()) {
            case "executeQuery" -> columns;
            case "setString", "setQueryTimeout", "close" -> null;
            default -> defaultValue(method.getReturnType());
        });
        Statement alter = proxy(Statement.class, (method, args) -> switch (method.getName()) {
            case "execute" -> {
                alterAttempts.incrementAndGet();
                throw new SQLException("Duplicate column name 'matching_successes'", "42S21", 1060);
            }
            case "setQueryTimeout", "close" -> null;
            default -> defaultValue(method.getReturnType());
        });
        Connection connection = proxy(Connection.class, (method, args) -> switch (method.getName()) {
            case "prepareStatement" -> query;
            case "createStatement" -> alter;
            case "close" -> null;
            default -> defaultValue(method.getReturnType());
        });

        MySqlTranslationCache.ensureMatchingSuccessesColumn(connection, "translation_cache");

        assertEquals(2, schemaChecks.get());
        assertEquals(1, alterAttempts.get());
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
    public void missingGeminiKeyDiagnosticNamesTheConfiguredEnvironmentVariable() throws Exception {
        java.io.File directory = temporary.newFolder("missing-gemini-key");
        Files.writeString(directory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  provider: gemini\n"
                        + "  providers:\n    gemini:\n      api-key-env: LC_TEST_GEMINI_KEY\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(directory, null);
        var runtimeStatus = PaperTranslationDispatcher.translationRuntimeStatus(config, name -> null);
        assertFalse(runtimeStatus.ready());
        assertTrue(runtimeStatus.reason().contains("LC_TEST_GEMINI_KEY"));
        assertTrue(runtimeStatus.toAdminMessage().contains("API翻訳リクエストは送信されません"));
        List<LogRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();
        Logger logger = translationTestLogger(records);
        try (PaperTranslationDispatcher dispatcher = PaperTranslationDispatcher.create(
                config, logger, PlayerTranslationPreferences.inMemory(), name -> null)) {
            assertNull("without a phrase book or API key, translation should be inactive", dispatcher);
            String warning = records.stream().map(LogRecord::getMessage)
                    .filter(message -> message.contains("provider gemini is unavailable"))
                    .findFirst().orElseThrow();
            assertTrue(warning.contains("environment variable LC_TEST_GEMINI_KEY is not set or is empty"));
            assertTrue(warning.contains("messages remain untranslated"));
            assertFalse(warning.contains("API key value"));
        } finally {
            logger.getHandlers()[0].close();
            logger.removeHandler(logger.getHandlers()[0]);
        }
    }

    @Test
    public void translationStatusRejectsAnEmptyAllowedLanguageList() throws Exception {
        java.io.File directory = temporary.newFolder("empty-translation-languages");
        Files.writeString(directory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  allowed-languages: []\n  provider: openai\n"
                        + "  providers:\n    openai:\n      api-key-env: LC_TEST_OPENAI_KEY\n"
                        + "      model: test-model\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(directory, null);

        var status = PaperTranslationDispatcher.translationRuntimeStatus(config,
                name -> "test-key-present");

        assertFalse(status.ready());
        assertTrue(status.reason().contains("translation.allowed-languages contains no valid language tags"));
        assertTrue(status.toAdminMessage().contains("API翻訳リクエストは送信されません"));
        assertFalse(status.toAdminMessage().contains("test-key-present"));
    }

    @Test
    public void missingOllamaModelAndCompatibleEndpointReportTheirActualSettings() throws Exception {
        java.io.File ollamaDirectory = temporary.newFolder("missing-ollama-model");
        Files.writeString(ollamaDirectory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  provider: ollama\n  providers:\n"
                        + "    ollama:\n      model: ''\nngword: []\n");
        List<LogRecord> ollamaRecords = new java.util.concurrent.CopyOnWriteArrayList<>();
        Logger ollamaLogger = translationTestLogger(ollamaRecords);
        try (PaperTranslationDispatcher dispatcher = PaperTranslationDispatcher.create(
                new LunaChatConfig(ollamaDirectory, null), ollamaLogger,
                PlayerTranslationPreferences.inMemory(), name -> null)) {
            assertNull(dispatcher);
            String warning = ollamaRecords.stream().map(LogRecord::getMessage)
                    .filter(message -> message.contains("provider ollama is unavailable"))
                    .findFirst().orElseThrow();
            assertTrue(warning.contains("translation.providers.ollama.model"));
            assertFalse(warning.contains("API key"));
        } finally {
            ollamaLogger.getHandlers()[0].close();
            ollamaLogger.removeHandler(ollamaLogger.getHandlers()[0]);
        }

        java.io.File invalidOllamaUrlDirectory = temporary.newFolder("invalid-ollama-url");
        Files.writeString(invalidOllamaUrlDirectory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  provider: ollama\n  providers:\n"
                        + "    ollama:\n      base-url: ftp://example.test/api\n"
                        + "      model: local-test-model\nngword: []\n");
        LunaChatConfig invalidOllamaConfig = new LunaChatConfig(invalidOllamaUrlDirectory, null);
        var ollamaStatus = PaperTranslationDispatcher.translationRuntimeStatus(invalidOllamaConfig, name -> null);
        assertFalse(ollamaStatus.ready());
        assertTrue(ollamaStatus.reason().contains("translation.providers.ollama.base-url"));
        assertTrue(ollamaStatus.reason().contains("absolute HTTP(S) URI with a host"));
        assertFalse(ollamaStatus.toAdminMessage().contains("ftp://example.test/api"));
        List<LogRecord> invalidOllamaRecords = new java.util.concurrent.CopyOnWriteArrayList<>();
        Logger invalidOllamaLogger = translationTestLogger(invalidOllamaRecords);
        try (PaperTranslationDispatcher dispatcher = PaperTranslationDispatcher.create(
                invalidOllamaConfig, invalidOllamaLogger,
                PlayerTranslationPreferences.inMemory(), name -> null)) {
            assertNull("invalid Ollama URL must be rejected before provider construction", dispatcher);
            String warning = invalidOllamaRecords.stream().map(LogRecord::getMessage)
                    .filter(message -> message.contains("provider ollama is unavailable"))
                    .findFirst().orElseThrow();
            assertTrue(warning.contains("translation.providers.ollama.base-url"));
            assertFalse(warning.contains("ftp://example.test/api"));
        } finally {
            invalidOllamaLogger.getHandlers()[0].close();
            invalidOllamaLogger.removeHandler(invalidOllamaLogger.getHandlers()[0]);
        }

        java.io.File compatibleDirectory = temporary.newFolder("missing-compatible-settings");
        Files.writeString(compatibleDirectory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  provider: openai-compatible\nngword: []\n");
        List<LogRecord> compatibleRecords = new java.util.concurrent.CopyOnWriteArrayList<>();
        Logger compatibleLogger = translationTestLogger(compatibleRecords);
        try (PaperTranslationDispatcher dispatcher = PaperTranslationDispatcher.create(
                new LunaChatConfig(compatibleDirectory, null), compatibleLogger,
                PlayerTranslationPreferences.inMemory(), name -> null)) {
            assertNull(dispatcher);
            String warning = compatibleRecords.stream().map(LogRecord::getMessage)
                    .filter(message -> message.contains("provider openai-compatible is unavailable"))
                    .findFirst().orElseThrow();
            assertTrue(warning.contains("translation.providers.openai-compatible.base-url"));
            assertTrue(warning.contains("translation.providers.openai-compatible.model"));
            assertFalse(warning.contains("API key"));
        } finally {
            compatibleLogger.getHandlers()[0].close();
            compatibleLogger.removeHandler(compatibleLogger.getHandlers()[0]);
        }

        java.io.File invalidUrlDirectory = temporary.newFolder("invalid-compatible-url");
        Files.writeString(invalidUrlDirectory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  provider: openai-compatible\n  providers:\n"
                        + "    openai-compatible:\n      base-url: ftp://example.test/v1\n"
                        + "      model: local-test-model\nngword: []\n");
        List<LogRecord> invalidUrlRecords = new java.util.concurrent.CopyOnWriteArrayList<>();
        Logger invalidUrlLogger = translationTestLogger(invalidUrlRecords);
        try (PaperTranslationDispatcher dispatcher = PaperTranslationDispatcher.create(
                new LunaChatConfig(invalidUrlDirectory, null), invalidUrlLogger,
                PlayerTranslationPreferences.inMemory(), name -> null)) {
            assertNull(dispatcher);
            String warning = invalidUrlRecords.stream().map(LogRecord::getMessage)
                    .filter(message -> message.contains("provider openai-compatible is unavailable"))
                    .findFirst().orElseThrow();
            assertTrue(warning.contains("base-url must be an absolute HTTP(S) URI with a host"));
        } finally {
            invalidUrlLogger.getHandlers()[0].close();
            invalidUrlLogger.removeHandler(invalidUrlLogger.getHandlers()[0]);
        }
    }

    @Test
    public void compatibleProviderReportsCredentialsAsOptionalWhenNoKeyIsSet() throws Exception {
        java.io.File directory = temporary.newFolder("optional-compatible-key");
        Files.writeString(directory.toPath().resolve("config.yml"),
                "translation:\n  enabled: true\n  provider: openai-compatible\n  providers:\n"
                        + "    openai-compatible:\n      base-url: http://127.0.0.1:1/v1\n"
                        + "      model: local-test-model\n      api-key-env: LC_TEST_OPTIONAL_KEY\nngword: []\n");
        List<LogRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();
        Logger logger = translationTestLogger(records);
        try (PaperTranslationDispatcher dispatcher = PaperTranslationDispatcher.create(
                new LunaChatConfig(directory, null), logger, PlayerTranslationPreferences.inMemory(), name -> null)) {
            assertNotNull(dispatcher);
            String info = records.stream().map(LogRecord::getMessage)
                    .filter(message -> message.contains("translation enabled: provider=openai-compatible"))
                    .findFirst().orElseThrow();
            assertTrue(info.contains("credentials optional, not configured"));
            assertFalse(info.contains("credentials configured"));
        } finally {
            logger.getHandlers()[0].close();
            logger.removeHandler(logger.getHandlers()[0]);
        }

        LunaChatConfig config = new LunaChatConfig(directory, null);
        var runtimeStatus = PaperTranslationDispatcher.translationRuntimeStatus(config,
                name -> "DO_NOT_DISPLAY_THIS_SECRET");
        assertTrue(runtimeStatus.ready());
        assertTrue(runtimeStatus.credentialStatus().contains("optional"));
        assertFalse(runtimeStatus.toAdminMessage().contains("DO_NOT_DISPLAY_THIS_SECRET"));
        assertFalse(runtimeStatus.toAdminMessage().contains("http://127.0.0.1:1/v1"));
    }

    private static Logger translationTestLogger(List<LogRecord> records) {
        Logger logger = Logger.getLogger("LunaChatTranslationConfigTest-" + java.util.UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        return logger;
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
    public void localeAliasesResolveToOneConfiguredVariantWithoutGuessingConflictingScripts() {
        assertEquals(LanguageTag.of("ja-JP"), PaperTranslationDispatcher.selectedLanguage(
                java.util.Optional.empty(), "ja_jp", List.of(LanguageTag.of("ja-JP"))));
        assertNull(PaperTranslationDispatcher.selectedLanguage(java.util.Optional.empty(), "zh",
                List.of(LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant"))));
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

    @FunctionalInterface
    private interface ProxyInvocation {
        Object invoke(Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, ProxyInvocation invocation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> invocation.invoke(method, args == null ? new Object[0] : args)));
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        return null;
    }
}
