package com.github.ucchyocean.lunachat.core.translation;

import java.text.Normalizer;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded, provider-neutral asynchronous translation with fail-open results. */
public final class TranslationService implements AutoCloseable {
    private static final int REQUIRED_CACHE_CONFIRMATIONS = 2;

    public record Config(int cacheMaximumSize, int cacheMaximumTextLength, Duration cacheTtl, Duration timeout,
            int executorThreads, int queueCapacity, int maximumConcurrentRequests,
            int requestsPerMinute, int circuitFailureThreshold, Duration circuitOpenDuration) {
        public Config {
            if (cacheMaximumSize < 0) throw new IllegalArgumentException("cacheMaximumSize must be >= 0");
            if (cacheMaximumTextLength < 1) {
                throw new IllegalArgumentException("cacheMaximumTextLength must be positive");
            }
            Objects.requireNonNull(cacheTtl, "cacheTtl");
            if (cacheTtl.isNegative()) throw new IllegalArgumentException("cacheTtl must be >= 0");
            requirePositive(timeout, "timeout");
            if (executorThreads < 1 || queueCapacity < 1 || maximumConcurrentRequests < 1) {
                throw new IllegalArgumentException("executor bounds must be positive");
            }
            if (requestsPerMinute < 0) throw new IllegalArgumentException("requestsPerMinute must be >= 0");
            if (circuitFailureThreshold < 1) throw new IllegalArgumentException("circuitFailureThreshold must be positive");
            requirePositive(circuitOpenDuration, "circuitOpenDuration");
        }

        /** Source-compatible constructor for callers predating the cache text limit. */
        public Config(int cacheMaximumSize, Duration cacheTtl, Duration timeout,
                int executorThreads, int queueCapacity, int maximumConcurrentRequests,
                int requestsPerMinute, int circuitFailureThreshold, Duration circuitOpenDuration) {
            this(cacheMaximumSize, 128, cacheTtl, timeout, executorThreads, queueCapacity,
                    maximumConcurrentRequests, requestsPerMinute, circuitFailureThreshold, circuitOpenDuration);
        }

        public static Config defaults() {
            return new Config(10_000, 128, Duration.ofHours(24), Duration.ofSeconds(2),
                    4, 128, 4, 30, 5, Duration.ofSeconds(30));
        }

        private static void requirePositive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (value.isZero() || value.isNegative()) throw new IllegalArgumentException(name + " must be positive");
        }
    }

    private record Key(String text, LanguageTag source, LanguageTag target, TranslationProfile profile) {}
    private record Outcome(String text, TranslationResult.Status status) {
        boolean translated() {
            return status == TranslationResult.Status.TRANSLATED;
        }
    }
    private final TranslationProvider provider;
    private final Config config;
    private final TranslationCache cache;
    private final ThreadPoolExecutor executor;
    private final Semaphore concurrency;
    private final ConcurrentHashMap<Key, CompletableFuture<Outcome>> inFlight = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object guard = new Object();
    private double rateTokens;
    private long lastRefillNanos = System.nanoTime();
    private int consecutiveFailures;
    private long circuitOpenUntilNanos;

    public TranslationService(TranslationProvider provider, Config config) {
        this(provider, config, new InMemoryTranslationCache(config.cacheMaximumSize()));
    }

    public TranslationService(TranslationProvider provider, Config config, TranslationCache cache) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.config = Objects.requireNonNull(config, "config");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.concurrency = new Semaphore(config.maximumConcurrentRequests());
        this.rateTokens = config.requestsPerMinute();
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "lunachat-translation");
            thread.setDaemon(true);
            return thread;
        };
        this.executor = new ThreadPoolExecutor(config.executorThreads(), config.executorThreads(), 0L,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(config.queueCapacity()), factory,
                new ThreadPoolExecutor.AbortPolicy());
    }

    public TranslationService(TranslationProvider provider) {
        this(provider, Config.defaults());
    }

    /** Returns a translated value or the exact original request text on any failure. */
    public CompletableFuture<TranslationResult> translate(TranslationRequest request) {
        Objects.requireNonNull(request, "request");
        if (sameLanguage(request.sourceLanguage(), request.targetLanguage())) {
            return CompletableFuture.completedFuture(new TranslationResult(request.text(),
                    TranslationResult.Status.SAME_LANGUAGE));
        }
        if (!TranslationText.hasTranslatableText(request.text())) {
            return CompletableFuture.completedFuture(new TranslationResult(request.text(),
                    TranslationResult.Status.SKIPPED_NO_TRANSLATABLE_TEXT));
        }
        if (closed.get()) return fallback(request.text(), TranslationResult.Status.FALLBACK_CLOSED);

        String normalized = normalize(request.text());
        Key key = new Key(normalized, request.sourceLanguage(), request.targetLanguage(), request.profile());

        CompletableFuture<Outcome> flight = new CompletableFuture<>();
        CompletableFuture<Outcome> existing = inFlight.putIfAbsent(key, flight);
        if (existing != null) return forRequest(existing, request.text());

        TranslationRequest normalizedRequest = new TranslationRequest(normalized, request.sourceLanguage(),
                request.targetLanguage(), request.profile());
        try {
            executor.execute(() -> translateOnWorker(key, normalizedRequest, flight));
        } catch (RejectedExecutionException full) {
            finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_OVERLOADED));
        }
        return forRequest(flight, request.text());
    }

    private void translateOnWorker(Key key, TranslationRequest request, CompletableFuture<Outcome> flight) {
        if (closed.get()) {
            finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_CLOSED));
            return;
        }
        TranslationCache.Key cacheKey = cacheKey(key);
        TranslationCache.Entry cached = null;
        boolean cacheable = request.text().codePointCount(0, request.text().length())
                <= config.cacheMaximumTextLength();
        if (cacheable) {
            try {
                cached = cache.get(cacheKey);
            } catch (RuntimeException ignored) {
                // A cache outage must not prevent a provider translation.
            }
        }
        if (cached != null) {
            long ttlMillis = config.cacheTtl().toMillis();
            if (ttlMillis == 0 || System.currentTimeMillis() - cached.storedAtMillis() < ttlMillis) {
                if (cached.matchingSuccesses() >= REQUIRED_CACHE_CONFIRMATIONS) {
                    finish(key, flight, new Outcome(cached.translatedText(), TranslationResult.Status.TRANSLATED));
                    return;
                }
            } else {
                try { cache.remove(cacheKey); } catch (RuntimeException ignored) {}
            }
        }
        if (!concurrency.tryAcquire()) {
            finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_OVERLOADED));
            return;
        }
        try {
            TranslationResult.Status rejection = admissionRejection();
            if (rejection != null) {
                finish(key, flight, new Outcome(null, rejection));
                return;
            }
            CompletionStage<String> stage = provider.translate(request);
            if (stage == null) throw new IllegalStateException("provider returned null stage");
            String translated;
            try {
                translated = stage.toCompletableFuture().get(config.timeout().toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                stage.toCompletableFuture().cancel(true);
                recordFailure();
                finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_TIMEOUT));
                return;
            }
            if (translated == null || normalize(translated).isEmpty()) {
                throw new IllegalStateException("provider returned an empty translation");
            }
            translated = normalize(translated);
            recordSuccess();
            if (cacheable) {
                try { cache.put(cacheKey, translated, System.currentTimeMillis()); }
                catch (RuntimeException ignored) {
                    // A cache write failure must not discard a successful translation.
                }
            }
            finish(key, flight, new Outcome(translated, TranslationResult.Status.TRANSLATED));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            recordFailure();
            finish(key, flight, new Outcome(null, closed.get()
                    ? TranslationResult.Status.FALLBACK_CLOSED : TranslationResult.Status.FALLBACK_PROVIDER_ERROR));
        } catch (Throwable error) {
            recordFailure();
            finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_PROVIDER_ERROR));
        } finally {
            concurrency.release();
        }
    }

    private TranslationResult.Status admissionRejection() {
        synchronized (guard) {
            if (closed.get()) return TranslationResult.Status.FALLBACK_CLOSED;
            long now = System.nanoTime();
            if (circuitOpenUntilNanos > now) return TranslationResult.Status.FALLBACK_CIRCUIT_OPEN;
            if (circuitOpenUntilNanos != 0L) {
                circuitOpenUntilNanos = 0L;
                consecutiveFailures = 0;
            }
            if (config.requestsPerMinute() == 0) return null;
            refillTokens(now);
            if (rateTokens < 1.0) return TranslationResult.Status.FALLBACK_RATE_LIMITED;
            rateTokens -= 1.0;
            return null;
        }
    }

    private void refillTokens(long now) {
        long elapsed = Math.max(0L, now - lastRefillNanos);
        double perNano = config.requestsPerMinute() / 60_000_000_000.0;
        rateTokens = Math.min(config.requestsPerMinute(), rateTokens + elapsed * perNano);
        lastRefillNanos = now;
    }

    private void recordFailure() {
        synchronized (guard) {
            consecutiveFailures++;
            if (consecutiveFailures >= config.circuitFailureThreshold()) {
                circuitOpenUntilNanos = System.nanoTime() + config.circuitOpenDuration().toNanos();
            }
        }
    }

    private void recordSuccess() {
        synchronized (guard) {
            consecutiveFailures = 0;
            circuitOpenUntilNanos = 0L;
        }
    }

    private void finish(Key key, CompletableFuture<Outcome> flight, Outcome outcome) {
        if (flight.complete(outcome)) inFlight.remove(key, flight);
    }

    private CompletableFuture<TranslationResult> forRequest(CompletableFuture<Outcome> flight, String original) {
        return flight.thenApply(outcome -> outcome.translated()
                ? TranslationResult.translated(outcome.text())
                : TranslationResult.original(original, outcome.status()));
    }

    private static CompletableFuture<TranslationResult> fallback(String text, TranslationResult.Status status) {
        return CompletableFuture.completedFuture(TranslationResult.original(text, status));
    }

    private static TranslationCache.Key cacheKey(Key key) {
        return new TranslationCache.Key(key.text(), key.source().value(), key.target().value(),
                key.profile().provider(), key.profile().model(), key.profile().promptVersion());
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text.replace("\r\n", "\n").replace('\r', '\n').strip(), Normalizer.Form.NFC);
    }

    private static boolean sameLanguage(LanguageTag source, LanguageTag target) {
        String[] left = source.value().split("-");
        String[] right = target.value().split("-");
        if (!left[0].equalsIgnoreCase(right[0])) return false;
        String leftScript = script(left);
        String rightScript = script(right);
        return leftScript.equalsIgnoreCase(rightScript);
    }

    private static String script(String[] pieces) {
        for (String piece : pieces) if (piece.length() == 4) return piece;
        return "";
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        executor.shutdownNow();
        inFlight.forEach((key, future) -> finish(key, future,
                new Outcome(null, TranslationResult.Status.FALLBACK_CLOSED)));
        cache.close();
    }
}
