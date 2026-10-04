package com.github.ucchyocean.lunachat.core.network;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/** Bounded wire representation for a player's network-wide ignore list. */
public final class PlayerPreferencesCodec {
    public static final int MAX_IGNORED_PLAYERS = 1024;
    private static final int VERSION = 1;

    public record Preferences(UUID owner, Set<UUID> ignoredPlayers) {
        public Preferences {
            if (owner == null || ignoredPlayers == null || ignoredPlayers.size() > MAX_IGNORED_PLAYERS) {
                throw new IllegalArgumentException("invalid player preferences");
            }
            ignoredPlayers = Set.copyOf(ignoredPlayers);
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

    public record Mutation(UUID owner, UUID target, boolean ignored) {
        public Mutation {
            if (owner == null || target == null) throw new IllegalArgumentException("invalid preference mutation");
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
            out.writeShort(preferences.ignoredPlayers().size());
            for (UUID ignored : preferences.ignoredPlayers().stream().sorted().toList()) uuid(out, ignored);
        });
    }

    public Preferences decodePreferences(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            UUID owner = uuid(in);
            int count = in.readUnsignedShort();
            if (count > MAX_IGNORED_PLAYERS) throw new IOException("too many ignored players");
            LinkedHashSet<UUID> ignored = new LinkedHashSet<>();
            for (int i = 0; i < count; i++) {
                if (!ignored.add(uuid(in))) throw new IOException("duplicate ignored player");
            }
            end(in);
            return new Preferences(owner, ignored);
        });
    }

    public byte[] encodeMutation(Mutation mutation) {
        if (mutation == null) throw new IllegalArgumentException("missing preference mutation");
        return write(out -> {
            out.writeByte(VERSION);
            uuid(out, mutation.owner());
            uuid(out, mutation.target());
            out.writeBoolean(mutation.ignored());
        });
    }

    public Mutation decodeMutation(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            UUID owner = uuid(in);
            UUID target = uuid(in);
            boolean ignored = in.readBoolean();
            end(in);
            return new Mutation(owner, target, ignored);
        });
    }

    public byte[] encodeState(State state) {
        if (state == null) throw new IllegalArgumentException("missing preference state");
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
            String status = new String(in.readNBytes(length), StandardCharsets.UTF_8);
            byte[] preferences = in.readAllBytes();
            return new State(status, decodePreferences(preferences));
        });
    }

    private static void version(DataInputStream in) throws IOException {
        if (in.readUnsignedByte() != VERSION) throw new IOException("unknown player preference payload version");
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
