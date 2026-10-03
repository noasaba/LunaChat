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
}
