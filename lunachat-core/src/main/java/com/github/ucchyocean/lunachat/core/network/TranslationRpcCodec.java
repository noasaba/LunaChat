package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationResult;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.util.UUID;

/** Bounded payload codec for Paper-to-Velocity translation requests and results. */
public final class TranslationRpcCodec {
    public static final int MAX_TEXT_CODE_POINTS = 4096;
    public static final int MAX_TEXT_BYTES = MAX_TEXT_CODE_POINTS * 4;
    private static final int MAX_LANGUAGE_BYTES = 35;

    public record Request(UUID recipient, String channelId, String text, String sourceLanguage, String targetLanguage) {
        public Request {
            channelId = channelId == null ? "" : channelId.strip();
            if ((recipient == null) == channelId.isEmpty()) {
                throw new IllegalArgumentException("translation request must specify either recipient or channel");
            }
            if (!channelId.isEmpty()) {
                try { com.github.ucchyocean.lunachat.api.ChannelId ignored = new com.github.ucchyocean.lunachat.api.ChannelId(channelId); }
                catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("invalid translation channel", invalid); }
            }
            if (text == null || text.isBlank() || text.codePointCount(0, text.length()) > MAX_TEXT_CODE_POINTS
                    || text.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_BYTES) {
                throw new IllegalArgumentException("translation text is empty or too long");
            }
            sourceLanguage = canonicalOptional(sourceLanguage, "source language");
            targetLanguage = canonicalRequired(targetLanguage, "target language");
        }
    }

    public byte[] encodeRequest(Request request) {
        if (request == null) throw new IllegalArgumentException("missing translation request");
        return write(out -> {
            out.writeByte(1);
            out.writeBoolean(request.recipient() != null);
            if (request.recipient() != null) {
                out.writeLong(request.recipient().getMostSignificantBits());
                out.writeLong(request.recipient().getLeastSignificantBits());
            }
            string(out, request.channelId(), 36);
            string(out, request.sourceLanguage(), MAX_LANGUAGE_BYTES);
            string(out, request.targetLanguage(), MAX_LANGUAGE_BYTES);
            string(out, request.text(), MAX_TEXT_BYTES);
        });
    }

    public Request decodeRequest(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            UUID recipient = in.readBoolean() ? new UUID(in.readLong(), in.readLong()) : null;
            String channelId = string(in, 36);
            String source = string(in, MAX_LANGUAGE_BYTES);
            String target = string(in, MAX_LANGUAGE_BYTES);
            String text = string(in, MAX_TEXT_BYTES);
            end(in);
            try {
                return new Request(recipient, channelId, text, source, target);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("invalid translation request", invalid);
            }
        });
    }

    public byte[] encodeResult(TranslationResult result) {
        if (result == null) throw new IllegalArgumentException("missing translation result");
        byte[] text = result.text().getBytes(StandardCharsets.UTF_8);
        if (text.length == 0 || text.length > MAX_TEXT_BYTES
                || result.text().codePointCount(0, result.text().length()) > MAX_TEXT_CODE_POINTS) {
            throw new IllegalArgumentException("translation result is empty or too long");
        }
        return write(out -> {
            out.writeByte(1);
            out.writeByte(result.status().ordinal());
            out.writeShort(text.length);
            out.write(text);
        });
    }

    public TranslationResult decodeResult(byte[] payload) throws IOException {
        return read(payload, in -> {
            version(in);
            int statusValue = in.readUnsignedByte();
            TranslationResult.Status[] statuses = TranslationResult.Status.values();
            if (statusValue >= statuses.length) throw new IOException("unknown translation result status");
            int length = in.readUnsignedShort();
            if (length == 0 || length > MAX_TEXT_BYTES || length > in.available()) {
                throw new IOException("invalid translation result length");
            }
            String text = new String(in.readNBytes(length), StandardCharsets.UTF_8);
            if (text.codePointCount(0, text.length()) > MAX_TEXT_CODE_POINTS) {
                throw new IOException("translation result is too long");
            }
            end(in);
            return new TranslationResult(text, statuses[statusValue]);
        });
    }

    private static String canonicalOptional(String value, String field) {
        if (value == null || value.isBlank()) return "";
        return canonicalRequired(value, field);
    }

    private static String canonicalRequired(String value, String field) {
        LanguageTag language = LanguageTag.parse(value).orElseThrow(() ->
                new IllegalArgumentException("invalid " + field));
        if (language.value().getBytes(StandardCharsets.UTF_8).length > MAX_LANGUAGE_BYTES) {
            throw new IllegalArgumentException(field + " is too long");
        }
        return language.value();
    }

    @FunctionalInterface private interface Writer { void write(DataOutputStream out) throws IOException; }
    @FunctionalInterface private interface Reader<T> { T read(DataInputStream in) throws IOException; }

    private static byte[] write(Writer writer) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            writer.write(out);
            out.flush();
            if (bytes.size() > 65535) throw new IllegalArgumentException("translation RPC payload too large");
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static <T> T read(byte[] payload, Reader<T> reader) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > 65535) {
            throw new IOException("invalid translation RPC payload length");
        }
        return reader.read(new DataInputStream(new ByteArrayInputStream(payload)));
    }

    private static void version(DataInputStream in) throws IOException {
        if (in.readUnsignedByte() != 1) throw new IOException("unknown translation RPC payload version");
    }

    private static void string(DataOutputStream out, String value, int maximumBytes) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maximumBytes) throw new IllegalArgumentException("translation RPC string too long");
        out.writeShort(bytes.length);
        out.write(bytes);
    }

    private static String string(DataInputStream in, int maximumBytes) throws IOException {
        int length = in.readUnsignedShort();
        if (length > maximumBytes || length > in.available()) throw new IOException("invalid translation RPC string length");
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(in.readNBytes(length))).toString();
        } catch (java.nio.charset.CharacterCodingException malformed) {
            throw new IOException("invalid UTF-8 in translation RPC", malformed);
        }
    }

    private static void end(DataInputStream in) throws IOException {
        if (in.available() != 0) throw new IOException("trailing translation RPC data");
    }
}
