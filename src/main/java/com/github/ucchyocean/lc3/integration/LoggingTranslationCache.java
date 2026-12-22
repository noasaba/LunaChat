package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.core.translation.TranslationCache;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/** Logs cache I/O failures once without making translation delivery fail closed. */
final class LoggingTranslationCache implements TranslationCache {
    private final TranslationCache delegate;
    private final Logger logger;
    private final AtomicBoolean warned = new AtomicBoolean();

    LoggingTranslationCache(TranslationCache delegate, Logger logger) {
        this.delegate = delegate;
        this.logger = logger;
    }

    @Override public Entry get(Key key) {
        try { return delegate.get(key); }
        catch (RuntimeException failure) { warn(failure); throw failure; }
    }

    @Override public void put(Key key, String translatedText, long storedAtMillis) {
        try { delegate.put(key, translatedText, storedAtMillis); }
        catch (RuntimeException failure) { warn(failure); throw failure; }
    }

    @Override public void remove(Key key) {
        try { delegate.remove(key); }
        catch (RuntimeException failure) { warn(failure); throw failure; }
    }

    @Override public boolean removeIfUnchanged(Key key, Entry expected) {
        try { return delegate.removeIfUnchanged(key, expected); }
        catch (RuntimeException failure) { warn(failure); throw failure; }
    }

    @Override public int purgeExpired(long cutoffMillis, int limit) {
        try { return delegate.purgeExpired(cutoffMillis, limit); }
        catch (RuntimeException failure) { warn(failure); throw failure; }
    }

    private void warn(RuntimeException failure) {
        if (warned.compareAndSet(false, true)) {
            logger.warning("LunaChat translation cache I/O failed; translation will continue without that cache operation ("
                    + failure.getClass().getSimpleName() + ").");
        }
    }

    @Override public void close() {
        try { delegate.close(); }
        catch (RuntimeException failure) { warn(failure); }
    }
}
