package com.github.ucchyocean.lunachat.velocity;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

/** Durable Velocity-owned player ignore preferences. */
final class AuthorityPlayerPreferencesStore {
    private static final int SCHEMA = 1;
    private final Path file;
    private final Map<UUID, Set<UUID>> ignoredPlayers = new HashMap<>();

    AuthorityPlayerPreferencesStore(Path directory) throws IOException {
        Files.createDirectories(directory);
        file = directory.resolve("player-preferences.properties");
        load();
    }

    synchronized Set<UUID> ignoredPlayers(UUID owner) {
        return ignoredPlayers.getOrDefault(owner, Set.of());
    }

    synchronized void replace(UUID owner, Set<UUID> ignored) throws IOException {
        if (owner == null || ignored == null || ignored.size() > 1024) {
            throw new IOException("invalid player preference update");
        }
        Set<UUID> normalized = Set.copyOf(ignored);
        Map<UUID, Set<UUID>> before = new HashMap<>(ignoredPlayers);
        if (normalized.isEmpty()) ignoredPlayers.remove(owner);
        else ignoredPlayers.put(owner, normalized);
        try {
            save();
        } catch (IOException failure) {
            ignoredPlayers.clear();
            ignoredPlayers.putAll(before);
            throw failure;
        }
    }

    synchronized Set<UUID> update(UUID owner, UUID target, boolean ignored) throws IOException {
        Set<UUID> next = new HashSet<>(ignoredPlayers.getOrDefault(owner, Set.of()));
        if (ignored) next.add(target);
        else next.remove(target);
        if (next.size() > 1024) throw new IOException("player ignore list is full");
        replace(owner, next);
        return ignoredPlayers(owner);
    }

    private void load() throws IOException {
        if (!Files.exists(file)) return;
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) { properties.load(input); }
        if (Integer.parseInt(properties.getProperty("schema", "0")) != SCHEMA) {
            throw new IOException("unsupported player preference data schema");
        }
        try {
            for (String key : properties.stringPropertyNames()) {
                if (!key.startsWith("player.") || !key.endsWith(".ignored")) {
                    if (!key.equals("schema")) throw new IOException("unknown player preference data key");
                    continue;
                }
                String rawOwner = key.substring("player.".length(), key.length() - ".ignored".length());
                UUID owner = UUID.fromString(rawOwner);
                String rawIgnored = properties.getProperty(key, "");
                Set<UUID> ignored = new HashSet<>();
                if (!rawIgnored.isBlank()) {
                    for (String value : rawIgnored.split(",", -1)) {
                        if (!ignored.add(UUID.fromString(value)) || ignored.size() > 1024) {
                            throw new IOException("invalid ignored player list");
                        }
                    }
                }
                if (!ignored.isEmpty()) ignoredPlayers.put(owner, Set.copyOf(ignored));
            }
        } catch (IllegalArgumentException malformed) {
            throw new IOException("invalid player preference data", malformed);
        }
    }

    private void save() throws IOException {
        Properties properties = new Properties();
        properties.setProperty("schema", Integer.toString(SCHEMA));
        ignoredPlayers.forEach((owner, ignored) -> properties.setProperty("player." + owner + ".ignored",
                ignored.stream().sorted().map(UUID::toString).collect(java.util.stream.Collectors.joining(","))));
        Path temporary = Files.createTempFile(file.getParent(), "player-preferences-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temporary, StandardOpenOption.TRUNCATE_EXISTING)) {
                properties.store(output, "LunaChat player preferences");
            }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
