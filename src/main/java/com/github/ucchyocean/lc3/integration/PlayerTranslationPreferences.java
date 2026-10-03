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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/** Persistent UUID-keyed recipient language overrides. */
final class PlayerTranslationPreferences {
    private record Preference(LanguageTag language, boolean translationEnabled) {
        private static Preference defaults() { return new Preference(null, true); }
        private boolean isDefault() { return language == null && translationEnabled; }
    }

    private final File file;
    private final Logger logger;
    private volatile Map<UUID, Preference> preferences = Map.of();

    private PlayerTranslationPreferences(File file, Logger logger) {
        this.file = file;
        this.logger = logger;
        load();
    }

    static PlayerTranslationPreferences open(File file, Logger logger) {
        return new PlayerTranslationPreferences(file, logger);
    }

    static PlayerTranslationPreferences inMemory() {
        return new PlayerTranslationPreferences(null, Logger.getLogger(PlayerTranslationPreferences.class.getName()));
    }

    Optional<LanguageTag> get(UUID playerId) {
        Preference preference = preferences.get(playerId);
        return Optional.ofNullable(preference == null ? null : preference.language());
    }

    static String languageOrClient(Optional<LanguageTag> preference, String clientLocale) {
        return preference.map(LanguageTag::value).orElse(clientLocale == null ? "" : clientLocale);
    }

    synchronized void set(UUID playerId, LanguageTag language) throws IOException {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(language, "language");
        Preference current = preferences.getOrDefault(playerId, Preference.defaults());
        HashMap<UUID, Preference> updated = new HashMap<>(preferences);
        updated.put(playerId, new Preference(language, current.translationEnabled()));
        save(updated);
        replace(updated);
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
        return true;
    }

    boolean isTranslationEnabled(UUID playerId) {
        Preference preference = preferences.get(playerId);
        return preference == null || preference.translationEnabled();
    }

    synchronized void setTranslationEnabled(UUID playerId, boolean enabled) throws IOException {
        Objects.requireNonNull(playerId, "playerId");
        Preference current = preferences.getOrDefault(playerId, Preference.defaults());
        Preference updatedPreference = new Preference(current.language(), enabled);
        HashMap<UUID, Preference> updated = new HashMap<>(preferences);
        if (updatedPreference.isDefault()) updated.remove(playerId);
        else updated.put(playerId, updatedPreference);
        save(updated);
        replace(updated);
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
        int invalid = 0;
        for (String key : players.getKeys(false)) {
            try {
                UUID playerId = UUID.fromString(key);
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
