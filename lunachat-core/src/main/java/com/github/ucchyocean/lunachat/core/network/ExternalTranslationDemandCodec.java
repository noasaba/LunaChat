package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.api.ChannelId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Bounded authenticated snapshot of channels with external translation consumers. */
public final class ExternalTranslationDemandCodec {
    private static final int VERSION = 1;
    private static final int MAX_CHANNELS = 1000;
    private static final int MAX_LANGUAGES_PER_CHANNEL = 8;
    private static final int MAX_LANGUAGE_BYTES = 63;
    private static final int MAX_PAYLOAD_BYTES = 32_768;

    public byte[] encode(Map<ChannelId, Set<String>> demands) {
        if (demands.size() > MAX_CHANNELS) throw new IllegalArgumentException("too many demanded channels");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(VERSION);
            out.writeShort(demands.size());
            demands.entrySet().stream().sorted(Map.Entry.comparingByKey(java.util.Comparator.comparing(ChannelId::value)))
                    .forEach(entry -> {
                        try {
                            UUID id = UUID.fromString(entry.getKey().value());
                            out.writeLong(id.getMostSignificantBits());
                            out.writeLong(id.getLeastSignificantBits());
                            if (entry.getValue().size() > MAX_LANGUAGES_PER_CHANNEL) {
                                throw new IllegalArgumentException("too many demanded languages");
                            }
                            out.writeByte(entry.getValue().size());
                            for (String language : entry.getValue().stream().sorted().toList()) writeLanguage(out, language);
                        } catch (IOException impossible) { throw new java.io.UncheckedIOException(impossible); }
                    });
            if (bytes.size() > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("translation demand state too large");
            return bytes.toByteArray();
        } catch (java.io.UncheckedIOException impossible) {
            throw new IllegalStateException(impossible.getCause());
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public Map<ChannelId, Set<String>> decode(byte[] payload) throws IOException {
        if (payload.length > MAX_PAYLOAD_BYTES) throw new IOException("translation demand state too large");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
        if (in.readUnsignedByte() != VERSION) throw new IOException("unknown translation demand state version");
        int count = in.readUnsignedShort();
        if (count > MAX_CHANNELS) throw new IOException("too many demanded channels");
        Map<ChannelId, Set<String>> result = new HashMap<>();
        for (int i = 0; i < count; i++) {
            ChannelId id = new ChannelId(new UUID(in.readLong(), in.readLong()).toString());
            int languageCount = in.readUnsignedByte();
            if (languageCount > MAX_LANGUAGES_PER_CHANNEL) throw new IOException("too many demanded languages");
            Set<String> languages = new HashSet<>();
            for (int j = 0; j < languageCount; j++) {
                String language = readLanguage(in);
                if (!languages.add(language)) throw new IOException("duplicate demanded language");
            }
            if (languages.isEmpty() || result.putIfAbsent(id, Set.copyOf(languages)) != null) {
                throw new IOException("invalid or duplicate channel demand");
            }
        }
        if (in.available() != 0) throw new IOException("trailing translation demand state");
        return Map.copyOf(result);
    }

    private static void writeLanguage(DataOutputStream out, String language) throws IOException {
        byte[] value = language.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (value.length == 0 || value.length > MAX_LANGUAGE_BYTES || !language.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("invalid demanded language");
        }
        out.writeByte(value.length);
        out.write(value);
    }

    private static String readLanguage(DataInputStream in) throws IOException {
        int length = in.readUnsignedByte();
        if (length == 0 || length > MAX_LANGUAGE_BYTES || length > in.available()) {
            throw new IOException("invalid demanded language length");
        }
        byte[] bytes = in.readNBytes(length);
        for (byte value : bytes) {
            int ch = value & 0xff;
            if (!(ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '-')) {
                throw new IOException("invalid demanded language");
            }
        }
        return new String(bytes, java.nio.charset.StandardCharsets.US_ASCII).toLowerCase(java.util.Locale.ROOT);
    }
}
