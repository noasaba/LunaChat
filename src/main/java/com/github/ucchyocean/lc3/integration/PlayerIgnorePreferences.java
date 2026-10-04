package com.github.ucchyocean.lc3.integration;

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
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/** Local cache and standalone-mode persistence for UUID-keyed ignore lists. */
final class PlayerIgnorePreferences {
    private final File file;
    private final Logger logger;
    private volatile Map<UUID, Set<UUID>> ignoredPlayers = Map.of();
    private volatile Set<UUID> loadedPlayers = Set.of();

    private PlayerIgnorePreferences(File file, Logger logger) {
        this.file = file;
        this.logger = logger;
        load();
    }

    static PlayerIgnorePreferences open(File file, Logger logger) {
        return new PlayerIgnorePreferences(file, logger);
    }

    static PlayerIgnorePreferences inMemory() {
        return new PlayerIgnorePreferences(null, Logger.getLogger(PlayerIgnorePreferences.class.getName()));
    }

    Set<UUID> get(UUID owner) { return ignoredPlayers.getOrDefault(owner, Set.of()); }
    boolean isLoaded(UUID owner) { return loadedPlayers.contains(owner); }

    synchronized void markUnloaded(UUID owner) {
        HashSet<UUID> loaded = new HashSet<>(loadedPlayers);
        loaded.remove(owner);
        loadedPlayers = Set.copyOf(loaded);
    }

    synchronized void replace(UUID owner, Set<UUID> ignored) throws IOException {
        if (owner == null || ignored == null || ignored.size() > 1024) throw new IOException("invalid ignore list");
        HashMap<UUID, Set<UUID>> updated = new HashMap<>(ignoredPlayers);
        if (ignored.isEmpty()) updated.remove(owner);
        else updated.put(owner, Set.copyOf(ignored));
        save(updated);
        ignoredPlayers = Map.copyOf(updated);
        HashSet<UUID> loaded = new HashSet<>(loadedPlayers);
        loaded.add(owner);
        loadedPlayers = Set.copyOf(loaded);
    }

    private void load() {
        if (file == null || !file.isFile()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection players = yaml.getConfigurationSection("players");
        if (players == null) return;
        Map<UUID, Set<UUID>> loaded = new HashMap<>();
        Set<UUID> owners = new HashSet<>();
        int invalid = 0;
        for (String key : players.getKeys(false)) {
            try {
                UUID owner = UUID.fromString(key);
                Set<UUID> ignored = new HashSet<>();
                for (String value : players.getStringList(key + ".ignored")) ignored.add(UUID.fromString(value));
                if (ignored.size() > 1024) throw new IllegalArgumentException("ignore list too large");
                owners.add(owner);
                if (!ignored.isEmpty()) loaded.put(owner, Set.copyOf(ignored));
            } catch (RuntimeException malformed) {
                invalid++;
            }
        }
        ignoredPlayers = Map.copyOf(loaded);
        loadedPlayers = Set.copyOf(owners);
        if (invalid > 0) logger.warning("LunaChat ignored " + invalid + " invalid player ignore preference(s).");
    }

    private void save(Map<UUID, Set<UUID>> updated) throws IOException {
        if (file == null) return;
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Could not create LunaChat data directory");
        }
        YamlConfiguration yaml = new YamlConfiguration();
        updated.forEach((owner, ignored) -> yaml.set("players." + owner + ".ignored",
                ignored.stream().sorted().map(UUID::toString).toList()));
        File temporary = File.createTempFile("player-ignores-", ".yml", parent);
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
