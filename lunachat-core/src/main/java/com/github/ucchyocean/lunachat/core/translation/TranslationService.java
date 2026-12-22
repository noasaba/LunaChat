package com.github.ucchyocean.lunachat.core.translation;

import java.text.Normalizer;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded, provider-neutral asynchronous translation with fail-open results. */
public final class TranslationService implements AutoCloseable {
    private static final int REQUIRED_CACHE_CONFIRMATIONS = 2;
    private static final long CACHE_PROBE_INITIAL_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long CACHE_PROBE_MAX_BACKOFF_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final int EXPIRED_CACHE_PURGE_BATCH_SIZE = 500;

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
    private static final class Flight {
        private final long deadlineNanos;
        private final CompletableFuture<Outcome> result = new CompletableFuture<>();
        private volatile FutureTask<Void> worker;
        private volatile ScheduledFuture<?> deadlineTask;

        Flight(long deadlineNanos) { this.deadlineNanos = deadlineNanos; }

        void setWorker(FutureTask<Void> value) {
            worker = value;
            if (result.isDone()) value.cancel(false);
        }

        void setDeadlineTask(ScheduledFuture<?> value) {
            deadlineTask = value;
            if (result.isDone()) value.cancel(false);
        }
    }
    private final TranslationProvider provider;
    private final Config config;
    private final TranslationCache cache;
    private final boolean cacheRequired;
    private final AtomicBoolean cacheUnavailable = new AtomicBoolean();
    private final Object cacheRecoveryLock = new Object();
    private boolean cacheProbeInFlight;
    private long cacheProbeNotBeforeNanos;
    private long cacheProbeBackoffNanos = CACHE_PROBE_INITIAL_BACKOFF_NANOS;
    private final ThreadPoolExecutor executor;
    private final Semaphore concurrency;
    private final ConcurrentHashMap<Key, Flight> inFlight = new ConcurrentHashMap<>();
    // Only a synchronous callback on this thread may reuse a just-completed result.
    private record Completion(Key key, Outcome outcome) {}
    private final ThreadLocal<Completion> completing = new ThreadLocal<>();
    private final ScheduledThreadPoolExecutor deadlineExecutor;
    private final ScheduledThreadPoolExecutor cacheMaintenanceExecutor;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final Object guard = new Object();
    private double rateTokens;
    private long lastRefillNanos = System.nanoTime();
    private int consecutiveFailures;
    private long circuitOpenUntilNanos;

    public TranslationService(TranslationProvider provider, Config config) {
        this(provider, config, new InMemoryTranslationCache(config.cacheMaximumSize()));
    }

    public TranslationService(TranslationProvider provider, Config config, TranslationCache cache) {
        this(provider, config, cache, false);
    }

    /** When required, a cache failure closes provider admission to avoid repeat paid requests. */
    public TranslationService(TranslationProvider provider, Config config, TranslationCache cache,
            boolean cacheRequired) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.config = Objects.requireNonNull(config, "config");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.cacheRequired = cacheRequired;
        this.concurrency = new Semaphore(config.maximumConcurrentRequests());
        // Start empty except for one admission so a restart/reload cannot turn
        // a full minute of budget into an immediate paid-request burst.
        this.rateTokens = config.requestsPerMinute() == 0 ? 0.0 : 1.0;
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "lunachat-translation");
            thread.setDaemon(true);
            return thread;
        };
        this.executor = new ThreadPoolExecutor(config.executorThreads(), config.executorThreads(), 0L,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(config.queueCapacity()), factory,
                new ThreadPoolExecutor.AbortPolicy());
        ThreadFactory deadlineFactory = task -> {
            Thread thread = new Thread(task, "lunachat-translation-deadline");
            thread.setDaemon(true);
            return thread;
        };
        this.deadlineExecutor = new ScheduledThreadPoolExecutor(1, deadlineFactory);
        this.deadlineExecutor.setRemoveOnCancelPolicy(true);
        ThreadFactory maintenanceFactory = task -> {
            Thread thread = new Thread(task, "lunachat-translation-cache-maintenance");
            thread.setDaemon(true);
            return thread;
        };
        this.cacheMaintenanceExecutor = new ScheduledThreadPoolExecutor(1, maintenanceFactory);
        this.cacheMaintenanceExecutor.setRemoveOnCancelPolicy(true);
        if (!config.cacheTtl().isZero()) {
            // Delete only a bounded batch at a time. Reads still enforce TTL immediately;
            // this task also removes expired rows that are never requested again.
            this.cacheMaintenanceExecutor.scheduleWithFixedDelay(this::purgeExpiredCacheSafely,
                    1, 10, TimeUnit.MINUTES);
        }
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
        String normalized = normalize(request.text());
        Key key = new Key(normalized, request.sourceLanguage(), request.targetLanguage(), request.profile());
        synchronized (guard) {
            // Serialize registration with retirement. Otherwise a request can pass
            // admission, miss retire()'s inFlight sweep, then run on the old runtime.
            if (closed.get() || !accepting.get()) {
                return fallback(request.text(), TranslationResult.Status.FALLBACK_CLOSED);
            }
            Completion callback = completing.get();
            if (callback != null && callback.key().equals(key)) {
                return CompletableFuture.completedFuture(TranslationResult.translated(callback.outcome().text()));
            }
            long timeoutNanos = config.timeout().toNanos();
            Flight flight = new Flight(System.nanoTime() + timeoutNanos);
            Flight existing = inFlight.putIfAbsent(key, flight);
            if (existing != null) {
                if (!existing.result.isDone()) return forRequest(existing.result, request.text());
                // A caller can resume after join() before the worker's finally block runs.
                // A completed flight must never bypass cache confirmation for a new post.
                inFlight.put(key, flight);
            }

            TranslationRequest normalizedRequest = new TranslationRequest(normalized, request.sourceLanguage(),
                    request.targetLanguage(), request.profile());
            FutureTask<Void> worker = new FutureTask<>(() -> {
                try {
                    translateOnWorker(key, normalizedRequest, flight);
                } finally {
                    inFlight.remove(key, flight);
                }
                return null;
            });
            flight.setWorker(worker);
            try {
                flight.setDeadlineTask(deadlineExecutor.schedule(() -> expire(key, flight),
                        timeoutNanos, TimeUnit.NANOSECONDS));
            } catch (RejectedExecutionException stopped) {
                finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_CLOSED));
                inFlight.remove(key, flight);
                return forRequest(flight.result, request.text());
            }
            if (flight.result.isDone()) {
                executor.remove(worker);
                worker.cancel(false);
                inFlight.remove(key, flight);
                return forRequest(flight.result, request.text());
            }
            try {
                executor.execute(worker);
                if (flight.result.isDone() && worker.isCancelled()) {
                    executor.remove(worker);
                    inFlight.remove(key, flight);
                }
            } catch (RejectedExecutionException full) {
                finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_OVERLOADED));
                inFlight.remove(key, flight);
            }
            return forRequest(flight.result, request.text());
        }
    }

    private void expire(Key key, Flight flight) {
        if (!finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_TIMEOUT))) return;
        FutureTask<Void> worker = flight.worker;
        if (worker != null) {
            boolean removed = executor.remove(worker);
            worker.cancel(true);
            if (removed) inFlight.remove(key, flight);
        }
    }

    private void translateOnWorker(Key key, TranslationRequest request, Flight flight) {
        if (flight.result.isDone()) return;
        if (closed.get() || !accepting.get()) {
            finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_CLOSED));
            return;
        }
        TranslationCache.Key cacheKey = cacheKey(key);
        TranslationCache.Entry cached = null;
        boolean cacheable = request.text().codePointCount(0, request.text().length())
                <= config.cacheMaximumTextLength();
        boolean cacheProbe = false;
        if (cacheable && cacheRequired && cacheUnavailable.get()) {
            cacheProbe = tryBeginCacheProbe();
            if (!cacheProbe) {
                finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_CACHE_UNAVAILABLE));
                return;
            }
        }
        try {
            if (cacheable) cached = cache.get(cacheKey);
            if (cacheProbe) markCacheAvailable();
        } catch (RuntimeException unavailable) {
            if (cacheable && cacheRequired) {
                markCacheUnavailable(cacheProbe);
                finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_CACHE_UNAVAILABLE));
                return;
            }
        }
        if (flight.result.isDone()) return;
        if (cached != null) {
            long ttlMillis = config.cacheTtl().toMillis();
            if (ttlMillis == 0 || System.currentTimeMillis() - cached.storedAtMillis() < ttlMillis) {
                if (cached.matchingSuccesses() >= REQUIRED_CACHE_CONFIRMATIONS) {
                    finish(key, flight, new Outcome(cached.translatedText(), TranslationResult.Status.TRANSLATED));
                    return;
                }
            } else {
                try { cache.removeIfUnchanged(cacheKey, cached); } catch (RuntimeException ignored) {}
            }
        }
        if (flight.result.isDone()) return;
        if (!concurrency.tryAcquire()) {
            finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_OVERLOADED));
            return;
        }
        Outcome outcome;
        try {
            outcome = requestTranslation(request, flight, cacheKey, cacheable);
        } finally {
            // A completion can immediately trigger a new request with a single permit.
            concurrency.release();
        }
        if (outcome != null) finish(key, flight, outcome);
    }

    private Outcome requestTranslation(TranslationRequest request, Flight flight,
            TranslationCache.Key cacheKey, boolean cacheable) {
        try {
            TranslationResult.Status rejection = admissionRejection();
            if (rejection != null) return new Outcome(null, rejection);
            CompletionStage<String> stage = provider.translate(request);
            if (stage == null) throw new IllegalStateException("provider returned null stage");
            String translated;
            try {
                long remainingNanos = flight.deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    stage.toCompletableFuture().cancel(true);
                    recordFailure();
                    return new Outcome(null, TranslationResult.Status.FALLBACK_TIMEOUT);
                }
                translated = stage.toCompletableFuture().get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                stage.toCompletableFuture().cancel(true);
                recordFailure();
                return new Outcome(null, TranslationResult.Status.FALLBACK_TIMEOUT);
            } catch (InterruptedException interrupted) {
                stage.toCompletableFuture().cancel(true);
                throw interrupted;
            }
            if (flight.result.isDone()) return null;
            if (translated == null || normalize(translated).isEmpty()) {
                throw new IllegalStateException("provider returned an empty translation");
            }
            translated = normalize(translated);
            recordSuccess();
            if (cacheable) {
                try { cache.put(cacheKey, translated, System.currentTimeMillis()); }
                catch (RuntimeException ignored) {
                    if (cacheRequired) markCacheUnavailable(false);
                }
            }
            // The independent deadline task completes the request if a cache write stalls.
            // Do not replace that timeout with a late result after the write eventually returns.
            return new Outcome(translated, TranslationResult.Status.TRANSLATED);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            recordFailure();
            return new Outcome(null, closed.get()
                    ? TranslationResult.Status.FALLBACK_CLOSED : TranslationResult.Status.FALLBACK_PROVIDER_ERROR);
        } catch (Throwable error) {
            recordFailure();
            return new Outcome(null, TranslationResult.Status.FALLBACK_PROVIDER_ERROR);
        }
    }

    private TranslationResult.Status admissionRejection() {
        synchronized (guard) {
            if (closed.get() || !accepting.get()) return TranslationResult.Status.FALLBACK_CLOSED;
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
        double burstCapacity = config.requestsPerMinute() == 0 ? 0.0 : 1.0;
        rateTokens = Math.min(burstCapacity, rateTokens + elapsed * perNano);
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

    private boolean finish(Key key, Flight flight, Outcome outcome) {
        boolean completed;
        if (outcome.translated()) {
            Completion previous = completing.get();
            completing.set(new Completion(key, outcome));
            try {
                completed = flight.result.complete(outcome);
            } finally {
                if (previous == null) completing.remove();
                else completing.set(previous);
            }
        } else {
            completed = flight.result.complete(outcome);
        }
        if (completed) {
            ScheduledFuture<?> deadlineTask = flight.deadlineTask;
            if (deadlineTask != null) deadlineTask.cancel(false);
        }
        return completed;
    }

    private boolean tryBeginCacheProbe() {
        synchronized (cacheRecoveryLock) {
            if (!cacheUnavailable.get() || cacheProbeInFlight) return false;
            long now = System.nanoTime();
            if (cacheProbeNotBeforeNanos != 0L && now - cacheProbeNotBeforeNanos < 0L) return false;
            cacheProbeInFlight = true;
            cacheProbeNotBeforeNanos = Long.MAX_VALUE;
            return true;
        }
    }

    private void markCacheUnavailable(boolean failedProbe) {
        synchronized (cacheRecoveryLock) {
            cacheUnavailable.set(true);
            long now = System.nanoTime();
            if (failedProbe) {
                long delay = cacheProbeBackoffNanos;
                cacheProbeBackoffNanos = Math.min(CACHE_PROBE_MAX_BACKOFF_NANOS, delay * 2L);
                cacheProbeInFlight = false;
                cacheProbeNotBeforeNanos = now + delay;
            } else if (cacheProbeNotBeforeNanos == 0L) {
                cacheProbeNotBeforeNanos = now + CACHE_PROBE_INITIAL_BACKOFF_NANOS;
            }
        }
    }

    private void markCacheAvailable() {
        synchronized (cacheRecoveryLock) {
            cacheUnavailable.set(false);
            cacheProbeInFlight = false;
            cacheProbeNotBeforeNanos = 0L;
            cacheProbeBackoffNanos = CACHE_PROBE_INITIAL_BACKOFF_NANOS;
        }
    }

    private void purgeExpiredCacheSafely() {
        if (closed.get() || config.cacheTtl().isZero()) return;
        long cutoff = System.currentTimeMillis() - config.cacheTtl().toMillis();
        try {
            cache.purgeExpired(cutoff, EXPIRED_CACHE_PURGE_BATCH_SIZE);
        } catch (RuntimeException ignored) {
            // Expiry checks on reads remain authoritative; maintenance is best-effort.
        }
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
        String promptVersion = key.profile().promptVersion();
        String namespace = key.profile().cacheNamespace();
        if (!namespace.isEmpty()) {
            promptVersion += "#cache-namespace[" + namespace.length() + "]:" + namespace;
        }
        return new TranslationCache.Key(key.text(), key.source().value(), key.target().value(),
                key.profile().provider(), key.profile().model(), promptVersion);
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

    public boolean isCacheAvailable() { return !cacheUnavailable.get(); }

    /** Carries the remaining global RPM budget across an in-process config reload. */
    public void inheritRateBudget(TranslationService previous) {
        if (previous == null || previous == this) return;
        long now = System.nanoTime();
        double available;
        int previousLimit;
        synchronized (previous.guard) {
            previousLimit = previous.config.requestsPerMinute();
            if (previousLimit > 0) previous.refillTokens(now);
            available = previous.rateTokens;
        }
        if (config.requestsPerMinute() == 0 || previousLimit == 0) return;
        synchronized (guard) {
            rateTokens = Math.min(1.0, available);
            lastRefillNanos = now;
        }
    }

    /** Stops new requests while allowing requests already accepted by this runtime to finish. */
    public void retire() {
        synchronized (guard) {
            if (!accepting.compareAndSet(true, false)) return;
        }
        cacheMaintenanceExecutor.shutdownNow();
        // Queued calls have not entered the provider yet; fail them open so a
        // reload cannot drain an old paid-request queue alongside the new one.
        inFlight.forEach((key, flight) -> {
            FutureTask<Void> worker = flight.worker;
            if (worker != null && executor.remove(worker)) {
                worker.cancel(false);
                finish(key, flight, new Outcome(null, TranslationResult.Status.FALLBACK_CLOSED));
                inFlight.remove(key, flight);
            }
        });
        executor.shutdown();
        Thread closer = new Thread(() -> {
            try {
                executor.awaitTermination(config.timeout().toMillis() + 1000L, TimeUnit.MILLISECONDS);
                cacheMaintenanceExecutor.awaitTermination(config.timeout().toMillis() + 1000L,
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (!closed.compareAndSet(false, true)) return;
            executor.shutdownNow();
            deadlineExecutor.shutdownNow();
            inFlight.forEach((key, flight) -> finish(key, flight,
                    new Outcome(null, TranslationResult.Status.FALLBACK_CLOSED)));
            inFlight.clear();
            try { cache.close(); } catch (RuntimeException ignored) {}
        }, "lunachat-translation-runtime-retire");
        closer.setDaemon(true);
        closer.start();
    }

    private static String script(String[] pieces) {
        for (String piece : pieces) if (piece.length() == 4) return piece;
        return "";
    }

    @Override
    public void close() {
        synchronized (guard) {
            if (!closed.compareAndSet(false, true)) return;
            accepting.set(false);
        }
        executor.shutdownNow();
        deadlineExecutor.shutdownNow();
        cacheMaintenanceExecutor.shutdownNow();
        inFlight.forEach((key, flight) -> finish(key, flight,
                new Outcome(null, TranslationResult.Status.FALLBACK_CLOSED)));
        inFlight.clear();
        Thread closer = new Thread(() -> {
            try {
                cacheMaintenanceExecutor.awaitTermination(config.timeout().toMillis() + 1000L,
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            try { cache.close(); } catch (RuntimeException ignored) {}
        }, "lunachat-translation-cache-close");
        closer.setDaemon(true);
        closer.start();
    }
}
