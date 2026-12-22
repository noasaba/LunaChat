package com.github.ucchyocean.lunachat.core.network;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.ChannelId;
import com.github.ucchyocean.lunachat.api.MessageAuthor;
import com.github.ucchyocean.lunachat.api.MessageOrigin;
import com.github.ucchyocean.lunachat.api.OriginKind;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RoutedMessageCodecTest {
    @Test void roundTripsAcceptedMessageAndSourceLanguage() throws Exception {
        Instant now = Instant.parse("2026-10-01T00:00:00Z");
        AcceptedMessage message = new AcceptedMessage(UUID.randomUUID(), ChannelId.random(), "global",
                new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", "source-message"),
                new MessageAuthor.Player(UUID.randomUUID(), "Alice", "Alice"), "paper-a", "こんにちは",
                now, now.plusSeconds(30));
        RoutedMessageCodec codec = new RoutedMessageCodec();
        var decoded = codec.decode(codec.encode(new RoutedMessageCodec.RoutedMessage(message, "ja_jp",
                Map.of("ja", "こんにちは"))));
        assertEquals(message, decoded.message());
        assertEquals("ja-JP", decoded.sourceLanguage());
        assertEquals(Map.of("ja", "こんにちは"), decoded.translations());
    }

    @Test void readsLegacyRoutedEnvelopeWithoutTranslations() throws Exception {
        Instant now = Instant.parse("2026-10-01T00:00:00Z");
        AcceptedMessage message = new AcceptedMessage(UUID.randomUUID(), ChannelId.random(), "global",
                new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", "source-message"),
                new MessageAuthor.Player(UUID.randomUUID(), "Alice", "Alice"), "paper-a", "hello",
                now, now.plusSeconds(30));
        RoutedMessageCodec codec = new RoutedMessageCodec();
        var decoded = codec.decode(codec.encodeLegacy(new RoutedMessageCodec.RoutedMessage(message, "en")));
        assertEquals(message, decoded.message());
        assertEquals("en", decoded.sourceLanguage());
        assertTrue(decoded.translations().isEmpty());
    }

    @Test void rejectsUnknownEnvelopeVersion() {
        assertThrows(java.io.IOException.class,
                () -> new RoutedMessageCodec().decode(new byte[] {2, 0, 0, 0}));
    }
}
