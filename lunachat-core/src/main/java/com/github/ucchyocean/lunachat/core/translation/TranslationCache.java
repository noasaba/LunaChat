package com.github.ucchyocean.lunachat.core.translation;

/** Storage boundary for successful translation results. Implementations may be persistent. */
public interface TranslationCache extends AutoCloseable {
    record Key(String text, String source, String target, String provider, String model, String promptVersion) {}
    /** Number of consecutive successful provider responses with this exact result. */
    record Entry(String translatedText, long storedAtMillis, int matchingSuccesses) {
        public Entry {
            if (matchingSuccesses < 1) throw new IllegalArgumentException("matchingSuccesses must be positive");
        }

        /** Older callers are treated as one observation and cannot be trusted immediately. */
        public Entry(String translatedText, long storedAtMillis) {
            this(translatedText, storedAtMillis, 1);
        }
    }

    Entry get(Key key);
    /** Records one successful provider response, incrementing only if it matches the previous result. */
    void put(Key key, String translatedText, long storedAtMillis);
    void remove(Key key);

    /**
     * Removes the entry only when it still matches the value observed by the caller.
     * Shared or persistent implementations should override this atomically; the default is best-effort.
     */
    default boolean removeIfUnchanged(Key key, Entry expected) {
        Entry current = get(key);
        if (!expected.equals(current)) return false;
        remove(key);
        return true;
    }

    /** Removes at most {@code limit} entries older than the supplied cutoff. */
    default int purgeExpired(long cutoffMillis, int limit) {
        return 0;
    }

    @Override
    default void close() {}
}
