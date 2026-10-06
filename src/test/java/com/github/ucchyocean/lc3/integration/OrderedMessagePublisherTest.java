package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.ChannelId;
import com.github.ucchyocean.lunachat.api.MessageAuthor;
import com.github.ucchyocean.lunachat.api.MessageOrigin;
import com.github.ucchyocean.lunachat.api.OriginKind;
import org.junit.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;

public class OrderedMessagePublisherTest {
    private static final Instant CREATED = Instant.parse("2026-10-05T00:00:00Z");

    @Test public void laterTranslationCannotOvertakeEarlierMessage() {
        List<OrderedMessagePublisher.OutboundMessage> delivered = new ArrayList<>();
        OrderedMessagePublisher publisher = new OrderedMessagePublisher(4, delivered::add, ignored -> fail(ignored));
        var channel = ChannelId.random();
        AcceptedMessage first = message("first", channel);
        AcceptedMessage second = message("second", channel);
        var firstSlot = publisher.reserve(first, "en", true);
        var secondSlot = publisher.reserve(second, "en", true);

        publisher.complete(secondSlot, Map.of("ja", "二番目"));
        assertTrue("second message waits for the earlier reservation", delivered.isEmpty());

        publisher.complete(firstSlot, Map.of("ja", "一番目"));
        assertEquals(List.of(first, second), delivered.stream()
                .map(OrderedMessagePublisher.OutboundMessage::message).toList());
        assertEquals(List.of("一番目", "二番目"), delivered.stream()
                .map(item -> item.translations().get("ja")).toList());
        assertEquals(0, publisher.pendingCount());
    }

    @Test public void translationWaitInOneChannelDoesNotBlockAnotherChannel() {
        List<OrderedMessagePublisher.OutboundMessage> delivered = new ArrayList<>();
        OrderedMessagePublisher publisher = new OrderedMessagePublisher(4, delivered::add, ignored -> fail(ignored));
        AcceptedMessage waiting = message("waiting", ChannelId.random());
        AcceptedMessage independent = message("independent", ChannelId.random());
        var waitingSlot = publisher.reserve(waiting, "en", true);
        var independentSlot = publisher.reserve(independent, "en", true);

        publisher.complete(independentSlot, Map.of("ja", "独立"));

        assertEquals("a different channel may progress while this channel waits", List.of(independent),
                delivered.stream().map(OrderedMessagePublisher.OutboundMessage::message).toList());
        assertEquals(1, publisher.pendingCount());
        publisher.fail(waitingSlot);
        assertEquals(List.of(independent, waiting), delivered.stream()
                .map(OrderedMessagePublisher.OutboundMessage::message).toList());
    }

    @Test public void oversizedTranslationIsDiscardedAndOriginalMessageStillPublishesOnce() {
        List<OrderedMessagePublisher.OutboundMessage> delivered = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        OrderedMessagePublisher publisher = new OrderedMessagePublisher(2, delivered::add, warnings::add);
        AcceptedMessage original = message("original");
        var slot = publisher.reserve(original, "en", false);

        publisher.complete(slot, Map.of("ja", "x".repeat(8193)));

        assertEquals(1, delivered.size());
        assertSame(original, delivered.getFirst().message());
        assertTrue(delivered.getFirst().translations().isEmpty());
        assertTrue(warnings.stream().anyMatch(warning -> warning.contains("invalid external translation metadata")));
    }

    @Test public void largeUnicodeTranslationWithinCharacterLimitIsPreserved() {
        List<OrderedMessagePublisher.OutboundMessage> delivered = new ArrayList<>();
        OrderedMessagePublisher publisher = new OrderedMessagePublisher(2, delivered::add, ignored -> fail(ignored));
        AcceptedMessage original = message("original-unicode");
        var slot = publisher.reserve(original, "en", true);
        String unicode = "😀".repeat(4096);

        publisher.complete(slot, Map.of("ja", unicode));

        assertEquals(1, delivered.size());
        assertSame(original, delivered.getFirst().message());
        assertEquals(unicode, delivered.getFirst().translations().get("ja"));
    }

    @Test public void providerFailureReleasesTheOrderSlotWithOriginalMessage() {
        List<OrderedMessagePublisher.OutboundMessage> delivered = new ArrayList<>();
        OrderedMessagePublisher publisher = new OrderedMessagePublisher(2, delivered::add, ignored -> fail(ignored));
        AcceptedMessage original = message("provider-failed");
        var slot = publisher.reserve(original, "en", true);

        publisher.fail(slot);

        assertEquals(1, delivered.size());
        assertSame(original, delivered.getFirst().message());
        assertTrue(delivered.getFirst().translations().isEmpty());
    }

    @Test public void queueCapacityBoundsUnfinishedTranslations() {
        List<OrderedMessagePublisher.OutboundMessage> delivered = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        OrderedMessagePublisher publisher = new OrderedMessagePublisher(1, delivered::add, warnings::add);
        AcceptedMessage firstMessage = message("first");
        AcceptedMessage overflowMessage = message("overflow");
        var first = publisher.reserve(firstMessage, "en", true);

        assertNotNull(first);
        assertNull("full order queue rejects additional reservations",
                publisher.reserve(overflowMessage, "en", true));
        assertTrue("overflow still publishes original immediately",
                publisher.publishOriginalOnSaturation(overflowMessage, "en", true));
        assertEquals(1, delivered.size());
        assertSame(overflowMessage, delivered.getFirst().message());
        assertTrue(delivered.getFirst().translations().isEmpty());
        assertEquals(1, publisher.pendingCount());
        assertTrue(warnings.stream().anyMatch(warning -> warning.contains("may overtake")));

        publisher.fail(first);
        assertEquals(List.of(overflowMessage, firstMessage), delivered.stream()
                .map(OrderedMessagePublisher.OutboundMessage::message).toList());
        assertEquals(0, publisher.pendingCount());
    }

    @Test public void shutdownFlushesPendingMessagesAsOriginalAndIgnoresLateTranslation() {
        List<OrderedMessagePublisher.OutboundMessage> delivered = new ArrayList<>();
        OrderedMessagePublisher publisher = new OrderedMessagePublisher(2, delivered::add, ignored -> fail(ignored));
        AcceptedMessage original = message("pending");
        var slot = publisher.reserve(original, "en", true);

        publisher.close();
        publisher.complete(slot, Map.of("ja", "late"));

        assertEquals(1, delivered.size());
        assertSame(original, delivered.getFirst().message());
        assertTrue(delivered.getFirst().translations().isEmpty());
        assertNull(publisher.reserve(message("after-close"), "en", true));
        assertEquals(0, publisher.pendingCount());
    }

    private static AcceptedMessage message(String content) {
        return message(content, ChannelId.random());
    }

    private static AcceptedMessage message(String content, ChannelId channelId) {
        return new AcceptedMessage(UUID.randomUUID(), channelId, "global",
                new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", "paper-1"),
                new MessageAuthor.System("test"), "paper-1", content,
                CREATED, CREATED.plusSeconds(60));
    }
}
