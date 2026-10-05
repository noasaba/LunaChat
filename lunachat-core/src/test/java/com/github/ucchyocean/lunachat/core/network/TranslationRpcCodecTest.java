package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TranslationRpcCodecTest {
    private final TranslationRpcCodec codec = new TranslationRpcCodec();

    @Test
    void roundTripsRecipientAndExternalDemandRequestsAndResults() throws Exception {
        UUID recipient = UUID.randomUUID();
        var playerRequest = new TranslationRpcCodec.Request(recipient, "", "hello", "en-US", "ja");
        assertEquals(playerRequest, codec.decodeRequest(codec.encodeRequest(playerRequest)));

        String channel = com.github.ucchyocean.lunachat.api.ChannelId.random().value();
        var externalRequest = new TranslationRpcCodec.Request(null, channel, "hello", "", "ja");
        assertEquals(externalRequest, codec.decodeRequest(codec.encodeRequest(externalRequest)));

        var result = new TranslationResult("こんにちは", TranslationResult.Status.TRANSLATED);
        assertEquals(result, codec.decodeResult(codec.encodeResult(result)));
    }

    @Test
    void rejectsAmbiguousRequestsOversizeTextAndMalformedUtf8() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> new TranslationRpcCodec.Request(null, "", "hello", "en", "ja"));
        assertThrows(IllegalArgumentException.class,
                () -> new TranslationRpcCodec.Request(UUID.randomUUID(), "channel", "hello", "en", "ja"));
        assertThrows(IllegalArgumentException.class,
                () -> new TranslationRpcCodec.Request(UUID.randomUUID(), "", "x".repeat(4097), "en", "ja"));

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(1);
        out.writeBoolean(true);
        out.writeLong(0L);
        out.writeLong(1L);
        out.writeShort(0); // channel
        out.writeShort(0); // source language: auto detection
        out.writeShort(2); out.write("ja".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        out.writeShort(1); out.writeByte(0xC3); // incomplete UTF-8 sequence
        assertThrows(java.io.IOException.class, () -> codec.decodeRequest(bytes.toByteArray()));
    }
}
