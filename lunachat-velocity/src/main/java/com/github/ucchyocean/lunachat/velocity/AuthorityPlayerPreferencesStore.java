package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;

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

/** Durable Velocity-owned player preferences shared by every Paper backend. */
final class AuthorityPlayerPreferencesStore {
    private static final int SCHEMA = 2;
    private record Preference(Set<UUID> ignored, Set<UUID> adminIgnored, String language, boolean translationEnabled) {
        private Preference {
            ignored = Set.copyOf(ignored);
            adminIgnored = Set.copyOf(adminIgnored);
            if (language != null) language = LanguageTag.parse(language)
                    .orElseThrow(() -> new IllegalArgumentException("invalid translation language")).value();
        }
        private static Preference defaults() { return new Preference(Set.of(), Set.of(), null, true); }
        private boolean isDefault() { return ignored.isEmpty() && adminIgnored.isEmpty() && language == null && translationEnabled; }
        private PlayerPreferencesCodec.Preferences encoded(UUID owner) {
            return new PlayerPreferencesCodec.Preferences(owner, ignored, adminIgnored, language, translationEnabled);
        }
    }

    private final Path file;
    private final Map<UUID, Preference> preferences = new HashMap<>();

    AuthorityPlayerPreferencesStore(Path directory) throws IOException {
        Files.createDirectories(directory);
        file = directory.resolve("player-preferences.properties");
        load();
    }

    synchronized PlayerPreferencesCodec.Preferences get(UUID owner) {
        return preference(owner).encoded(owner);
    }

    synchronized Set<UUID> ignoredPlayers(UUID owner) { return preference(owner).ignored(); }
    synchronized Set<UUID> adminIgnoredPlayers(UUID owner) { return preference(owner).adminIgnored(); }

    /** Updates every persisted owner and online player with one durable write. */
    synchronized Map<UUID, PlayerPreferencesCodec.Preferences> enableTranslationForAll(Set<UUID> onlineOwners)
            throws IOException {
        if (onlineOwners == null || onlineOwners.stream().anyMatch(owner -> owner == null)) {
            throw new IOException("invalid online player set");
        }
        Map<UUID, Preference> before = new HashMap<>(preferences);
        Set<UUID> affected = new HashSet<>(preferences.keySet());
        affected.addAll(onlineOwners);
        for (UUID owner : affected) {
            Preference current = preferences.getOrDefault(owner, Preference.defaults());
            Preference next = new Preference(current.ignored(), current.adminIgnored(), current.language(), true);
            if (next.isDefault()) preferences.remove(owner);
            else preferences.put(owner, next);
        }
        try {
            save();
        } catch (IOException failure) {
            preferences.clear();
            preferences.putAll(before);
            throw failure;
        }
        Map<UUID, PlayerPreferencesCodec.Preferences> onlineStates = new HashMap<>();
        for (UUID owner : onlineOwners) onlineStates.put(owner, preference(owner).encoded(owner));
        return Map.copyOf(onlineStates);
    }

    synchronized PlayerPreferencesCodec.Preferences update(PlayerPreferencesCodec.Mutation mutation) throws IOException {
        if (mutation == null) throw new IOException("missing player preference update");
        UUID owner = mutation.owner();
        Preference current = preference(owner);
        Preference next;
        switch (mutation.kind()) {
            case IGNORE -> next = new Preference(updateSet(current.ignored(), mutation.target(), mutation.ignored()),
                    current.adminIgnored(), current.language(), current.translationEnabled());
            case ADMIN_IGNORE -> next = new Preference(current.ignored(),
                    updateSet(current.adminIgnored(), mutation.target(), mutation.ignored()),
                    current.language(), current.translationEnabled());
            case TRANSLATION -> next = new Preference(current.ignored(), current.adminIgnored(),
                    mutation.languageSpecified() ? mutation.language() : current.language(),
                    mutation.translationEnabled() == null ? current.translationEnabled() : mutation.translationEnabled());
            default -> throw new IOException("unsupported player preference update");
        }
        replace(owner, next);
        return preference(owner).encoded(owner);
    }

    synchronized void replace(UUID owner, Set<UUID> ignored) throws IOException {
        if (owner == null || ignored == null || ignored.size() > PlayerPreferencesCodec.MAX_IGNORED_PLAYERS) {
            throw new IOException("invalid player preference update");
        }
        Preference current = preference(owner);
        replace(owner, new Preference(ignored, current.adminIgnored(), current.language(), current.translationEnabled()));
    }

    synchronized void replace(UUID owner, PlayerPreferencesCodec.Preferences value) throws IOException {
        if (owner == null || value == null || !owner.equals(value.owner())) {
            throw new IOException("invalid player preference update");
        }
        replace(owner, new Preference(value.ignoredPlayers(), value.adminIgnoredPlayers(),
                value.translationLanguage(), value.translationEnabled()));
    }

    private void replace(UUID owner, Preference next) throws IOException {
        Preference before = preferences.get(owner);
        if (next.isDefault()) preferences.remove(owner);
        else preferences.put(owner, next);
        try {
            save();
        } catch (IOException failure) {
            if (before == null) preferences.remove(owner);
            else preferences.put(owner, before);
            throw failure;
        }
    }

    private Preference preference(UUID owner) {
        if (owner == null) throw new IllegalArgumentException("missing player preference owner");
        return preferences.getOrDefault(owner, Preference.defaults());
    }

    private static Set<UUID> updateSet(Set<UUID> current, UUID target, Boolean enabled) throws IOException {
        if (target == null || enabled == null) throw new IOException("invalid ignore preference update");
        Set<UUID> next = new HashSet<>(current);
        if (enabled) next.add(target);
        else next.remove(target);
        if (next.size() > PlayerPreferencesCodec.MAX_IGNORED_PLAYERS) throw new IOException("player ignore list is full");
        return Set.copyOf(next);
    }

    private void load() throws IOException {
        if (!Files.exists(file)) return;
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) { properties.load(input); }
        int schema;
        try { schema = Integer.parseInt(properties.getProperty("schema", "0")); }
        catch (NumberFormatException malformed) { throw new IOException("invalid player preference data schema", malformed); }
        if (schema != 1 && schema != SCHEMA) throw new IOException("unsupported player preference data schema");
        try {
            Map<UUID, Set<UUID>> regular = new HashMap<>();
            Map<UUID, Set<UUID>> admin = new HashMap<>();
            Map<UUID, String> languages = new HashMap<>();
            Map<UUID, Boolean> enabled = new HashMap<>();
            for (String key : properties.stringPropertyNames()) {
                if (key.equals("schema")) continue;
                if (!key.startsWith("player.")) throw new IOException("unknown player preference data key");
                int suffixAt = key.lastIndexOf('.');
                if (suffixAt <= "player.".length()) throw new IOException("invalid player preference data key");
                UUID owner = UUID.fromString(key.substring("player.".length(), suffixAt));
                String field = key.substring(suffixAt + 1);
                String raw = properties.getProperty(key, "");
                switch (field) {
                    case "ignored" -> regular.put(owner, parseUuidList(raw));
                    case "admin-ignored" -> {
                        if (schema < 2) throw new IOException("admin ignore field is not valid in this schema");
                        admin.put(owner, parseUuidList(raw));
                    }
                    case "translation-language" -> {
                        if (schema < 2) throw new IOException("translation language field is not valid in this schema");
                        languages.put(owner, LanguageTag.parse(raw).orElseThrow(() -> new IllegalArgumentException("invalid language")).value());
                    }
                    case "translation-enabled" -> {
                        if (schema < 2 || !raw.equals("true") && !raw.equals("false")) {
                            throw new IOException("invalid translation enabled setting");
                        }
                        enabled.put(owner, Boolean.parseBoolean(raw));
                    }
                    default -> throw new IOException("unknown player preference data key");
                }
            }
            Set<UUID> owners = new HashSet<>();
            owners.addAll(regular.keySet()); owners.addAll(admin.keySet()); owners.addAll(languages.keySet()); owners.addAll(enabled.keySet());
            for (UUID owner : owners) {
                Preference value = new Preference(regular.getOrDefault(owner, Set.of()), admin.getOrDefault(owner, Set.of()),
                        languages.get(owner), enabled.getOrDefault(owner, true));
                if (!value.isDefault()) preferences.put(owner, value);
            }
        } catch (IllegalArgumentException malformed) {
            throw new IOException("invalid player preference data", malformed);
        }
    }

    private static Set<UUID> parseUuidList(String raw) throws IOException {
        Set<UUID> result = new HashSet<>();
        if (!raw.isBlank()) {
            for (String value : raw.split(",", -1)) {
                if (!result.add(UUID.fromString(value)) || result.size() > PlayerPreferencesCodec.MAX_IGNORED_PLAYERS) {
                    throw new IOException("invalid ignored player list");
                }
            }
        }
        return Set.copyOf(result);
    }

    private void save() throws IOException {
        Properties properties = new Properties();
        properties.setProperty("schema", Integer.toString(SCHEMA));
        preferences.forEach((owner, value) -> {
            if (!value.ignored().isEmpty()) properties.setProperty("player." + owner + ".ignored", join(value.ignored()));
            if (!value.adminIgnored().isEmpty()) properties.setProperty("player." + owner + ".admin-ignored", join(value.adminIgnored()));
            if (value.language() != null) properties.setProperty("player." + owner + ".translation-language", value.language());
            if (!value.translationEnabled()) properties.setProperty("player." + owner + ".translation-enabled", "false");
        });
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

    private static String join(Set<UUID> values) {
        return values.stream().sorted().map(UUID::toString).collect(java.util.stream.Collectors.joining(","));
    }
}
