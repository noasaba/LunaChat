package com.github.ucchyocean.lunachat.core.translation;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TranslationServiceTest {
    private static final TranslationProfile PROFILE = new TranslationProfile("fake", "model", "v1");
    private static final LanguageTag EN = LanguageTag.of("en");
    private static final LanguageTag JA = LanguageTag.of("ja");

    @Test
    void shortCircuitsEquivalentLanguageAndDoesNotCallProvider() {
        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        }, config())) {
            TranslationResult result = service.translate(request(" keep  ", LanguageTag.of("en-US"), EN)).join();
            assertEquals(" keep  ", result.text());
            assertEquals(TranslationResult.Status.SAME_LANGUAGE, result.status());
            assertEquals(0, calls.get());
        }
    }

    @Test
    void normalizesProviderInputAndRequiresTwoMatchingResponsesBeforeCaching() {
        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            assertEquals("café\nchat", request.text());
            return CompletableFuture.completedFuture("  訳文\r\n ");
        }, config())) {
            TranslationResult first = service.translate(request("  cafe\u0301\r\nchat  ", EN, JA)).join();
            TranslationResult second = service.translate(request("café\nchat", EN, JA)).join();
            TranslationResult third = service.translate(request("café\nchat", EN, JA)).join();
            TranslationResult cached = service.translate(request("café\nchat", EN, JA)).join();
            assertEquals("訳文", first.text());
            assertEquals(TranslationResult.Status.TRANSLATED, first.status());
            assertEquals(first, second);
            assertEquals(second, third);
            assertEquals(third, cached);
            assertEquals(2, calls.get(), "two identical provider results confirm the cache for later requests");
        }
    }

    @Test
    void mismatchedTranslationResetsConfirmationAndOnlyTheRepeatedResultIsCached() {
        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> switch (calls.incrementAndGet()) {
            case 1 -> CompletableFuture.completedFuture("ご飯");
            case 2, 3 -> CompletableFuture.completedFuture("こんにちは");
            default -> CompletableFuture.completedFuture("unexpected provider call");
        }, config())) {
            assertEquals("ご飯", service.translate(request("hi", EN, JA)).join().text());
            assertEquals("こんにちは", service.translate(request("hi", EN, JA)).join().text());
            assertEquals("こんにちは", service.translate(request("hi", EN, JA)).join().text());
            assertEquals("こんにちは", service.translate(request("hi", EN, JA)).join().text());
            assertEquals(3, calls.get(), "two consecutive matching successes confirm the exact phrase cache");
        }
    }

    @Test
    void providerFailuresAreNotCachedOrCountedAsSuccessfulObservations() {
        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            if (calls.incrementAndGet() == 1) {
                return CompletableFuture.failedFuture(new IllegalStateException("offline"));
            }
            return CompletableFuture.completedFuture("こんにちは");
        }, config())) {
            assertEquals(TranslationResult.Status.FALLBACK_PROVIDER_ERROR,
                    service.translate(request("hello", EN, JA)).join().status());
            assertEquals("こんにちは", service.translate(request("hello", EN, JA)).join().text());
            assertEquals("こんにちは", service.translate(request("hello", EN, JA)).join().text());
            assertEquals("こんにちは", service.translate(request("hello", EN, JA)).join().text());
            assertEquals(3, calls.get(), "a failure is not cached; two later successes are required");
        }
    }

    @Test
    void skipsMessagesMadeOnlyOfUrlsAndOtherProtectedLiterals() {
        AtomicInteger calls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("should not be called");
        }, config())) {
            String original = "https://example.test/path?id=123! /home spawn minecraft:stone";
            TranslationResult result = service.translate(request(original, EN, JA)).join();
            assertEquals(original, result.text());
            assertEquals(TranslationResult.Status.SKIPPED_NO_TRANSLATABLE_TEXT, result.status());
            assertEquals(0, calls.get());
        }
    }

    @Test
    void rateLimitAppliesAfterCacheAndInFlightCoalescingAndFallsBackOpen() {
        AtomicInteger calls = new AtomicInteger();
        TranslationService.Config limited = new TranslationService.Config(32, 128, Duration.ofMinutes(5),
                Duration.ofSeconds(1), 1, 8, 1, 1, 5, Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("訳文");
        }, limited)) {
            assertEquals(TranslationResult.Status.TRANSLATED,
                    service.translate(request("first", EN, JA)).join().status());
            TranslationResult blocked = service.translate(request("second", EN, JA)).join();
            assertEquals("second", blocked.text());
            assertEquals(TranslationResult.Status.FALLBACK_RATE_LIMITED, blocked.status());
            assertEquals(1, calls.get());
        }
    }

    @Test
    void requiredCacheFailureBlocksPaidProviderCalls() {
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationCache unavailable = new TranslationCache() {
            @Override public Entry get(Key key) { throw new IllegalStateException("database offline"); }
            @Override public void put(Key key, String translatedText, long storedAtMillis) { }
            @Override public void remove(Key key) { }
        };
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("こんにちは");
        }, config(), unavailable, true)) {
            TranslationResult first = service.translate(request("hello", EN, JA)).join();
            TranslationResult second = service.translate(request("hello again", EN, JA)).join();
            assertEquals("hello", first.text());
            assertEquals(TranslationResult.Status.FALLBACK_CACHE_UNAVAILABLE, first.status());
            assertEquals(TranslationResult.Status.FALLBACK_CACHE_UNAVAILABLE, second.status());
            assertEquals(0, providerCalls.get());
            assertFalse(service.isCacheAvailable());
        }
    }

    @Test
    void requiredCacheWriteFailureAllowsCurrentResultButBlocksSubsequentProviderCalls() {
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationCache writeUnavailable = new TranslationCache() {
            @Override public Entry get(Key key) { return null; }
            @Override public void put(Key key, String translatedText, long storedAtMillis) {
                throw new IllegalStateException("database became read-only");
            }
            @Override public void remove(Key key) { }
        };
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("こんにちは");
        }, config(), writeUnavailable, true)) {
            TranslationResult first = service.translate(request("hello", EN, JA)).join();
            TranslationResult second = service.translate(request("hello", EN, JA)).join();
            assertEquals("こんにちは", first.text());
            assertEquals(TranslationResult.Status.TRANSLATED, first.status());
            assertEquals("hello", second.text());
            assertEquals(TranslationResult.Status.FALLBACK_CACHE_UNAVAILABLE, second.status());
            assertEquals(1, providerCalls.get());
        }
    }

    @Test
    void skipsCacheForBodiesLongerThanConfiguredCodePointLimit() {
        AtomicInteger calls = new AtomicInteger();
        TranslationService.Config shortCache = new TranslationService.Config(32, 3, Duration.ofMinutes(5),
                Duration.ofSeconds(1), 1, 8, 1, 0, 5, Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("訳文");
        }, shortCache)) {
            service.translate(request("four", EN, JA)).join();
            service.translate(request("four", EN, JA)).join();
            assertEquals(2, calls.get(), "long messages are translated but are not retained in the cache");
        }
    }

    @Test
    void cacheDatabaseIsNotTouchedForLongMessagesOutsideTheCacheLimit() {
        AtomicInteger cacheReads = new AtomicInteger();
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationCache unavailable = new TranslationCache() {
            @Override public Entry get(Key key) {
                cacheReads.incrementAndGet();
                throw new IllegalStateException("database offline");
            }
            @Override public void put(Key key, String translatedText, long storedAtMillis) {
                fail("non-cacheable messages must not be written");
            }
            @Override public void remove(Key key) { }
        };
        TranslationService.Config shortCache = new TranslationService.Config(0, 3, Duration.ofMinutes(5),
                Duration.ofSeconds(1), 1, 8, 1, 0, 5, Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("訳文");
        }, shortCache, unavailable, true)) {
            TranslationResult result = service.translate(request("long message", EN, JA)).join();
            assertEquals("訳文", result.text());
            assertEquals(0, cacheReads.get());
            assertEquals(1, providerCalls.get());
            assertTrue(service.isCacheAvailable());
        }
    }

    @Test
    void cacheTtlExpiresAfterConfiguredAgeRatherThanAfterAccess() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        TranslationService.Config ttlConfig = new TranslationService.Config(8, Duration.ofMillis(500),
                Duration.ofSeconds(2), 1, 4, 1, 0, 5, Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        }, ttlConfig)) {
            assertEquals("translated", service.translate(request("ttl", EN, JA)).join().text());
            Thread.sleep(300);
            assertEquals("translated", service.translate(request("ttl", EN, JA)).join().text());
            Thread.sleep(600);
            assertEquals("translated", service.translate(request("ttl", EN, JA)).join().text());
            assertEquals(3, calls.get(), "cache age starts when the translation is confirmed, not when accessed");
        }
    }

    @Test
    void coalescesConcurrentIdenticalRequestsIntoOneProviderCall() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<String> providerResult = new CompletableFuture<>();
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            started.countDown();
            return providerResult;
        }, config())) {
            List<CompletableFuture<TranslationResult>> results = new ArrayList<>();
            for (int i = 0; i < 20; i++) results.add(service.translate(request("hello", EN, JA)));
            assertTrue(started.await(1, TimeUnit.SECONDS));
            providerResult.complete("こんにちは");
            for (CompletableFuture<TranslationResult> result : results) {
                assertEquals("こんにちは", result.get(1, TimeUnit.SECONDS).text());
            }
            assertEquals(1, calls.get());
        }
    }

    @Test
    void separatePostDuringCompletionMustRevalidateUnconfirmedTranslation() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<String> firstResult = new CompletableFuture<>();
        CountDownLatch inCallback = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        TranslationService.Config singlePermit = new TranslationService.Config(8, Duration.ofMinutes(5),
                Duration.ofSeconds(3), 2, 8, 1, 0, 5, Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(request ->
                calls.incrementAndGet() == 1 ? firstResult : CompletableFuture.completedFuture("こんにちは"),
                singlePermit)) {
            TranslationRequest post = request("hi", EN, JA);
            CompletableFuture<TranslationResult> first = service.translate(post);
            first.thenRun(() -> {
                inCallback.countDown();
                awaitIgnoringInterrupt(release);
            });
            firstResult.complete("ご飯");
            try {
                assertTrue(inCallback.await(2, TimeUnit.SECONDS));
                assertEquals("ご飯", first.join().text());
                assertEquals("こんにちは", service.translate(post).get(2, TimeUnit.SECONDS).text());
                assertEquals(2, calls.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void completionCallbacksCannotReopenAnUncachedRequestBeforeFlightIsRemoved() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CompletableFuture<String> firstProviderResult = new CompletableFuture<>();
        String longText = "x".repeat(200);
        String translatedText = "訳".repeat(200);
        TranslationService.Config noLongTextCache = new TranslationService.Config(32, 128,
                Duration.ofMinutes(5), Duration.ofSeconds(2), 1, 8, 1, 0, 5, Duration.ofSeconds(1));
        CompletableFuture<TranslationResult> repeatedResult = new CompletableFuture<>();

        try (TranslationService service = new TranslationService(request -> {
            if (calls.incrementAndGet() == 1) return firstProviderResult;
            return CompletableFuture.completedFuture("duplicate-provider-call");
        }, noLongTextCache)) {
            CompletableFuture<TranslationResult> first = service.translate(request(longText, EN, JA));
            first.thenAccept(ignored -> service.translate(request(longText, EN, JA))
                    .whenComplete((result, failure) -> {
                        if (failure != null) repeatedResult.completeExceptionally(failure);
                        else repeatedResult.complete(result);
                    }));

            firstProviderResult.complete(translatedText);
            assertEquals(translatedText, first.get(2, TimeUnit.SECONDS).text());
            assertEquals(translatedText, repeatedResult.get(2, TimeUnit.SECONDS).text());
            assertEquals(1, calls.get(), "a completion callback must still coalesce with the completed flight");
        }
    }

    @Test
    void providerFailureAndTimeoutReturnExactOriginalText() {
        TranslationService.Config shortTimeout = new TranslationService.Config(10, Duration.ofMinutes(1),
                Duration.ofMillis(40), 1, 4, 1, 0, 5, Duration.ofSeconds(1));
        try (TranslationService service = new TranslationService(request -> CompletableFuture.failedFuture(
                new IllegalStateException("provider details")), shortTimeout)) {
            TranslationResult failed = service.translate(request("  hello\r\n", EN, JA)).join();
            assertEquals("  hello\r\n", failed.text());
            assertEquals(TranslationResult.Status.FALLBACK_PROVIDER_ERROR, failed.status());
        }
        try (TranslationService service = new TranslationService(request -> new CompletableFuture<>(), shortTimeout)) {
            TranslationResult timedOut = service.translate(request(" hello ", EN, JA)).join();
            assertEquals(" hello ", timedOut.text());
            assertEquals(TranslationResult.Status.FALLBACK_TIMEOUT, timedOut.status());
        }
    }

    @Test
    void cacheAndExecutorWaitingAreCoveredByTheEndToEndDeadline() throws Exception {
        CountDownLatch cacheReadEntered = new CountDownLatch(1);
        CountDownLatch releaseCacheRead = new CountDownLatch(1);
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationCache blockingCache = new TranslationCache() {
            @Override public Entry get(Key key) {
                if (key.text().equals("cache-blocked")) {
                    cacheReadEntered.countDown();
                    awaitIgnoringInterrupt(releaseCacheRead);
                }
                return null;
            }
            @Override public void put(Key key, String translatedText, long storedAtMillis) {}
            @Override public void remove(Key key) {}
        };
        TranslationService.Config shortDeadline = new TranslationService.Config(8, 128, Duration.ofMinutes(1),
                Duration.ofMillis(100), 1, 8, 1, 0, 5, Duration.ofSeconds(1));
        TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        }, shortDeadline, blockingCache);
        try {
            long startedAt = System.nanoTime();
            CompletableFuture<TranslationResult> blockedRead = service.translate(
                    request("cache-blocked", EN, JA));
            assertTrue(cacheReadEntered.await(1, TimeUnit.SECONDS));
            CompletableFuture<TranslationResult> queued = service.translate(request("queued", EN, JA));

            assertEquals(TranslationResult.Status.FALLBACK_TIMEOUT,
                    blockedRead.get(500, TimeUnit.MILLISECONDS).status());
            assertEquals(TranslationResult.Status.FALLBACK_TIMEOUT,
                    queued.get(500, TimeUnit.MILLISECONDS).status());
            assertTrue(System.nanoTime() - startedAt < TimeUnit.MILLISECONDS.toNanos(500),
                    "both cache and executor waits should end close to the configured deadline");
            assertEquals(0, providerCalls.get(), "expired cache or queued work must not reach the provider");
        } finally {
            releaseCacheRead.countDown();
            service.close();
        }
    }

    @Test
    void cacheWriteAndCloseCannotDelayDeliveryOrShutdown() throws Exception {
        CountDownLatch cacheWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseCacheWrite = new CountDownLatch(1);
        CountDownLatch cacheCloseEntered = new CountDownLatch(1);
        CountDownLatch releaseCacheClose = new CountDownLatch(1);
        TranslationCache blockingCache = new TranslationCache() {
            @Override public Entry get(Key key) { return null; }
            @Override public void put(Key key, String translatedText, long storedAtMillis) {
                cacheWriteEntered.countDown();
                awaitIgnoringInterrupt(releaseCacheWrite);
            }
            @Override public void remove(Key key) {}
            @Override public void close() {
                cacheCloseEntered.countDown();
                awaitIgnoringInterrupt(releaseCacheClose);
            }
        };
        TranslationService.Config shortDeadline = new TranslationService.Config(8, 128, Duration.ofMinutes(1),
                Duration.ofMillis(100), 1, 4, 1, 0, 5, Duration.ofSeconds(1));
        TranslationService service = new TranslationService(request ->
                CompletableFuture.completedFuture("translated"), shortDeadline, blockingCache);
        try {
            long startedAt = System.nanoTime();
            CompletableFuture<TranslationResult> result = service.translate(request("cache-write-blocked", EN, JA));
            assertTrue(cacheWriteEntered.await(1, TimeUnit.SECONDS));
            TranslationResult timedOut = result.get(500, TimeUnit.MILLISECONDS);
            assertEquals("cache-write-blocked", timedOut.text());
            assertEquals(TranslationResult.Status.FALLBACK_TIMEOUT, timedOut.status());
            assertTrue(System.nanoTime() - startedAt < TimeUnit.MILLISECONDS.toNanos(500),
                    "a cache write must not delay message delivery");

            long closeStartedAt = System.nanoTime();
            service.close();
            assertTrue(System.nanoTime() - closeStartedAt < TimeUnit.MILLISECONDS.toNanos(500),
                    "shutdown must return without waiting for cache close");
            assertTrue(cacheCloseEntered.await(1, TimeUnit.SECONDS));
        } finally {
            releaseCacheWrite.countDown();
            releaseCacheClose.countDown();
            service.close();
        }
    }

    @Test
    void endpointCacheNamespaceSeparatesOtherwiseIdenticalProfiles() {
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationProfile firstEndpoint = new TranslationProfile("compatible", "same-model", "v1", "endpoint-a");
        TranslationProfile secondEndpoint = new TranslationProfile("compatible", "same-model", "v1", "endpoint-b");
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        }, config())) {
            assertEquals("translated", service.translate(new TranslationRequest("same input", EN, JA,
                    firstEndpoint)).join().text());
            assertEquals("translated", service.translate(new TranslationRequest("same input", EN, JA,
                    firstEndpoint)).join().text());
            assertEquals("translated", service.translate(new TranslationRequest("same input", EN, JA,
                    firstEndpoint)).join().text());
            assertEquals(2, providerCalls.get());

            assertEquals("translated", service.translate(new TranslationRequest("same input", EN, JA,
                    secondEndpoint)).join().text());
            assertEquals(3, providerCalls.get(), "the second endpoint must not reuse the first endpoint cache entry");
        }
        assertEquals("", PROFILE.cacheNamespace(), "legacy three-argument profiles remain source compatible");
    }

    @Test
    void inMemoryCacheDoesNotRemoveARefreshedEntryFromAStaleObservation() {
        InMemoryTranslationCache cache = new InMemoryTranslationCache(8);
        TranslationCache.Key key = new TranslationCache.Key("hello", "en", "ja", "fake", "model", "v1");
        cache.put(key, "old translation", 100L);
        TranslationCache.Entry stale = cache.get(key);
        cache.put(key, "new translation", 200L);

        assertFalse(cache.removeIfUnchanged(key, stale));
        assertEquals("new translation", cache.get(key).translatedText());
    }

    @Test
    void opensCircuitAfterConfiguredConsecutiveFailures() {
        AtomicInteger calls = new AtomicInteger();
        TranslationService.Config circuitConfig = new TranslationService.Config(10, Duration.ofMinutes(1),
                Duration.ofSeconds(1), 1, 4, 1, 0, 1, Duration.ofSeconds(2));
        try (TranslationService service = new TranslationService(request -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalStateException());
        }, circuitConfig)) {
            assertEquals(TranslationResult.Status.FALLBACK_PROVIDER_ERROR,
                    service.translate(request("first", EN, JA)).join().status());
            TranslationResult blocked = service.translate(request("second", EN, JA)).join();
            assertEquals("second", blocked.text());
            assertEquals(TranslationResult.Status.FALLBACK_CIRCUIT_OPEN, blocked.status());
            assertEquals(1, calls.get());
        }
    }

    @Test
    void fixedLanguagePreferenceRequiresValidatedTag() {
        assertSame(ChatLanguagePreference.CLIENT, ChatLanguagePreference.CLIENT);
        assertEquals(JA, ((ChatLanguagePreference.Fixed) new ChatLanguagePreference.Fixed(JA)).language());
        assertThrows(NullPointerException.class, () -> new ChatLanguagePreference.Fixed(null));
    }

    private static TranslationRequest request(String text, LanguageTag source, LanguageTag target) {
        return new TranslationRequest(text, source, target, PROFILE);
    }

    private static TranslationService.Config config() {
        return new TranslationService.Config(32, Duration.ofMinutes(5), Duration.ofSeconds(1),
                4, 64, 4, 0, 5, Duration.ofSeconds(1));
    }

    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
