package com.github.ucchyocean.lunachat.core.translation;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded cache used by provider-neutral callers that do not supply persistent storage. */
final class InMemoryTranslationCache implements TranslationCache {
    private final int maximumSize;
    private final Map<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    InMemoryTranslationCache(int maximumSize) {
        this.maximumSize = maximumSize;
    }

    @Override
    public synchronized Entry get(Key key) {
        return entries.get(key);
    }

    @Override
    public synchronized void put(Key key, String translatedText, long storedAtMillis) {
        if (maximumSize == 0) return;
        Entry previous = entries.get(key);
        int matchingSuccesses = previous != null && previous.translatedText().equals(translatedText)
                ? previous.matchingSuccesses() + 1 : 1;
        entries.put(key, new Entry(translatedText, storedAtMillis, matchingSuccesses));
        while (entries.size() > maximumSize) entries.remove(entries.keySet().iterator().next());
    }

    @Override
    public synchronized void remove(Key key) {
        entries.remove(key);
    }

    @Override
    public synchronized boolean removeIfUnchanged(Key key, Entry expected) {
        if (!expected.equals(entries.get(key))) return false;
        entries.remove(key);
        return true;
    }

    @Override
    public synchronized void close() {
        entries.clear();
    }
}
