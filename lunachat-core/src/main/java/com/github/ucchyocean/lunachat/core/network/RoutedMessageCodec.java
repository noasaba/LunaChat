package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.AcceptedMessageContext;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Network-only envelope for an accepted message and its language metadata. */
public final class RoutedMessageCodec {
    public record RoutedMessage(AcceptedMessage message, String sourceLanguage, Map<String, String> translations) {
        public RoutedMessage {
            AcceptedMessageContext context = new AcceptedMessageContext(message, sourceLanguage, translations);
            message = context.message();
            sourceLanguage = context.sourceLanguage();
            translations = context.translations();
        }

        public RoutedMessage(AcceptedMessage message, String sourceLanguage) {
            this(message, sourceLanguage, Map.of());
        }
    }

    private final AcceptedMessageCodec messages = new AcceptedMessageCodec();

    public byte[] encode(RoutedMessage value) {
        return encode(value, true);
    }

    /** Encodes the wire-13 envelope for compatibility diagnostics and fixtures. */
    public byte[] encodeLegacy(RoutedMessage value) {
        return encode(value, false);
    }

    private byte[] encode(RoutedMessage value, boolean includeTranslations) {
        byte[] encoded = messages.encode(value.message());
        String language = value.sourceLanguage() == null ? "" : value.sourceLanguage();
        byte[] locale = language.getBytes(StandardCharsets.UTF_8);
        if (locale.length > 35) throw new IllegalArgumentException("source language too long");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(includeTranslations ? 2 : 1);
            out.writeShort(encoded.length);
            out.write(encoded);
            out.writeByte(locale.length);
            out.write(locale);
            if (includeTranslations) {
                if (value.translations().size() > 8) throw new IllegalArgumentException("too many translated variants");
                out.writeByte(value.translations().size());
                for (Map.Entry<String, String> entry : value.translations().entrySet()) {
                    byte[] target = entry.getKey().getBytes(StandardCharsets.UTF_8);
                    byte[] text = entry.getValue().getBytes(StandardCharsets.UTF_8);
                    if (target.length == 0 || target.length > 35 || text.length > 32767) {
                        throw new IllegalArgumentException("invalid translated variant size");
                    }
                    out.writeByte(target.length);
                    out.write(target);
                    out.writeShort(text.length);
                    out.write(text);
                }
            }
            out.flush();
            if (bytes.size() > 65535) throw new IllegalArgumentException("routed message exceeds frame limit");
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public RoutedMessage decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length < 4 || encoded.length > 65535) {
            throw new IOException("invalid routed message payload length");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(encoded));
        int version = in.readUnsignedByte();
        if (version != 1 && version != 2) throw new IOException("unknown routed message payload version");
        int length = in.readUnsignedShort();
        if (length < 1 || length > in.available()) throw new IOException("invalid accepted message length");
        AcceptedMessage message = messages.decode(in.readNBytes(length));
        int localeLength = in.readUnsignedByte();
        if (localeLength > 35 || localeLength > in.available()) throw new IOException("invalid source language length");
        String sourceLanguage = new String(in.readNBytes(localeLength), StandardCharsets.UTF_8);
        Map<String, String> translations = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (version == 2) {
            int count = in.readUnsignedByte();
            if (count > 8) throw new IOException("too many translated variants");
            for (int i = 0; i < count; i++) {
                int targetLength = in.readUnsignedByte();
                if (targetLength < 1 || targetLength > 35 || targetLength > in.available()) {
                    throw new IOException("invalid translation target language length");
                }
                String target = new String(in.readNBytes(targetLength), StandardCharsets.UTF_8);
                int textLength = in.readUnsignedShort();
                if (textLength < 1 || textLength > in.available()) {
                    throw new IOException("invalid translated text length");
                }
                String text = new String(in.readNBytes(textLength), StandardCharsets.UTF_8);
                if (translations.putIfAbsent(target, text) != null) {
                    throw new IOException("duplicate translation target language");
                }
            }
        }
        if (in.available() != 0) throw new IOException("trailing routed message payload");
        try {
            return new RoutedMessage(message, sourceLanguage, translations);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid routed message language metadata", invalid);
        }
    }
}
