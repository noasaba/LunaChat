package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/** Bounded wire representation for network-wide per-player chat preferences. */
public final class PlayerPreferencesCodec {
    public static final int MAX_IGNORED_PLAYERS = 1024;
    private static final int VERSION = 3;
    private static final int MAX_LANGUAGE_BYTES = 128;

    public record Preferences(UUID owner, Set<UUID> ignoredPlayers, Set<UUID> adminIgnoredPlayers,
            String translationLanguage, boolean translationEnabled) {
        public Preferences {
            if (owner == null || ignoredPlayers == null || adminIgnoredPlayers == null
                    || ignoredPlayers.size() > MAX_IGNORED_PLAYERS
                    || adminIgnoredPlayers.size() > MAX_IGNORED_PLAYERS) {
                throw new IllegalArgumentException("invalid player preferences");
            }
            if (translationLanguage != null) {
                translationLanguage = LanguageTag.parse(translationLanguage)
                        .orElseThrow(() -> new IllegalArgumentException("invalid translation language")).value();
            }
            ignoredPlayers = Set.copyOf(ignoredPlayers);
            adminIgnoredPlayers = Set.copyOf(adminIgnoredPlayers);
        }

        /** Source-compatible constructor for callers that only need ignore preferences. */
        public Preferences(UUID owner, Set<UUID> ignoredPlayers) {
            this(owner, ignoredPlayers, Set.of(), null, true);
        }
    }

    public record State(String status, Preferences preferences) {
        public State {
            if (status == null || status.isBlank() || status.length() > 32) {
                throw new IllegalArgumentException("invalid preference status");
            }
            if (preferences == null) throw new IllegalArgumentException("missing player preferences");
        }
    }

    public enum MutationKind { IGNORE, ADMIN_IGNORE, TRANSLATION, ADMIN_TRANSLATION_ENABLE_ALL }

    /** One bounded SET operation. Exactly one preference family is changed at a time. */
    public record Mutation(UUID owner, MutationKind kind, UUID target, Boolean ignored,
            boolean languageSpecified, String language, Boolean translationEnabled) {
        public Mutation {
            if (owner == null || kind == null) throw new IllegalArgumentException("invalid preference mutation");
            switch (kind) {
                case IGNORE, ADMIN_IGNORE -> {
                    if (target == null || ignored == null || languageSpecified || language != null || translationEnabled != null) {
                        throw new IllegalArgumentException("invalid ignore mutation");
                    }
                }
                case TRANSLATION -> {
                    if (target != null || ignored != null || (!languageSpecified && translationEnabled == null)) {
                        throw new IllegalArgumentException("invalid translation mutation");
                    }
                    if (languageSpecified && language != null) {
                        language = LanguageTag.parse(language)
                                .orElseThrow(() -> new IllegalArgumentException("invalid translation language")).value();
                    }
                }
                case ADMIN_TRANSLATION_ENABLE_ALL -> {
                    if (target != null || ignored != null || languageSpecified || language != null
                            || translationEnabled != null) {
                        throw new IllegalArgumentException("invalid bulk translation mutation");
                    }
                }
            }
        }

        public Mutation(UUID owner, UUID target, boolean ignored) {
            this(owner, MutationKind.IGNORE, target, ignored, false, null, null);
        }

        public static Mutation adminIgnore(UUID owner, UUID target, boolean ignored) {
            return new Mutation(owner, MutationKind.ADMIN_IGNORE, target, ignored, false, null, null);
        }

        public static Mutation translation(UUID owner, String language, Boolean enabled) {
            return new Mutation(owner, MutationKind.TRANSLATION, null, null, language != null, language, enabled);
        }

        public static Mutation translationLanguage(UUID owner, String language) {
            return new Mutation(owner, MutationKind.TRANSLATION, null, null, true, language, null);
        }

        public static Mutation translationEnabled(UUID owner, boolean enabled) {
            return new Mutation(owner, MutationKind.TRANSLATION, null, null, false, null, enabled);
        }

        public static Mutation adminTranslationEnableAll(UUID actor) {
            return new Mutation(actor, MutationKind.ADMIN_TRANSLATION_ENABLE_ALL, null, null, false, null, null);
        }
    }

    public byte[] encodeRequest(UUID owner) {
        if (owner == null) throw new IllegalArgumentException("missing preference owner");
        return write(out -> { out.writeByte(VERSION); uuid(out, owner); });
    }

    public UUID decodeRequest(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            UUID owner = uuid(in);
            end(in);
            return owner;
        });
    }

    public byte[] encodePreferences(Preferences preferences) {
        if (preferences == null) throw new IllegalArgumentException("missing player preferences");
        return write(out -> {
            out.writeByte(VERSION);
            uuid(out, preferences.owner());
            uuids(out, preferences.ignoredPlayers());
            uuids(out, preferences.adminIgnoredPlayers());
            nullableString(out, preferences.translationLanguage(), MAX_LANGUAGE_BYTES);
            out.writeBoolean(preferences.translationEnabled());
        });
    }

    public Preferences decodePreferences(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            UUID owner = uuid(in);
            Set<UUID> ignored = uuids(in);
            Set<UUID> adminIgnored = uuids(in);
            String language = nullableString(in, MAX_LANGUAGE_BYTES);
            boolean translationEnabled = in.readBoolean();
            end(in);
            try {
                return new Preferences(owner, ignored, adminIgnored, language, translationEnabled);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("invalid player preference values", invalid);
            }
        });
    }

    public byte[] encodeMutation(Mutation mutation) {
        if (mutation == null) throw new IllegalArgumentException("missing preference mutation");
        return write(out -> {
            out.writeByte(VERSION);
            out.writeByte(mutation.kind().ordinal());
            uuid(out, mutation.owner());
            switch (mutation.kind()) {
                case IGNORE, ADMIN_IGNORE -> {
                    uuid(out, mutation.target());
                    out.writeBoolean(mutation.ignored());
                }
                case TRANSLATION -> {
                    out.writeBoolean(mutation.languageSpecified());
                    if (mutation.languageSpecified()) nullableString(out, mutation.language(), MAX_LANGUAGE_BYTES);
                    out.writeBoolean(mutation.translationEnabled() != null);
                    if (mutation.translationEnabled() != null) out.writeBoolean(mutation.translationEnabled());
                }
                case ADMIN_TRANSLATION_ENABLE_ALL -> { }
            }
        });
    }

    public Mutation decodeMutation(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            int kindCode = in.readUnsignedByte();
            if (kindCode >= MutationKind.values().length) throw new IOException("unknown preference mutation kind");
            MutationKind kind = MutationKind.values()[kindCode];
            UUID owner = uuid(in);
            Mutation result;
            if (kind == MutationKind.IGNORE || kind == MutationKind.ADMIN_IGNORE) {
                UUID target = uuid(in);
                boolean ignored = in.readBoolean();
                result = new Mutation(owner, kind, target, ignored, false, null, null);
            } else if (kind == MutationKind.TRANSLATION) {
                boolean languageSpecified = in.readBoolean();
                String language = languageSpecified ? nullableString(in, MAX_LANGUAGE_BYTES) : null;
                Boolean enabled = in.readBoolean() ? in.readBoolean() : null;
                result = new Mutation(owner, kind, null, null, languageSpecified, language, enabled);
            } else {
                result = new Mutation(owner, kind, null, null, false, null, null);
            }
            end(in);
            return result;
        });
    }

    public byte[] encodeState(State state) {
        if (state == null) throw new IllegalArgumentException("missing player preference state");
        byte[] status = state.status().getBytes(StandardCharsets.UTF_8);
        return write(out -> {
            out.writeByte(VERSION);
            out.writeByte(status.length);
            out.write(status);
            out.write(encodePreferences(state.preferences()));
        });
    }

    public State decodeState(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            int length = in.readUnsignedByte();
            if (length == 0 || length > 32) throw new IOException("invalid preference status length");
            byte[] statusBytes = in.readNBytes(length);
            if (statusBytes.length != length) throw new IOException("truncated preference status");
            String status = new String(statusBytes, StandardCharsets.UTF_8);
            byte[] preferences = in.readAllBytes();
            return new State(status, decodePreferences(preferences));
        });
    }

    private static void version(DataInputStream in) throws IOException {
        if (in.readUnsignedByte() != VERSION) throw new IOException("unknown player preference payload version");
    }

    private static void uuids(DataOutputStream out, Set<UUID> values) throws IOException {
        out.writeShort(values.size());
        for (UUID value : values.stream().sorted().toList()) uuid(out, value);
    }

    private static Set<UUID> uuids(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        if (count > MAX_IGNORED_PLAYERS) throw new IOException("too many ignored players");
        LinkedHashSet<UUID> values = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            if (!values.add(uuid(in))) throw new IOException("duplicate ignored player");
        }
        return Set.copyOf(values);
    }

    private static void nullableString(DataOutputStream out, String value, int maxBytes) throws IOException {
        if (value == null) {
            out.writeShort(0xffff);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > maxBytes) throw new IOException("invalid preference string length");
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static String nullableString(DataInputStream in, int maxBytes) throws IOException {
        int length = in.readUnsignedShort();
        if (length == 0xffff) return null;
        if (length == 0 || length > maxBytes) throw new IOException("invalid preference string length");
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) throw new IOException("truncated preference string");
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void uuid(DataOutputStream out, UUID value) throws IOException {
        out.writeLong(value.getMostSignificantBits());
        out.writeLong(value.getLeastSignificantBits());
    }

    private static UUID uuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    private static void end(DataInputStream in) throws IOException {
        if (in.available() != 0) throw new IOException("trailing player preference data");
    }

    private static byte[] write(IoWriter writer) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            writer.write(out);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static <T> T read(byte[] payload, IoReader<T> reader) throws IOException {
        if (payload == null || payload.length > 40_000) throw new IOException("invalid player preference payload size");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            return reader.read(in);
        }
    }

    @FunctionalInterface private interface IoWriter { void write(DataOutputStream out) throws IOException; }
    @FunctionalInterface private interface IoReader<T> { T read(DataInputStream in) throws IOException; }
}
