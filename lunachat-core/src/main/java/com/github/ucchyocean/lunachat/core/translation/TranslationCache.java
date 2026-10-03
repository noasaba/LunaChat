package com.github.ucchyocean.lunachat.core.translation;

/** Storage boundary for successful translation results. Implementations may be persistent. */
public interface TranslationCache extends AutoCloseable {
    record Key(String text, String source, String target, String provider, String model, String promptVersion) {}
    record Entry(String translatedText, long storedAtMillis) {}

    Entry get(Key key);
    void put(Key key, String translatedText, long storedAtMillis);
    void remove(Key key);

    @Override
    default void close() {}
}
