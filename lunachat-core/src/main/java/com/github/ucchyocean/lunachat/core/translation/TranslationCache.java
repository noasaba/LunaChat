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

    @Override
    default void close() {}
}
