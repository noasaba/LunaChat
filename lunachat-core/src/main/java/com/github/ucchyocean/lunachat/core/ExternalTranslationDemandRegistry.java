package com.github.ucchyocean.lunachat.core;

import com.github.ucchyocean.lunachat.api.ChannelId;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Aggregates optional external translation needs reported by integrations. */
public final class ExternalTranslationDemandRegistry {
    private static final int MAX_SOURCES = 32;
    private static final int MAX_CHANNELS_PER_SOURCE = 1000;
    private static final int MAX_LANGUAGES_PER_CHANNEL = 8;
    private static final String NETWORK_AUTHORITY_SOURCE = "lunachat.network-authority";

    private final Map<String, Map<ChannelId, Set<String>>> sources = new HashMap<>();
    private final Set<Consumer<Map<ChannelId, Set<String>>>> listeners = new HashSet<>();
    private Map<ChannelId, Set<String>> snapshot = Map.of();

    public synchronized void update(String sourceId, Map<String, Set<String>> byChannelId) {
        String source = sourceId(sourceId);
        Map<ChannelId, Set<String>> normalized = normalize(byChannelId);
        if (normalized.isEmpty()) sources.remove(source);
        else {
            if (!sources.containsKey(source) && sources.size() >= MAX_SOURCES) {
                throw new IllegalStateException("too many external translation demand sources");
            }
            sources.put(source, normalized);
        }
        publishIfChanged();
    }

    /** Replaces the full demand snapshot received from the Velocity authority. */
    public synchronized void replaceNetworkSnapshot(Map<ChannelId, Set<String>> demand) {
        Map<String, Set<String>> byChannelId = new LinkedHashMap<>();
        Objects.requireNonNull(demand, "demand").forEach((channel, languages) ->
                byChannelId.put(channel.value(), languages));
        Map<ChannelId, Set<String>> normalized = normalize(byChannelId);
        if (normalized.isEmpty()) sources.remove(NETWORK_AUTHORITY_SOURCE);
        else sources.put(NETWORK_AUTHORITY_SOURCE, normalized);
        publishIfChanged();
    }

    public synchronized boolean isRequired(ChannelId channel, String targetLanguage) {
        Objects.requireNonNull(channel, "channel");
        Locale target = Locale.forLanguageTag(normalizeLanguage(targetLanguage));
        return snapshot.getOrDefault(channel, Set.of()).stream().map(Locale::forLanguageTag)
                .anyMatch(demand -> target.getLanguage().equals(demand.getLanguage())
                        && (target.getScript().isEmpty() || demand.getScript().isEmpty()
                                || target.getScript().equalsIgnoreCase(demand.getScript())));
    }

    public synchronized Map<ChannelId, Set<String>> snapshot() { return snapshot; }

    public synchronized AutoCloseable observe(Consumer<Map<ChannelId, Set<String>>> listener) {
        Objects.requireNonNull(listener, "listener");
        listeners.add(listener);
        notifyListener(listener, snapshot);
        return () -> {
            synchronized (ExternalTranslationDemandRegistry.this) {
                listeners.remove(listener);
            }
        };
    }

    private void publishIfChanged() {
        Map<ChannelId, Set<String>> next = aggregate();
        if (next.equals(snapshot)) return;
        snapshot = next;
        List<Consumer<Map<ChannelId, Set<String>>>> observers = new ArrayList<>(listeners);
        observers.forEach(observer -> notifyListener(observer, next));
    }

    private Map<ChannelId, Set<String>> aggregate() {
        Map<ChannelId, Set<String>> merged = new HashMap<>();
        sources.values().forEach(source -> source.forEach((channel, languages) ->
                merged.computeIfAbsent(channel, ignored -> new HashSet<>()).addAll(languages)));
        Map<ChannelId, Set<String>> immutable = new LinkedHashMap<>();
        merged.forEach((channel, languages) -> immutable.put(channel, Set.copyOf(languages)));
        return Map.copyOf(immutable);
    }

    private static void notifyListener(Consumer<Map<ChannelId, Set<String>>> listener,
            Map<ChannelId, Set<String>> demand) {
        try { listener.accept(demand); }
        catch (RuntimeException ignored) { /* An integration cannot break other demand registrations. */ }
    }

    private static Map<ChannelId, Set<String>> normalize(Map<String, Set<String>> input) {
        Objects.requireNonNull(input, "targetLanguagesByChannelId");
        if (input.size() > MAX_CHANNELS_PER_SOURCE) throw new IllegalArgumentException("too many demanded channels");
        Map<ChannelId, Set<String>> result = new LinkedHashMap<>();
        input.forEach((id, languages) -> {
            ChannelId channel = new ChannelId(id);
            Objects.requireNonNull(languages, "target languages");
            if (languages.size() > MAX_LANGUAGES_PER_CHANNEL) throw new IllegalArgumentException("too many demanded languages");
            Set<String> normalized = new HashSet<>();
            languages.forEach(language -> normalized.add(normalizeLanguage(language)));
            if (!normalized.isEmpty()) result.put(channel, Set.copyOf(normalized));
        });
        return Map.copyOf(result);
    }

    private static String sourceId(String value) {
        Objects.requireNonNull(value, "integrationId");
        String source = value.trim();
        if (!source.matches("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,63}") || NETWORK_AUTHORITY_SOURCE.equals(source)) {
            throw new IllegalArgumentException("invalid external translation integration id");
        }
        return source;
    }

    private static String normalizeLanguage(String value) {
        Objects.requireNonNull(value, "language");
        try {
            Locale locale = new Locale.Builder().setLanguageTag(value.trim().replace('_', '-')).build();
            String language = locale.toLanguageTag();
            if (language.equals("und")) throw new IllegalArgumentException("invalid language tag");
            return language.toLowerCase(Locale.ROOT);
        } catch (java.util.IllformedLocaleException invalid) {
            throw new IllegalArgumentException("invalid language tag", invalid);
        }
    }
}
