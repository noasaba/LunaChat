package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Network-only envelope for an accepted message and its snapshotted source locale. */
public final class RoutedMessageCodec {
    public record RoutedMessage(AcceptedMessage message, String sourceLanguage) {}

    private final AcceptedMessageCodec messages = new AcceptedMessageCodec();

    public byte[] encode(RoutedMessage value) {
        byte[] encoded = messages.encode(value.message());
        String language = value.sourceLanguage() == null ? "" : value.sourceLanguage();
        byte[] locale = language.getBytes(StandardCharsets.UTF_8);
        if (locale.length > 35) throw new IllegalArgumentException("source language too long");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(1);
            out.writeShort(encoded.length);
            out.write(encoded);
            out.writeByte(locale.length);
            out.write(locale);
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
        if (in.readUnsignedByte() != 1) throw new IOException("unknown routed message payload version");
        int length = in.readUnsignedShort();
        if (length < 1 || length > in.available()) throw new IOException("invalid accepted message length");
        AcceptedMessage message = messages.decode(in.readNBytes(length));
        int localeLength = in.readUnsignedByte();
        if (localeLength > 35 || localeLength > in.available()) throw new IOException("invalid source language length");
        String sourceLanguage = new String(in.readNBytes(localeLength), StandardCharsets.UTF_8);
        if (in.available() != 0) throw new IOException("trailing routed message payload");
        return new RoutedMessage(message, sourceLanguage);
    }
}
