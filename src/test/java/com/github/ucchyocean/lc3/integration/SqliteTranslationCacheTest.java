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

        try (TranslationService service = new TranslationService(request1 ->
                CompletableFuture.completedFuture("こんにちは"), config,
                new SqliteTranslationCache(database, 32))) {
            assertEquals("こんにちは", service.translate(request).join().text());
        }

        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request1 -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("新しい訳");
        }, config, new SqliteTranslationCache(database, 32))) {
            assertEquals("こんにちは", service.translate(request).join().text());
            assertEquals("restart should reuse the persisted exact-match result", 0, calls.get());

            TranslationCache.Key key = new TranslationCache.Key("hello", "en", "ja", "test", "model", "v1");
            try (SqliteTranslationCache cache = new SqliteTranslationCache(database, 32)) {
                cache.put(key, "古い訳", System.currentTimeMillis() - Duration.ofDays(2).toMillis());
            }
            assertEquals("新しい訳", service.translate(request).join().text());
            assertEquals(1, calls.get());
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
                assertEquals("translated:" + text, service.translate(new TranslationRequest(text,
                        LanguageTag.of("en"), LanguageTag.of("ja"), profile)).join().text());
            }
        }

        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("retranslated:" + request.text());
        }, config, new SqliteTranslationCache(database, 2))) {
            assertEquals("translated:third", service.translate(new TranslationRequest("third",
                    LanguageTag.of("en"), LanguageTag.of("ja"), profile)).join().text());
            assertEquals("retranslated:first", service.translate(new TranslationRequest("first",
                    LanguageTag.of("en"), LanguageTag.of("ja"), profile)).join().text());
        }
        assertEquals("permanent TTL reuses retained entries without an age limit, while the entry cap evicts old entries",
                4, calls.get());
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

    private static TranslationCache.Key cacheKey(String text) {
        return new TranslationCache.Key(text, "en", "ja", "test", "model", "v1");
    }
}
