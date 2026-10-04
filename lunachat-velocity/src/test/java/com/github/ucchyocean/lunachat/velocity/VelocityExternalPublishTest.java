package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.ChannelDescriptor;
import com.github.ucchyocean.lunachat.api.ChannelId;
import com.github.ucchyocean.lunachat.api.ExternalMessageIdentity;
import com.github.ucchyocean.lunachat.api.ExternalMessageRequest;
import com.github.ucchyocean.lunachat.api.MessageAuthor;
import com.github.ucchyocean.lunachat.api.MessageOrigin;
import com.github.ucchyocean.lunachat.api.OriginKind;
import com.github.ucchyocean.lunachat.api.ExternalPublishResult;
import com.github.ucchyocean.lunachat.api.PublishStatus;
import com.github.ucchyocean.lunachat.core.network.AcceptedMessageCodec;
import com.github.ucchyocean.lunachat.core.network.FrameType;
import com.github.ucchyocean.lunachat.core.network.ReplayWindow;
import com.github.ucchyocean.lunachat.core.network.SecureFrame;
import com.github.ucchyocean.lunachat.core.network.SecureFrameCodec;
import com.github.ucchyocean.lunachat.core.network.PresenceCodec;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.ChannelMessageSink;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VelocityExternalPublishTest {
    @Test void synchronizedHelloHeartbeatRefreshesStateWithoutResettingSession() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.hello("backend-a");
            harness.sent.clear();

            SecureFrame heartbeat = new SecureFrame(6, harness.session("backend-a"), harness.epoch, 3,
                    UUID.randomUUID(), null, FrameType.HELLO, Instant.now(), Instant.now().plusSeconds(30), new byte[0]);
            harness.authority.handle(harness.event("backend-a", heartbeat));

            assertEquals(1, harness.sent.stream().filter(frame -> frame.type() == FrameType.STATE).count());
            assertEquals(0, harness.sent.stream().filter(frame -> frame.type() == FrameType.READY).count());
        }
    }

    @Test void networkPresenceEventsAreDisabledInFavorOfPaperLocalMessages() throws Exception {
        try (Harness harness = new Harness(2)) {
            harness.hello("backend-a");
            harness.sent.clear();
            var presence = new PresenceCodec.Event(UUID.randomUUID(), UUID.randomUUID(), "Alice",
                    PresenceCodec.Kind.JOIN, null, "backend-b", PresenceCodec.Visibility.PUBLIC);
            harness.authority.publishPresence(presence);
            harness.authority.tick();
            var deliveries = harness.sent.stream().filter(frame -> frame.type() == FrameType.PRESENCE
                    && presence.eventId().equals(frame.logicalMessageId())).toList();
            assertEquals(0, deliveries.size());
            assertEquals(0, harness.presenceOutboxSize("backend-b"),
                    "Paper-local JOIN/QUIT is never retained for delayed replay");
            assertEquals(0, harness.presenceOutboxSize("backend-a"));
        }
    }

    @Test void paperCreatedChannelIsCanonicalAndReplicatedToEveryBackend() throws Exception {
        try (Harness harness = new Harness(2)) {
            harness.hello("backend-a");
            harness.hello("backend-b");
            harness.sent.clear();

            UUID requestId = UUID.randomUUID();
            harness.channelCreate("backend-a", "community", requestId);

            List<SecureFrame> states = harness.sent.stream().filter(frame -> frame.type() == FrameType.STATE).toList();
            assertEquals(2, states.size());
            var codec = new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec();
            ChannelDescriptor first = codec.decode(states.getFirst().payload()).channels().stream()
                    .filter(channel -> channel.name().equals("community")).findFirst().orElseThrow();
            ChannelDescriptor second = codec.decode(states.getLast().payload()).channels().stream()
                    .filter(channel -> channel.name().equals("community")).findFirst().orElseThrow();
            assertEquals(first.id(), second.id(), "all Paper replicas receive one Velocity-generated ID");
            assertEquals(first.id(), harness.authority.channels().stream()
                    .filter(channel -> channel.name().equals("community")).findFirst().orElseThrow().id());
            assertEquals("APPLIED", new String(harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.CHANNEL_CREATE_RESULT).findFirst().orElseThrow().payload(),
                    StandardCharsets.UTF_8));
            var state = states.getFirst();
            harness.authority.handle(harness.event("backend-a", new SecureFrame(6,
                    harness.session("backend-a"), harness.epoch, 5, UUID.randomUUID(), null,
                    FrameType.STATE, Instant.now(), Instant.now().plusSeconds(30), state.payload())));
            harness.sent.clear();
            harness.channelCreate("backend-a", "community", requestId);
            assertEquals("APPLIED", new String(harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.CHANNEL_CREATE_RESULT).findFirst().orElseThrow().payload(),
                    StandardCharsets.UTF_8));
            assertEquals(2, harness.authority.channels().size());
        }
    }

    @Test void emptyAuthorityCanCreateGlobalAndPersistDefaultForceSettings() throws Exception {
        Path directory = Files.createTempDirectory("lunachat-empty-authority");
        AuthorityChannelStore store = new AuthorityChannelStore(directory);
        ProxyServer proxy = proxy(ProxyServer.class, (method, args) -> method.getName().equals("getAllServers")
                ? List.of() : defaultValue(method.getReturnType()));
        try (var authority = new VelocityNetworkAuthority(proxy, LoggerFactory.getLogger("empty"), CHANNEL, store, SECRET, 32, 128)) {
            authority.createChannel("global", true);
            authority.setSettings("global", java.util.Set.of("global"));
            assertEquals("global", authority.snapshotSettings().defaultChannel());
            assertEquals(java.util.Set.of("global"), authority.snapshotSettings().forceJoinChannels());
        }
        AuthorityChannelStore reloaded = new AuthorityChannelStore(directory);
        assertEquals("global", reloaded.settings().defaultChannel());
        assertEquals("global", reloaded.snapshot().getFirst().name());
        try (var paths = Files.walk(directory)) { paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete()); }
    }
    @Test void membershipChangesReachBothBackendsAndReconnectCannotResurrectLeave() throws Exception {
        try (Harness harness = new Harness(2, 128, true)) {
            var codec = new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec();
            var key = new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.Key(
                    harness.channel.id(), UUID.randomUUID());
            harness.helloClaiming("backend-b", "");
            harness.helloClaiming("backend-a", "");
            harness.sent.clear();
            var join = new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.Change(key, true, 0);
            harness.membership("backend-a", codec.encodeChange(join));
            var states = harness.sent.stream().filter(f -> f.type() == FrameType.STATE).toList();
            assertEquals(2, states.size(), "both backend sessions receive canonical membership");
            var joined = codec.decode(states.getFirst().payload());
            assertEquals(joined, codec.decode(states.getLast().payload()));
            assertTrue(joined.members().getFirst().joined());
            harness.sent.clear();
            harness.membership("backend-b", codec.encodeChange(
                    new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.Change(
                            key, false, joined.version(key))));
            assertFalse(codec.decode(harness.sent.stream().filter(f -> f.type() == FrameType.STATE)
                    .findFirst().orElseThrow().payload()).members().getFirst().joined());
            harness.sent.clear();
            harness.membership("backend-a", codec.encodeChange(join));
            assertEquals("STALE", new String(harness.sent.stream().filter(f -> f.type() == FrameType.MEMBER_RESULT)
                    .findFirst().orElseThrow().payload(), StandardCharsets.UTF_8));
            harness.sent.clear();
            harness.reconnect("backend-b");
            var restored = codec.decode(harness.sent.stream().filter(f -> f.type() == FrameType.STATE)
                    .findFirst().orElseThrow().payload());
            assertFalse(restored.members().getFirst().joined());
        }
    }
    @Test void heartbeatKeepsCatalogSynchronizedAndExternalPublishAvailable() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.hello("backend-a");
            harness.sent.clear();
            harness.helloClaiming("backend-a", "");
            assertEquals(1, harness.sent.stream().filter(frame -> frame.type() == FrameType.STATE).count(),
                    "same-session heartbeat refreshes the Paper authority lease");
            assertEquals(0, harness.sent.stream().filter(frame -> frame.type() == FrameType.READY).count(),
                    "same-session heartbeat must not reset the catalog handshake");
            harness.sent.clear();
            ExternalMessageRequest request = new ExternalMessageRequest(harness.channel.id(),
                    new ExternalMessageIdentity("test:external", "heartbeat"),
                    new MessageAuthor.External("test:external", "user", "User"),
                    "hello", Instant.now(), Duration.ofMinutes(5));
            var result = harness.authority.runtime().messages().publishExternal(request).toCompletableFuture();
            harness.awaitDeliveries(1);
            SecureFrame delivery = harness.sent.stream().filter(f -> f.type() == FrameType.MESSAGE)
                    .findFirst().orElseThrow();
            harness.ack("backend-a", harness.messages.decode(delivery.payload()));
            assertEquals(PublishStatus.ACCEPTED, result.get(2, TimeUnit.SECONDS).status());
        }
    }

    @Test void externalPublishWaitsForColdBackendCatalogHandshake() throws Exception {
        try (Harness harness = new Harness(2)) {
            harness.hello("backend-a");
            harness.sent.clear();
            ExternalMessageRequest request = new ExternalMessageRequest(harness.channel.id(),
                    new ExternalMessageIdentity("lunabridge:discord", "cold-backend"),
                    new MessageAuthor.External("lunabridge:discord", "user", "User"),
                    "hello", Instant.now(), Duration.ofMinutes(5));
            var result = harness.authority.runtime().messages().publishExternal(request).toCompletableFuture();

            harness.awaitDeliveries(1);
            SecureFrame firstDelivery = harness.sent.stream().filter(frame -> frame.type() == FrameType.MESSAGE)
                    .findFirst().orElseThrow();
            assertEquals(1, harness.outboxSize("backend-b"),
                    "a cold backend's bounded outbox must retain the message before its catalog handshake");
            assertFalse(result.isDone());

            harness.hello("backend-b");
            harness.authority.tick();
            List<SecureFrame> deliveries = harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.MESSAGE).toList();
            assertEquals(2, deliveries.size(), "the cold backend receives the queued message after synchronization");
            assertEquals(firstDelivery.logicalMessageId(), deliveries.getLast().logicalMessageId());

            harness.ack("backend-a", harness.messages.decode(firstDelivery.payload()));
            assertEquals(PublishStatus.ACCEPTED, result.get(2, TimeUnit.SECONDS).status());
        }
    }

    @Test void authorityStatusNamesColdBackends() throws Exception {
        try (Harness harness = new Harness(2)) {
            harness.hello("backend-a");

            String status = harness.authority.statusLine();

            assertTrue(status.contains("synchronizedNodes=[backend-a]"));
            assertTrue(status.contains("unsynchronizedNodes=[backend-b]"));
        }
    }

    @Test void acceptedMinecraftMessageWaitsForColdBackendCatalogHandshake() throws Exception {
        try (Harness harness = new Harness(2)) {
            harness.hello("backend-a");
            harness.sent.clear();
            AcceptedMessage message = harness.minecraftMessage("backend-a", "hello");
            harness.message("backend-a", message);

            for (int attempt = 0; attempt < 100 && harness.outboxSize("backend-b") == 0; attempt++) {
                Thread.sleep(5L);
            }
            assertEquals(1, harness.outboxSize("backend-b"),
                    "accepted cross-backend chat must be retained until the cold backend synchronizes");

            harness.hello("backend-b");
            harness.authority.tick();
            SecureFrame delivery = harness.sent.stream().filter(frame -> frame.type() == FrameType.MESSAGE)
                    .findFirst().orElseThrow();
            assertEquals(message.messageId(), delivery.logicalMessageId());
            AcceptedMessage decoded = harness.messages.decode(delivery.payload());
            assertEquals(message.messageId(), decoded.messageId());
            assertEquals(message.content(), decoded.content());
        }
    }

    @Test void messageBeforeCatalogAckDoesNotDestroySessionAndRetryIsAccepted() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.helloClaiming("backend-a", "");
            AcceptedMessage message = harness.minecraftMessage("backend-a", "hello");
            harness.message("backend-a", message);
            assertTrue(harness.sent.stream().noneMatch(f -> f.type() == FrameType.ACK));
            harness.catalogAck("backend-a");
            harness.message("backend-a", message);
            for (int attempt = 0; attempt < 100
                    && harness.sent.stream().noneMatch(f -> f.type() == FrameType.ACK); attempt++) {
                Thread.sleep(5L);
            }
            assertTrue(harness.sent.stream().anyMatch(f -> f.type() == FrameType.ACK
                    && message.messageId().equals(f.logicalMessageId())));
        }
    }

    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final ChannelIdentifier CHANNEL = proxy(ChannelIdentifier.class,
            (method, args) -> method.getName().equals("getId") ? "lunachat:network_v6" : defaultValue(method.getReturnType()));

    @Test void authorityAssignsIdentityFromActualVelocityConnection() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.helloClaiming("backend-a", "spoofed-name");

            SecureFrame ready = harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.READY).findFirst().orElseThrow();
            assertEquals("backend-a", new String(ready.payload(), StandardCharsets.UTF_8));
        }
    }

    @Test void configuredCatalogIsSentBeforeAnEdgeCanReceiveMessages() throws Exception {
        try (Harness harness = new Harness(1)) {
            // This models a Paper that connected before completing catalog sync.
            harness.helloClaiming("backend-a", "");
            SecureFrame state = harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.STATE).findFirst().orElseThrow();
            assertEquals(List.of(harness.channel), new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec()
                    .decode(state.payload()).channels());

            ExternalMessageRequest request = new ExternalMessageRequest(harness.channel.id(),
                    new ExternalMessageIdentity("lunabridge:discord", "before-catalog"),
                    new MessageAuthor.External("lunabridge:discord", "user", "User"),
                    "hello", Instant.now(), Duration.ofMinutes(5));
            ExternalPublishResult result = harness.authority.runtime().messages()
                    .publishExternal(request).toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(PublishStatus.UNAVAILABLE, result.status());
            assertTrue(harness.sent.stream().noneMatch(frame -> frame.type() == FrameType.MESSAGE));
        }
    }

    @Test void divergentPaperStateCannotReplaceCanonicalCatalogAndReconnectGetsCanonicalId() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.hello("backend-a");
            ChannelDescriptor divergent = new ChannelDescriptor(ChannelId.random(), "global", java.util.Set.of(), true);
            harness.catalogAck("backend-a", List.of(divergent), 3, harness.epoch);

            // A rejected edge session cannot mutate Velocity's persisted/catalog API state.
            assertEquals(harness.channel.id(), harness.authority.runtime().channels()
                    .findByNameOrAlias("global").orElseThrow().id());

            harness.sent.clear();
            harness.reconnect("backend-a");
            SecureFrame state = harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.STATE).findFirst().orElseThrow();
            assertEquals(harness.channel.id(), new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec()
                    .decode(state.payload()).channels().getFirst().id());
        }
    }

    @Test void externalPublishCompletesAfterCanonicalPaperAcksAndSuppressesRetry() throws Exception {
        try (Harness harness = new Harness(2)) {
            harness.hello("backend-a");
            harness.hello("backend-b");
            harness.sent.clear();

            Instant created = Instant.now();
            AtomicReference<AcceptedMessage> observed = new AtomicReference<>();
            CountDownLatch observation = new CountDownLatch(1);
            harness.authority.runtime().messages().observeAcceptedMessages(message -> {
                observed.set(message);
                observation.countDown();
            });
            ExternalMessageRequest request = new ExternalMessageRequest(harness.channel.id(),
                    new ExternalMessageIdentity("lunabridge:discord", "discord-42"),
                    new MessageAuthor.External("lunabridge:discord", "user-7", "Noa"),
                    "aaaa", created, Duration.ofMinutes(5));
            CompletableFuture<ExternalPublishResult> result = harness.authority.runtime().messages()
                    .publishExternal(request).toCompletableFuture();
            assertFalse(result.isDone(), "outbox admission must not complete publish");

            harness.awaitDeliveries(2);
            List<SecureFrame> deliveries = harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.MESSAGE).toList();
            assertEquals(2, deliveries.size());
            AcceptedMessage first = harness.messages.decode(deliveries.get(0).payload());
            AcceptedMessage second = harness.messages.decode(deliveries.get(1).payload());
            assertEquals(first, second, "all backend deliveries use one canonical identity");
            assertEquals(Instant.ofEpochMilli(created.toEpochMilli()), first.createdAt());
            assertEquals(Instant.ofEpochMilli(request.createdAt().plus(request.requestedLifetime()).toEpochMilli()),
                    first.expiresAt());
            assertEquals(request.identity().namespace(), first.origin().namespace());
            assertEquals(request.identity().value(), first.origin().sourceMessageId());
            assertEquals(request.author(), first.author());
            assertEquals("velocity", first.sourceServerId());

            AcceptedMessage renderedByPaper = new AcceptedMessage(first.messageId(), first.channelId(),
                    first.channelName(), first.origin(), first.author(), first.sourceServerId(),
                    "aaaa-rendered-by-paper", first.createdAt(), first.expiresAt());
            harness.ack("backend-a", renderedByPaper);
            assertTrue(result.isDone(), "one Paper acceptance ACK completes external publish");
            assertEquals(PublishStatus.ACCEPTED, result.get().status(), result.get().toString());
            assertEquals(first.messageId(), result.get().messageId());
            assertTrue(observation.await(2, TimeUnit.SECONDS));
            assertEquals("aaaa-rendered-by-paper", observed.get().content(),
                    "authority observers receive Paper-finalized content");

            harness.ack("backend-b", second);
            harness.sent.clear();
            harness.authority.tick();
            assertTrue(harness.sent.stream().noneMatch(frame -> frame.type() == FrameType.MESSAGE),
                    "ACKed logical messages are not retried");
        }
    }

    @Test void receiptCapacityDoesNotAcknowledgeOrLoseNewMessages() throws Exception {
        try (Harness harness = new Harness(1, 4)) {
            harness.hello("backend-a");
            harness.sent.clear();
            harness.fillInboundReceipts(4);
            AcceptedMessage second = harness.minecraftMessage("backend-a", "second");
            harness.message("backend-a", second);
            Thread.sleep(100L);
            assertTrue(harness.sent.stream().noneMatch(frame -> frame.type() == FrameType.ACK),
                    "a full authority must leave the source message retryable");
        }
    }

    @Test void invalidAcknowledgementDoesNotRemoveRetryState() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.hello("backend-a");
            harness.sent.clear();
            ExternalMessageRequest request = new ExternalMessageRequest(harness.channel.id(),
                    new ExternalMessageIdentity("lunabridge:discord", "invalid-ack"),
                    new MessageAuthor.External("lunabridge:discord", "user", "User"),
                    "hello", Instant.now(), Duration.ofMinutes(5));
            CompletableFuture<ExternalPublishResult> result = harness.authority.runtime().messages()
                    .publishExternal(request).toCompletableFuture();
            harness.awaitDeliveries(1);
            AcceptedMessage proposed = harness.messages.decode(harness.sent.stream()
                    .filter(frame -> frame.type() == FrameType.MESSAGE).findFirst().orElseThrow().payload());
            AcceptedMessage changed = new AcceptedMessage(proposed.messageId(), proposed.channelId(),
                    proposed.channelName(), proposed.origin(),
                    new MessageAuthor.External("lunabridge:discord", "changed", "Changed"),
                    proposed.sourceServerId(), proposed.content(), proposed.createdAt(), proposed.expiresAt());

            harness.ack("backend-a", changed);
            assertFalse(result.isDone());
            assertEquals(1, harness.outboxSize("backend-a"),
                    "identity validation must happen before acknowledgement removal");
        }
    }

    @Test void removedBackendDoesNotKeepExternalPublishPending() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.hello("backend-a");
            ExternalMessageRequest request = new ExternalMessageRequest(harness.channel.id(),
                    new ExternalMessageIdentity("lunabridge:discord", "removed-backend"),
                    new MessageAuthor.External("lunabridge:discord", "user", "User"),
                    "hello", Instant.now(), Duration.ofMinutes(5));
            CompletableFuture<ExternalPublishResult> result = harness.authority.runtime().messages()
                    .publishExternal(request).toCompletableFuture();
            harness.awaitDeliveries(1);

            harness.servers.clear();
            harness.authority.tick();
            assertEquals(PublishStatus.UNAVAILABLE, result.get(2, TimeUnit.SECONDS).status());
        }
    }

    @Test void unavailablePluginMessageCarrierDoesNotExhaustPublishRetries() throws Exception {
        try (Harness harness = new Harness(1)) {
            harness.hello("backend-a");
            harness.setTransportAvailable("backend-a", false);
            ExternalMessageRequest request = new ExternalMessageRequest(harness.channel.id(),
                    new ExternalMessageIdentity("lunabridge:discord", "no-carrier"),
                    new MessageAuthor.External("lunabridge:discord", "user", "User"),
                    "hello", Instant.now(), Duration.ofMinutes(5));
            var result = harness.authority.runtime().messages().publishExternal(request).toCompletableFuture();

            for (int i = 0; i < 20 && harness.outboxSize("backend-a") == 0; i++) {
                harness.authority.tick();
                Thread.sleep(5L);
            }
            assertEquals(0, harness.sent.stream().filter(frame -> frame.type() == FrameType.MESSAGE).count());
            assertFalse(result.isDone(), "a local transport failure must not report delivery failure before expiry");

            harness.setTransportAvailable("backend-a", true);
            Thread.sleep(1_100L);
            harness.authority.tick();

            SecureFrame delivered = harness.sent.stream().filter(frame -> frame.type() == FrameType.MESSAGE)
                    .findFirst().orElseThrow();
            assertTrue(delivered.sequence() > 0);
            assertEquals(1, harness.outboxSize("backend-a"), "the message is still awaiting its Paper ACK");
        }
    }

    private static final class Harness implements AutoCloseable {
        private final ChannelDescriptor channel = new ChannelDescriptor(ChannelId.random(), "global", java.util.Set.of(), true);
        private final AcceptedMessageCodec messages = new AcceptedMessageCodec();
        private final SecureFrameCodec inboundCodec = new SecureFrameCodec(6, SECRET,
                new ReplayWindow(128), Clock.systemUTC());
        private final SecureFrameCodec outboundCodec = new SecureFrameCodec(6, SECRET,
                new ReplayWindow(128), Clock.systemUTC());
        private final List<SecureFrame> sent = new CopyOnWriteArrayList<>();
        private final Map<String, AtomicReference<Boolean>> transportAvailable = new java.util.concurrent.ConcurrentHashMap<>();
        private final ChannelMessageSink eventTarget = proxy(ChannelMessageSink.class,
                (method, args) -> method.getName().startsWith("sendPluginMessage") ? true : defaultValue(method.getReturnType()));
        private final ProxyServer proxy;
        private final VelocityNetworkAuthority authority;
        private final Path directory;
        private final List<RegisteredServer> servers;
        private final long epoch = 7L;

        private Harness(int backendCount) throws Exception { this(backendCount, 128); }

        private Harness(int backendCount, int receiptCapacity) throws Exception {
            this(backendCount, receiptCapacity, false);
        }

        private Harness(int backendCount, int receiptCapacity, boolean joinable) throws Exception {
            directory = Files.createTempDirectory("lunachat-velocity-test");
            AuthorityChannelStore store = new AuthorityChannelStore(directory);
            store.replace(List.of(channel));
            if (joinable) Files.writeString(directory.resolve("membership-import.properties"),
                    "schema=1\nchannel." + channel.id().value() + ".joinable=true\n");
            servers = new ArrayList<>();
            for (int i = 0; i < backendCount; i++) {
                String name = "backend-" + (char) ('a' + i);
                transportAvailable.put(name, new AtomicReference<>(true));
                servers.add(server(name));
            }
            proxy = proxy(ProxyServer.class, (method, args) -> switch (method.getName()) {
                case "getAllServers" -> servers;
                case "getServer" -> Optional.of(servers.stream()
                        .filter(server -> server.getServerInfo().getName().equals(args[0])).findFirst().orElse(null));
                default -> defaultValue(method.getReturnType());
            });
            authority = new VelocityNetworkAuthority(proxy, LoggerFactory.getLogger("VelocityExternalPublishTest"),
                    CHANNEL, store, SECRET, 32, receiptCapacity);
        }

        private RegisteredServer server(String name) {
            ServerInfo info = new ServerInfo(name, new InetSocketAddress("127.0.0.1", 25565));
            return proxy(RegisteredServer.class, (method, args) -> {
                if (method.getName().equals("getServerInfo")) return info;
                if (method.getName().equals("sendPluginMessage")) {
                    if (!transportAvailable.get(name).get()) return false;
                    sent.add(outboundCodec.decode((byte[]) args[1]));
                    return true;
                }
                return defaultValue(method.getReturnType());
            });
        }

        private void hello(String backend) {
            helloClaiming(backend, "");
            catalogAck(backend);
        }

        private void helloClaiming(String backend, String claimedIdentity) {
            SecureFrame hello = new SecureFrame(6, session(backend), epoch, 1, UUID.randomUUID(), null,
                    FrameType.HELLO, Instant.now(), Instant.now().plusSeconds(30),
                    claimedIdentity.getBytes(StandardCharsets.UTF_8));
            authority.handle(event(backend, hello));
        }

        private void catalogAck(String backend) {
            catalogAck(backend, List.of(channel), 2, epoch);
        }

        private void setTransportAvailable(String backend, boolean available) {
            transportAvailable.get(backend).set(available);
        }

        private void catalogAck(String backend, List<ChannelDescriptor> catalog, long sequence, long frameEpoch) {
            SecureFrame state = new SecureFrame(6, session(backend), frameEpoch, sequence, UUID.randomUUID(), null,
                    FrameType.STATE, Instant.now(), Instant.now().plusSeconds(30),
                    new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec().encode(
                            new com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.Snapshot(
                                    1, catalog, List.of(), java.util.Set.of())));
            authority.handle(event(backend, state));
        }

        private void reconnect(String backend) {
            SecureFrame hello = new SecureFrame(6, session(backend), epoch + 1, 1, UUID.randomUUID(), null,
                    FrameType.HELLO, Instant.now(), Instant.now().plusSeconds(30), new byte[0]);
            authority.handle(event(backend, hello));
        }

        private void ack(String backend, AcceptedMessage message) {
            SecureFrame ack = new SecureFrame(6, session(backend), epoch, 2, UUID.randomUUID(), message.messageId(),
                    FrameType.ACK, Instant.now(), Instant.now().plusSeconds(30), messages.encode(message));
            authority.handle(event(backend, ack));
        }

        private void presenceAck(String backend, UUID eventId) {
            SecureFrame ack = new SecureFrame(6, session(backend), epoch, 6, UUID.randomUUID(), eventId,
                    FrameType.PRESENCE_ACK, Instant.now(), Instant.now().plusSeconds(30), new byte[0]);
            authority.handle(event(backend, ack));
        }

        private void message(String backend, AcceptedMessage message) {
            SecureFrame frame = new SecureFrame(6, session(backend), epoch, 2, UUID.randomUUID(), message.messageId(),
                    FrameType.MESSAGE, Instant.now(), Instant.now().plusSeconds(30), messages.encode(message));
            authority.handle(event(backend, frame));
        }

        private void membership(String backend, byte[] payload) {
            authority.handle(event(backend, new SecureFrame(6, session(backend), epoch, 3,
                    UUID.randomUUID(), UUID.randomUUID(), FrameType.MEMBER_CHANGE,
                    Instant.now(), Instant.now().plusSeconds(30), payload)));
        }

        private void channelCreate(String backend, String name, UUID requestId) {
            var codec = new com.github.ucchyocean.lunachat.core.network.ChannelCreateCodec();
            authority.handle(event(backend, new SecureFrame(6, session(backend), epoch, 4,
                    UUID.randomUUID(), requestId, FrameType.CHANNEL_CREATE,
                    Instant.now(), Instant.now().plusSeconds(30),
                    codec.encode(new com.github.ucchyocean.lunachat.core.network.ChannelCreateCodec.Request(name, false)))));
        }

        private AcceptedMessage minecraftMessage(String backend, String content) {
            Instant now = Instant.now();
            UUID id = UUID.randomUUID();
            return new AcceptedMessage(id, channel.id(), channel.name(),
                    new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", id.toString()),
                    new MessageAuthor.Player(UUID.randomUUID(), "player", "Player"), backend, content,
                    now, now.plusSeconds(60));
        }

        private void awaitDeliveries(int expected) throws InterruptedException {
            for (int attempt = 0; attempt < 100; attempt++) {
                authority.tick();
                long deliveries = sent.stream().filter(frame -> frame.type() == FrameType.MESSAGE).count();
                if (deliveries >= expected) return;
                Thread.sleep(5L);
            }
        }

        @SuppressWarnings("unchecked")
        private int outboxSize(String backend) throws Exception {
            java.lang.reflect.Field field = VelocityNetworkAuthority.class.getDeclaredField("outboxes");
            field.setAccessible(true);
            Map<String, com.github.ucchyocean.lunachat.core.network.ReliableOutbox> outboxes =
                    (Map<String, com.github.ucchyocean.lunachat.core.network.ReliableOutbox>) field.get(authority);
            return outboxes.get(backend).size();
        }

        @SuppressWarnings("unchecked")
        private int presenceOutboxSize(String backend) throws Exception {
            java.lang.reflect.Field field = VelocityNetworkAuthority.class.getDeclaredField("presenceOutboxes");
            field.setAccessible(true);
            Map<String, com.github.ucchyocean.lunachat.core.network.ReliableOutbox> outboxes =
                    (Map<String, com.github.ucchyocean.lunachat.core.network.ReliableOutbox>) field.get(authority);
            return outboxes.get(backend).size();
        }

        @SuppressWarnings("unchecked")
        private void fillInboundReceipts(int count) throws Exception {
            java.lang.reflect.Field field = VelocityNetworkAuthority.class.getDeclaredField("inboundReceipts");
            field.setAccessible(true);
            Map<UUID, Instant> receipts = (Map<UUID, Instant>) field.get(authority);
            synchronized (authority) {
                for (int index = 0; index < count; index++) {
                    receipts.put(UUID.randomUUID(), Instant.now().plusSeconds(60));
                }
            }
        }

        private PluginMessageEvent event(String backend, SecureFrame frame) {
            ServerConnection source = proxy(ServerConnection.class, (method, args) -> {
                if (method.getName().equals("getServerInfo")) {
                    return new ServerInfo(backend, new InetSocketAddress("127.0.0.1", 25565));
                }
                return defaultValue(method.getReturnType());
            });
            return new PluginMessageEvent(source, eventTarget, CHANNEL, inboundCodec.encode(frame));
        }

        private UUID session(String backend) {
            return UUID.nameUUIDFromBytes(("session:" + backend).getBytes(StandardCharsets.UTF_8));
        }

        @Override public void close() throws Exception {
            authority.close();
            try (var paths = Files.walk(directory)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, MethodHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> handler.call(method, args == null ? new Object[0] : args));
    }

    private interface MethodHandler { Object call(java.lang.reflect.Method method, Object[] args) throws Exception; }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        if (type == char.class) return '\0';
        return null;
    }
}
