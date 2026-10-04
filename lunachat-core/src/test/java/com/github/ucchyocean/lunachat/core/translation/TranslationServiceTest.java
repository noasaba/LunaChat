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
}
