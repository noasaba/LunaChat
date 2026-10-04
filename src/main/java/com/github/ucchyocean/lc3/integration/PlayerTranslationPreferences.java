package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/** UUID-keyed translation preferences; disk-backed for standalone mode, cache-only for network mode. */
final class PlayerTranslationPreferences {
    private record Preference(LanguageTag language, boolean translationEnabled) {
        private boolean isDefault() { return language == null && translationEnabled; }
    }

    private final File file;
    private final Logger logger;
    private final boolean defaultEnabled;
    private volatile Map<UUID, Preference> preferences = Map.of();
    private volatile Set<UUID> loadedPlayers = Set.of();

    private PlayerTranslationPreferences(File file, Logger logger, boolean defaultEnabled) {
        this.file = file;
        this.logger = logger;
        this.defaultEnabled = defaultEnabled;
        load();
    }

    static PlayerTranslationPreferences open(File file, Logger logger) {
        return new PlayerTranslationPreferences(file, logger, true);
    }

    static PlayerTranslationPreferences inMemory() {
        return new PlayerTranslationPreferences(null, Logger.getLogger(PlayerTranslationPreferences.class.getName()), true);
    }

    /** Starts disabled until an authoritative Velocity snapshot is applied. */
    static PlayerTranslationPreferences networkCache() {
        return new PlayerTranslationPreferences(null, Logger.getLogger(PlayerTranslationPreferences.class.getName()), false);
    }

    Optional<LanguageTag> get(UUID playerId) {
        if (!defaultEnabled && !isLoaded(playerId)) return Optional.empty();
        Preference preference = preferences.get(playerId);
        return Optional.ofNullable(preference == null ? null : preference.language());
    }

    static String languageOrClient(Optional<LanguageTag> preference, String clientLocale) {
        return preference.map(LanguageTag::value).orElse(clientLocale == null ? "" : clientLocale);
    }

    synchronized void set(UUID playerId, LanguageTag language) throws IOException {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(language, "language");
        Preference current = preferences.getOrDefault(playerId, defaults());
        HashMap<UUID, Preference> updated = new HashMap<>(preferences);
        updated.put(playerId, new Preference(language, current.translationEnabled()));
        save(updated);
        replace(updated);
        markLoaded(playerId);
    }

    synchronized boolean reset(UUID playerId) throws IOException {
        Preference current = preferences.get(playerId);
        if (current == null || current.language() == null) return false;
        HashMap<UUID, Preference> updated = new HashMap<>(preferences);
        Preference withoutLanguage = new Preference(null, current.translationEnabled());
        if (withoutLanguage.isDefault()) updated.remove(playerId);
        else updated.put(playerId, withoutLanguage);
        save(updated);
        replace(updated);
        markLoaded(playerId);
        return true;
    }

    boolean isTranslationEnabled(UUID playerId) {
        // A network cache may still contain a previous backend session's value.
        // Do not spend provider calls until Velocity has revalidated it.
        if (!defaultEnabled && !isLoaded(playerId)) return false;
        Preference preference = preferences.get(playerId);
        return preference == null ? defaultEnabled : preference.translationEnabled();
    }

    boolean isLoaded(UUID playerId) { return loadedPlayers.contains(playerId); }

    synchronized void markUnloaded(UUID playerId) {
        HashSet<UUID> loaded = new HashSet<>(loadedPlayers);
        loaded.remove(playerId);
        loadedPlayers = Set.copyOf(loaded);
    }

    /** Applies an authenticated Velocity snapshot without persisting a backend-local copy. */
    synchronized void replaceNetwork(UUID playerId, LanguageTag language, boolean enabled) {
        Objects.requireNonNull(playerId, "playerId");
        HashMap<UUID, Preference> updated = new HashMap<>(preferences);
        // Keep default-enabled entries explicit: the network cache's unknown default is fail-closed.
        updated.put(playerId, new Preference(language, enabled));
        preferences = Map.copyOf(updated);
        markLoaded(playerId);
    }

    synchronized void setTranslationEnabled(UUID playerId, boolean enabled) throws IOException {
        Objects.requireNonNull(playerId, "playerId");
        Preference current = preferences.getOrDefault(playerId, defaults());
        Preference updatedPreference = new Preference(current.language(), enabled);
        HashMap<UUID, Preference> updated = new HashMap<>(preferences);
        if (updatedPreference.isDefault()) updated.remove(playerId);
        else updated.put(playerId, updatedPreference);
        save(updated);
        replace(updated);
        markLoaded(playerId);
    }

    private Preference defaults() { return new Preference(null, defaultEnabled); }

    private void markLoaded(UUID playerId) {
        HashSet<UUID> loaded = new HashSet<>(loadedPlayers);
        loaded.add(playerId);
        loadedPlayers = Set.copyOf(loaded);
    }

    private void replace(Map<UUID, Preference> updated) {
        preferences = Map.copyOf(updated);
    }

    private void load() {
        if (file == null || !file.isFile()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection players = yaml.getConfigurationSection("players");
        if (players == null) return;
        HashMap<UUID, Preference> loaded = new HashMap<>();
        HashSet<UUID> loadedOwners = new HashSet<>();
        int invalid = 0;
        for (String key : players.getKeys(false)) {
            try {
                UUID playerId = UUID.fromString(key);
                loadedOwners.add(playerId);
                String languageValue = players.getString(key + ".language");
                LanguageTag language = languageValue == null ? null : LanguageTag.parse(languageValue).orElseThrow();
                boolean enabled = players.getBoolean(key + ".translation-enabled", true);
                Preference preference = new Preference(language, enabled);
                if (!preference.isDefault()) loaded.put(playerId, preference);
            } catch (RuntimeException malformed) {
                invalid++;
            }
        }
        preferences = Map.copyOf(loaded);
        loadedPlayers = Set.copyOf(loadedOwners);
        if (invalid > 0) logger.warning("LunaChat ignored " + invalid + " invalid player translation preference(s).");
    }

    private void save(Map<UUID, Preference> updated) throws IOException {
        if (file == null) return;
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Could not create LunaChat data directory");
        }
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<UUID, Preference> entry : updated.entrySet()) {
            String key = "players." + entry.getKey();
            if (entry.getValue().language() != null) {
                yaml.set(key + ".language", entry.getValue().language().value());
            }
            if (!entry.getValue().translationEnabled()) {
                yaml.set(key + ".translation-enabled", false);
            }
        }
        File temporary = File.createTempFile("translation-preferences-", ".yml", parent);
        try {
            yaml.save(temporary);
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }
}
