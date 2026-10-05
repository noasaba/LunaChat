package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationCache;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

public class SqliteTranslationCacheTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void translationSurvivesCacheAndServiceRecreationAndExpiresByAge() throws Exception {
        File database = new File(temporary.newFolder(), "translation-cache.db");
        TranslationProfile profile = new TranslationProfile("test", "model", "v1");
        TranslationRequest request = new TranslationRequest("hello", LanguageTag.of("en"),
                LanguageTag.of("ja"), profile);
        TranslationService.Config config = new TranslationService.Config(32, Duration.ofDays(1),
                Duration.ofSeconds(2), 1, 4, 1, 0, 5, Duration.ofSeconds(1));

        AtomicInteger initialCalls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request1 -> {
            initialCalls.incrementAndGet();
            return CompletableFuture.completedFuture("こんにちは");
        }, config, new SqliteTranslationCache(database, 32))) {
            assertEquals("こんにちは", service.translate(request).join().text());
            assertEquals("こんにちは", service.translate(request).join().text());
        }
        assertEquals(2, initialCalls.get());

        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request1 -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("新しい訳");
        }, config, new SqliteTranslationCache(database, 32))) {
            assertEquals("こんにちは", service.translate(request).join().text());
            assertEquals("restart should reuse the persisted exact-match result", 0, calls.get());

            TranslationCache.Key key = new TranslationCache.Key("hello", "en", "ja", "test", "model", "v1");
            try (SqliteTranslationCache cache = new SqliteTranslationCache(database, 32)) {
                long oldTimestamp = System.currentTimeMillis() - Duration.ofDays(2).toMillis();
                cache.put(key, "古い訳", oldTimestamp);
                cache.put(key, "古い訳", oldTimestamp);
            }
            assertEquals("新しい訳", service.translate(request).join().text());
            assertEquals("新しい訳", service.translate(request).join().text());
            assertEquals("新しい訳", service.translate(request).join().text());
            assertEquals(2, calls.get());
        }
    }

    @Test
    public void permanentCacheEntriesStillRespectConfiguredMaximumSize() throws Exception {
        File database = new File(temporary.newFolder(), "permanent-translation-cache.db");
        TranslationProfile profile = new TranslationProfile("test", "model", "v1");
        TranslationService.Config config = new TranslationService.Config(2, Duration.ZERO,
                Duration.ofSeconds(2), 1, 4, 1, 0, 5, Duration.ofSeconds(1));
        AtomicInteger calls = new AtomicInteger();

        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("translated:" + request.text());
        }, config, new SqliteTranslationCache(database, 2))) {
            for (String text : java.util.List.of("first", "second", "third")) {
                TranslationRequest request = new TranslationRequest(text, LanguageTag.of("en"),
                        LanguageTag.of("ja"), profile);
                assertEquals("translated:" + text, service.translate(request).join().text());
                assertEquals("translated:" + text, service.translate(request).join().text());
            }
        }

        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("retranslated:" + request.text());
        }, config, new SqliteTranslationCache(database, 2))) {
            assertEquals("translated:third", service.translate(new TranslationRequest("third",
                    LanguageTag.of("en"), LanguageTag.of("ja"), profile)).join().text());
            TranslationRequest first = new TranslationRequest("first", LanguageTag.of("en"),
                    LanguageTag.of("ja"), profile);
            assertEquals("retranslated:first", service.translate(first).join().text());
            assertEquals("retranslated:first", service.translate(first).join().text());
            assertEquals("retranslated:first", service.translate(first).join().text());
        }
        assertEquals("permanent TTL reuses confirmed entries without an age limit, while the entry cap evicts old entries",
                8, calls.get());
    }

    @Test
    public void openingAnExistingCachePrunesEntriesAboveTheNewMaximum() throws Exception {
        File database = new File(temporary.newFolder(), "oversized-translation-cache.db");
        TranslationCache.Key first = cacheKey("first");
        TranslationCache.Key second = cacheKey("second");
        TranslationCache.Key third = cacheKey("third");
        try (SqliteTranslationCache unlimited = new SqliteTranslationCache(database, 0)) {
            unlimited.put(first, "one", 1_000L);
            unlimited.put(second, "two", 2_000L);
            unlimited.put(third, "three", 3_000L);
        }

        try (SqliteTranslationCache bounded = new SqliteTranslationCache(database, 2)) {
            assertNull(bounded.get(first));
            assertEquals("two", bounded.get(second).translatedText());
            assertEquals("three", bounded.get(third).translatedText());
        }
    }

    @Test
    public void upgradesExistingDatabaseEntriesAsSingleUnconfirmedObservations() throws Exception {
        File database = new File(temporary.newFolder(), "legacy-translation-cache.db");
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + database.getAbsolutePath());
                var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE translation_cache (source_text TEXT NOT NULL, source_language TEXT NOT NULL, "
                    + "target_language TEXT NOT NULL, provider TEXT NOT NULL, model TEXT NOT NULL, prompt_version TEXT NOT NULL, "
                    + "translated_text TEXT NOT NULL, stored_at_ms INTEGER NOT NULL, PRIMARY KEY "
                    + "(source_text, source_language, target_language, provider, model, prompt_version))");
            statement.execute("INSERT INTO translation_cache VALUES ('hello', 'en', 'ja', 'test', 'model', 'v1', 'old', 1000)");
        }
        try (SqliteTranslationCache cache = new SqliteTranslationCache(database, 32)) {
            TranslationCache.Entry old = cache.get(cacheKey("hello"));
            assertEquals("old", old.translatedText());
            assertEquals(1, old.matchingSuccesses());
            cache.put(cacheKey("hello"), "new", 2000);
            assertEquals(1, cache.get(cacheKey("hello")).matchingSuccesses());
            cache.put(cacheKey("hello"), "new", 3000);
            assertEquals(2, cache.get(cacheKey("hello")).matchingSuccesses());
        }
    }

    @Test
    public void conditionalStaleRemovalPreservesANewerCachedTranslation() throws Exception {
        File database = new File(temporary.newFolder(), "conditional-remove-cache.db");
        TranslationCache.Key key = cacheKey("hello");
        try (SqliteTranslationCache cache = new SqliteTranslationCache(database, 32, 100)) {
            cache.put(key, "old translation", 100L);
            TranslationCache.Entry stale = cache.get(key);
            cache.put(key, "new translation", 200L);

            assertFalse(cache.removeIfUnchanged(key, stale));
            assertEquals("new translation", cache.get(key).translatedText());
        }
    }

    private static TranslationCache.Key cacheKey(String text) {
        return new TranslationCache.Key(text, "en", "ja", "test", "model", "v1");
    }
}
