package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.core.network.FrameType;
import com.github.ucchyocean.lunachat.core.network.NetworkProtocol;
import com.github.ucchyocean.lunachat.core.network.PresenceCodec;
import com.github.ucchyocean.lunachat.core.network.PrivateMessageCodec;
import com.github.ucchyocean.lunachat.core.network.ReplayWindow;
import com.github.ucchyocean.lunachat.core.network.SecureFrame;
import com.github.ucchyocean.lunachat.core.network.SecureFrameCodec;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelMessageSink;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class VelocityPrivateMessageProtocolTest {
    @TempDir Path directory;

    @Test
    void routesAcrossBackendsAndCompletesOnlyAfterTargetAckEvenIfPlayerMoves() throws Exception {
        try (Harness h = new Harness(directory)) {
            UUID senderId = UUID.randomUUID();
            UUID targetId = UUID.randomUUID();
            AtomicReference<String> targetBackend = new AtomicReference<>("paper-b");
            h.players.add(h.player(senderId, "Alice", new AtomicReference<>("paper-a")));
            h.players.add(h.player(targetId, "Bob", targetBackend));
            h.synchronize("paper-a");
            h.synchronize("paper-b");
            h.synchronize("paper-c");
            h.sent.clear();

            UUID requestId = UUID.randomUUID();
            var request = new PrivateMessageCodec.Request(senderId, "Alice", "Bob", "private marker", "en");
            h.send("paper-a", FrameType.PRIVATE_REQUEST, requestId, h.privateMessages.encode(request));

            Sent first = h.sent.stream().filter(sent -> sent.frame().type() == FrameType.PRIVATE_DELIVERY)
                    .findFirst().orElseThrow();
            assertEquals("paper-b", first.node());
            assertEquals(requestId, first.frame().logicalMessageId());
            var delivery = h.privateMessages.decodeDelivery(first.frame().payload());
            assertEquals(senderId, delivery.sender());
            assertEquals(targetId, delivery.target());
            assertEquals("private marker", delivery.content());
            assertEquals("en", delivery.sourceLanguage());
            assertTrue(h.sent.stream().noneMatch(sent -> sent.frame().type() == FrameType.PRIVATE_RESULT),
                    "API must not report success before Paper confirms delivery");

            targetBackend.set("paper-c");
            h.authority.tick(Instant.now());
            Sent rerouted = h.sent.stream().filter(sent -> sent.frame().type() == FrameType.PRIVATE_DELIVERY)
                    .reduce((firstDelivery, secondDelivery) -> secondDelivery).orElseThrow();
            assertEquals("paper-c", rerouted.node());
            assertEquals(requestId, rerouted.frame().logicalMessageId(),
                    "a route retry must preserve the private message identity");
            assertNotEquals(first.frame().frameId(), rerouted.frame().frameId());

            h.send("paper-c", FrameType.PRIVATE_ACK, requestId,
                    "DELIVERED".getBytes(StandardCharsets.UTF_8));
            Sent resultFrame = h.sent.stream().filter(sent -> sent.node().equals("paper-a")
                    && sent.frame().type() == FrameType.PRIVATE_RESULT).findFirst().orElseThrow();
            var result = h.privateMessages.decodeResult(resultFrame.frame().payload());
            assertEquals("DELIVERED", result.status());
            assertEquals(targetId, result.target());
            assertEquals("Bob", result.targetName());
            assertEquals(requestId, resultFrame.frame().logicalMessageId());
        }
    }

    @Test
    void offlineOrHiddenTargetsAreIndistinguishableAndNeverReceiveDelivery() throws Exception {
        try (Harness h = new Harness(directory)) {
            UUID senderId = UUID.randomUUID();
            UUID hiddenId = UUID.randomUUID();
            h.players.add(h.player(senderId, "Alice", new AtomicReference<>("paper-a")));
            h.players.add(h.player(hiddenId, "HiddenBob", new AtomicReference<>("paper-b")));
            h.synchronize("paper-a");
            h.synchronize("paper-b");
            h.authority.setPresenceVisibilityProvider(player -> player.getUniqueId().equals(hiddenId)
                    ? PresenceCodec.Visibility.HIDDEN : PresenceCodec.Visibility.PUBLIC);
            h.sent.clear();

            h.sendPrivateRequest("paper-a", senderId, "Alice", "HiddenBob");
            assertEquals("NOT_FOUND", h.lastPrivateResult("paper-a").status());
            assertTrue(h.sent.stream().noneMatch(sent -> sent.frame().type() == FrameType.PRIVATE_DELIVERY));

            h.players.removeIf(player -> player.getUniqueId().equals(hiddenId));
            h.sendPrivateRequest("paper-a", senderId, "Alice", "OfflineBob");
            assertEquals("NOT_FOUND", h.lastPrivateResult("paper-a").status());
            assertTrue(h.sent.stream().noneMatch(sent -> sent.frame().type() == FrameType.PRIVATE_DELIVERY));
        }
    }

    @Test
    void emptyTellOpensReplyTargetAndFollowUpIsTheOnlyDeliveredMessage() throws Exception {
        try (Harness h = new Harness(directory)) {
            UUID senderId = UUID.randomUUID();
            UUID targetId = UUID.randomUUID();
            h.players.add(h.player(senderId, "Alice", new AtomicReference<>("paper-a")));
            h.players.add(h.player(targetId, "Bob", new AtomicReference<>("paper-b")));
            h.synchronize("paper-a");
            h.synchronize("paper-b");
            h.sent.clear();

            UUID openId = UUID.randomUUID();
            h.sendPrivateRequest("paper-a", senderId, "Alice", "Bob", "", openId);

            var opened = h.lastPrivateResult("paper-a");
            assertEquals("READY", opened.status());
            assertEquals(targetId, opened.target());
            assertEquals("Bob", opened.targetName());
            assertTrue(h.sent.stream().noneMatch(sent -> sent.frame().type() == FrameType.PRIVATE_DELIVERY),
                    "opening /tell without a body must not deliver an empty message");

            UUID replyId = UUID.randomUUID();
            h.sendPrivateRequest("paper-a", senderId, "Alice", "Bob", "actual reply", replyId);
            Sent deliveryFrame = h.sent.stream().filter(sent -> sent.frame().type() == FrameType.PRIVATE_DELIVERY)
                    .findFirst().orElseThrow();
            assertEquals("paper-b", deliveryFrame.node());
            assertEquals(replyId, deliveryFrame.frame().logicalMessageId());
            assertEquals("actual reply", h.privateMessages.decodeDelivery(deliveryFrame.frame().payload()).content());
            assertFalse(openId.equals(deliveryFrame.frame().logicalMessageId()));
        }
    }

    private record Sent(String node, SecureFrame frame) {}

    private static final class Harness implements AutoCloseable {
        private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        private static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.create(
                "lunachat", "network_v" + NetworkProtocol.VERSION);
        private final SecureFrameCodec inbound = new SecureFrameCodec(NetworkProtocol.VERSION, SECRET,
                new ReplayWindow(256), Clock.systemUTC());
        private final SecureFrameCodec outbound = new SecureFrameCodec(NetworkProtocol.VERSION, SECRET,
                new ReplayWindow(256), Clock.systemUTC());
        private final PrivateMessageCodec privateMessages = new PrivateMessageCodec();
        private final Map<String, UUID> sessions = new HashMap<>();
        private final Map<String, Long> sequences = new HashMap<>();
        private final Map<String, RegisteredServer> servers = new HashMap<>();
        private final List<Player> players = new ArrayList<>();
        private final List<Sent> sent = new ArrayList<>();
        private final VelocityNetworkAuthority authority;

        private Harness(Path directory) throws Exception {
            for (String node : List.of("paper-a", "paper-b", "paper-c")) {
                sessions.put(node, UUID.randomUUID());
                ServerInfo info = new ServerInfo(node, new InetSocketAddress("127.0.0.1", 25565));
                servers.put(node, stub(RegisteredServer.class, (method, args) -> switch (method.getName()) {
                    case "getServerInfo" -> info;
                    case "sendPluginMessage" -> {
                        sent.add(new Sent(node, outbound.decode((byte[]) args[1])));
                        yield true;
                    }
                    default -> defaultValue(method.getReturnType());
                }));
            }
            ProxyServer proxy = stub(ProxyServer.class, (method, args) -> switch (method.getName()) {
                case "getAllServers" -> List.copyOf(servers.values());
                case "getServer" -> Optional.ofNullable(servers.get(args[0]));
                case "getAllPlayers" -> List.copyOf(players);
                case "getPlayer" -> players.stream().filter(player -> player.getUniqueId().equals(args[0])).findFirst();
                default -> defaultValue(method.getReturnType());
            });
            authority = new VelocityNetworkAuthority(proxy, LoggerFactory.getLogger(getClass()), CHANNEL,
                    new AuthorityChannelStore(directory), SECRET, 32, 256);
        }

        private Player player(UUID id, String name, AtomicReference<String> backend) {
            ServerConnection connection = stub(ServerConnection.class, (method, args) ->
                    method.getName().equals("getServerInfo")
                            ? servers.get(backend.get()).getServerInfo() : defaultValue(method.getReturnType()));
            return stub(Player.class, (method, args) -> switch (method.getName()) {
                case "getUniqueId" -> id;
                case "getUsername" -> name;
                case "getCurrentServer" -> Optional.of(connection);
                case "isActive" -> true;
                default -> defaultValue(method.getReturnType());
            });
        }

        private void synchronize(String node) {
            send(node, FrameType.HELLO, null, new byte[0]);
            byte[] state = sent.stream().filter(sent -> sent.node().equals(node)
                    && sent.frame().type() == FrameType.STATE).reduce((a, b) -> b).orElseThrow()
                    .frame().payload();
            send(node, FrameType.STATE, null, state);
        }

        private void sendPrivateRequest(String node, UUID sender, String senderName, String targetName) {
            sendPrivateRequest(node, sender, senderName, targetName, "hello", UUID.randomUUID());
        }

        private void sendPrivateRequest(String node, UUID sender, String senderName, String targetName,
                String content, UUID requestId) {
            send(node, FrameType.PRIVATE_REQUEST, requestId,
                    privateMessages.encode(new PrivateMessageCodec.Request(sender, senderName, targetName, content)));
        }

        private PrivateMessageCodec.Result lastPrivateResult(String node) throws Exception {
            Sent frame = sent.stream().filter(sent -> sent.node().equals(node)
                    && sent.frame().type() == FrameType.PRIVATE_RESULT).reduce((a, b) -> b).orElseThrow();
            return privateMessages.decodeResult(frame.frame().payload());
        }

        private void send(String node, FrameType type, UUID logicalId, byte[] payload) {
            long sequence = sequences.merge(node, 1L, Long::sum);
            SecureFrame frame = new SecureFrame(NetworkProtocol.VERSION, sessions.get(node), 1, sequence,
                    UUID.randomUUID(), logicalId, type, Instant.now(), Instant.now().plusSeconds(30), payload);
            ServerConnection source = stub(ServerConnection.class,
                    (method, args) -> method.getName().equals("getServerInfo")
                            ? servers.get(node).getServerInfo() : defaultValue(method.getReturnType()));
            ChannelMessageSink target = stub(ChannelMessageSink.class,
                    (method, args) -> defaultValue(method.getReturnType()));
            authority.handle(new PluginMessageEvent(source, target, CHANNEL, inbound.encode(frame)));
        }

        @Override public void close() { authority.close(); }
    }

    private interface Handler { Object call(java.lang.reflect.Method method, Object[] args) throws Exception; }

    @SuppressWarnings("unchecked")
    private static <T> T stub(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> handler.call(method, args == null ? new Object[0] : args));
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        return null;
    }
}
