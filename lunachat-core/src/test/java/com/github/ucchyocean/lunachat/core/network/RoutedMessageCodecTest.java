package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.ChannelId;
import com.github.ucchyocean.lunachat.api.MessageAuthor;
import com.github.ucchyocean.lunachat.api.MessageOrigin;
import com.github.ucchyocean.lunachat.api.OriginKind;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RoutedMessageCodecTest {
    @Test void roundTripsAcceptedMessageAndSourceLanguage() throws Exception {
        Instant now = Instant.parse("2026-10-01T00:00:00Z");
        AcceptedMessage message = new AcceptedMessage(UUID.randomUUID(), ChannelId.random(), "global",
                new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", "source-message"),
                new MessageAuthor.Player(UUID.randomUUID(), "Alice", "Alice"), "paper-a", "こんにちは",
                now, now.plusSeconds(30));
        RoutedMessageCodec codec = new RoutedMessageCodec();
        var decoded = codec.decode(codec.encode(new RoutedMessageCodec.RoutedMessage(message, "ja_jp")));
        assertEquals(message, decoded.message());
        assertEquals("ja_jp", decoded.sourceLanguage());
    }

    @Test void rejectsUnknownEnvelopeVersion() {
        assertThrows(java.io.IOException.class,
                () -> new RoutedMessageCodec().decode(new byte[] {2, 0, 0, 0}));
    }
}
