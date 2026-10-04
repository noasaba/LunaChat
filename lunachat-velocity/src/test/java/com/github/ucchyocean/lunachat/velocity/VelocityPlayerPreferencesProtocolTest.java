package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.core.network.*;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.*;
import com.velocitypowered.api.proxy.messages.*;
import com.velocitypowered.api.proxy.server.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class VelocityPlayerPreferencesProtocolTest {
    @TempDir Path directory;

    @Test void paperReadsAndAtomicallyUpdatesOnlyItsConnectedPlayersPreferences() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        AtomicReference<String> currentServer = new AtomicReference<>("backend-a");
        ServerInfo info = new ServerInfo("backend-a", new InetSocketAddress("127.0.0.1", 25565));
        ServerConnection connection = stub(ServerConnection.class, (method, args) -> switch (method.getName()) {
            case "getServerInfo" -> new ServerInfo(currentServer.get(), new InetSocketAddress("127.0.0.1", 25565));
            default -> defaultValue(method.getReturnType());
        });
        com.velocitypowered.api.proxy.Player player = stub(com.velocitypowered.api.proxy.Player.class,
                (method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "getUsername" -> "Owner";
                    case "isActive" -> true;
                    case "getCurrentServer" -> Optional.of(connection);
                    default -> defaultValue(method.getReturnType());
                });
        MinecraftChannelIdentifier channel = MinecraftChannelIdentifier.create("lunachat", "network_v10");
        SecureFrameCodec secure = new SecureFrameCodec(NetworkProtocol.VERSION, new byte[32],
                new ReplayWindow(128), Clock.systemUTC());
        List<SecureFrame> sent = new ArrayList<>();
        ServerInfo backendInfo = new ServerInfo("backend-a", new InetSocketAddress("127.0.0.1", 25565));
        RegisteredServer backend = stub(RegisteredServer.class, (method, args) -> switch (method.getName()) {
            case "getServerInfo" -> backendInfo;
            case "sendPluginMessage" -> { sent.add(secure.decode((byte[]) args[1])); yield true; }
            default -> defaultValue(method.getReturnType());
        });
        ProxyServer proxy = stub(ProxyServer.class, (method, args) -> switch (method.getName()) {
            case "getAllServers" -> List.of(backend);
            case "getAllPlayers" -> List.of(player);
            case "getServer" -> Optional.of(backend);
            case "getPlayer" -> Optional.of(player);
            default -> defaultValue(method.getReturnType());
        });

        try (VelocityNetworkAuthority authority = new VelocityNetworkAuthority(proxy,
                LoggerFactory.getLogger(getClass()), channel, new AuthorityChannelStore(directory),
                new byte[32], 32, 128)) {
            UUID session = UUID.randomUUID();
            send(authority, secure, channel, info, session, 1, FrameType.HELLO, null, new byte[0]);
            SecureFrame catalog = sent.stream().filter(frame -> frame.type() == FrameType.STATE).findFirst().orElseThrow();
            send(authority, secure, channel, info, session, 2, FrameType.STATE, null, catalog.payload());

            PlayerPreferencesCodec codec = new PlayerPreferencesCodec();
            UUID getId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 3, FrameType.PLAYER_PREFERENCES_GET,
                    getId, codec.encodeRequest(owner));
            PlayerPreferencesCodec.State loaded = response(sent, codec, getId);
            assertEquals("OK", loaded.status());
            assertTrue(loaded.preferences().ignoredPlayers().isEmpty());

            UUID setId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 4, FrameType.PLAYER_PREFERENCES_SET,
                    setId, codec.encodeMutation(new PlayerPreferencesCodec.Mutation(owner, target, true)));
            assertEquals(Set.of(target), response(sent, codec, setId).preferences().ignoredPlayers());

            currentServer.set("backend-b");
            UUID rejectedId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 5, FrameType.PLAYER_PREFERENCES_SET,
                    rejectedId, codec.encodeMutation(new PlayerPreferencesCodec.Mutation(owner, target, false)));
            assertEquals("REJECTED", response(sent, codec, rejectedId).status());
            assertEquals(Set.of(target), new AuthorityPlayerPreferencesStore(directory).ignoredPlayers(owner));
        }
    }

    private static PlayerPreferencesCodec.State response(List<SecureFrame> sent,
            PlayerPreferencesCodec codec, UUID logicalId) throws Exception {
        return codec.decodeState(sent.stream().filter(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                && logicalId.equals(frame.logicalMessageId())).findFirst().orElseThrow().payload());
    }

    private static void send(VelocityNetworkAuthority authority, SecureFrameCodec secure,
            MinecraftChannelIdentifier channel, ServerInfo info, UUID session, long sequence,
            FrameType type, UUID logicalId, byte[] payload) {
        ServerConnection source = stub(ServerConnection.class, (method, args) ->
                method.getName().equals("getServerInfo") ? info : defaultValue(method.getReturnType()));
        ChannelMessageSink sink = stub(ChannelMessageSink.class, (method, args) -> defaultValue(method.getReturnType()));
        Instant now = Instant.now();
        SecureFrame frame = new SecureFrame(NetworkProtocol.VERSION, session, 1, sequence, UUID.randomUUID(),
                logicalId, type, now, now.plusSeconds(30), payload);
        authority.handle(new PluginMessageEvent(source, sink, channel, secure.encode(frame)));
    }

    private interface Handler { Object call(java.lang.reflect.Method method, Object[] args) throws Exception; }
    @SuppressWarnings("unchecked")
    private static <T> T stub(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> handler.call(method, args == null ? new Object[0] : args));
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == char.class) return '\0';
        return null;
    }
}
