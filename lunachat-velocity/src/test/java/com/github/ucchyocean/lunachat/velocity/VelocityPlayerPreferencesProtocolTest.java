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
        UUID remoteOwner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        AtomicReference<String> currentServer = new AtomicReference<>("backend-a");
        ServerInfo info = new ServerInfo("backend-a", new InetSocketAddress("127.0.0.1", 25565));
        ServerInfo remoteBackendInfo = new ServerInfo("backend-b", new InetSocketAddress("127.0.0.1", 25566));
        ServerConnection connection = stub(ServerConnection.class, (method, args) -> switch (method.getName()) {
            case "getServerInfo" -> new ServerInfo(currentServer.get(), new InetSocketAddress("127.0.0.1", 25565));
            default -> defaultValue(method.getReturnType());
        });
        ServerConnection remoteConnection = stub(ServerConnection.class, (method, args) -> switch (method.getName()) {
            case "getServerInfo" -> remoteBackendInfo;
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
        com.velocitypowered.api.proxy.Player remotePlayer = stub(com.velocitypowered.api.proxy.Player.class,
                (method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> remoteOwner;
                    case "getUsername" -> "RemoteOwner";
                    case "isActive" -> true;
                    case "getCurrentServer" -> Optional.of(remoteConnection);
                    default -> defaultValue(method.getReturnType());
                });
        List<com.velocitypowered.api.proxy.Player> onlinePlayers = List.of(player, remotePlayer);
        MinecraftChannelIdentifier channel = MinecraftChannelIdentifier.create(
                "lunachat", "network_v" + NetworkProtocol.VERSION);
        SecureFrameCodec secure = new SecureFrameCodec(NetworkProtocol.VERSION, new byte[32],
                new ReplayWindow(128), Clock.systemUTC());
        List<SecureFrame> sent = new ArrayList<>();
        ServerInfo backendInfo = new ServerInfo("backend-a", new InetSocketAddress("127.0.0.1", 25565));
        List<RegisteredServer> backends = List.of(registered(backendInfo, sent, secure),
                registered(remoteBackendInfo, sent, secure));
        AuthorityPlayerPreferencesStore seed = new AuthorityPlayerPreferencesStore(directory);
        seed.update(PlayerPreferencesCodec.Mutation.translationLanguage(remoteOwner, "ja"));
        seed.update(PlayerPreferencesCodec.Mutation.translationEnabled(remoteOwner, false));
        seed.update(new PlayerPreferencesCodec.Mutation(remoteOwner, target, true));
        ProxyServer proxy = stub(ProxyServer.class, (method, args) -> switch (method.getName()) {
            case "getAllServers" -> backends;
            case "getAllPlayers" -> onlinePlayers;
            case "getServer" -> backends.stream()
                    .filter(server -> server.getServerInfo().getName().equals(args[0])).findFirst();
            case "getPlayer" -> onlinePlayers.stream()
                    .filter(online -> online.getUniqueId().equals(args[0])).findFirst();
            default -> defaultValue(method.getReturnType());
        });

        try (VelocityNetworkAuthority authority = new VelocityNetworkAuthority(proxy,
                LoggerFactory.getLogger(getClass()), channel, new AuthorityChannelStore(directory),
                new byte[32], 32, 128)) {
            UUID session = UUID.randomUUID();
            send(authority, secure, channel, info, session, 1, FrameType.HELLO, null, new byte[0]);
            SecureFrame catalog = sent.stream().filter(frame -> frame.type() == FrameType.STATE).findFirst().orElseThrow();
            send(authority, secure, channel, info, session, 2, FrameType.STATE, null, catalog.payload());

            UUID remoteSession = UUID.randomUUID();
            send(authority, secure, channel, remoteBackendInfo, remoteSession, 1,
                    FrameType.HELLO, null, new byte[0]);
            SecureFrame remoteCatalog = sent.stream().filter(frame -> frame.type() == FrameType.STATE)
                    .reduce((first, last) -> last).orElseThrow();
            send(authority, secure, channel, remoteBackendInfo, remoteSession, 2,
                    FrameType.STATE, null, remoteCatalog.payload());

            PlayerPreferencesCodec codec = new PlayerPreferencesCodec();
            UUID getId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 3, FrameType.PLAYER_PREFERENCES_GET,
                    getId, codec.encodeRequest(owner));
            PlayerPreferencesCodec.State loaded = response(sent, codec, getId);
            assertEquals("OK", loaded.status());
            assertTrue(loaded.preferences().ignoredPlayers().isEmpty());
            assertTrue(loaded.preferences().adminIgnoredPlayers().isEmpty());
            assertTrue(loaded.preferences().translationEnabled());

            UUID setId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 4, FrameType.PLAYER_PREFERENCES_SET,
                    setId, codec.encodeMutation(new PlayerPreferencesCodec.Mutation(owner, target, true)));
            assertEquals(Set.of(target), response(sent, codec, setId).preferences().ignoredPlayers());

            currentServer.set("backend-b");
            UUID rejectedId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 5, FrameType.PLAYER_PREFERENCES_SET,
                    rejectedId, codec.encodeMutation(new PlayerPreferencesCodec.Mutation(owner, target, false)));
            assertEquals("REJECTED", response(sent, codec, rejectedId).status());
            UUID adminId = UUID.randomUUID();
            int beforeAdminUpdate = sent.size();
            send(authority, secure, channel, info, session, 6, FrameType.PLAYER_PREFERENCES_SET,
                    adminId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminIgnore(owner, target, true)));
            var adminState = response(sent, codec, adminId);
            assertEquals("OK", adminState.status());
            assertEquals(Set.of(target), adminState.preferences().adminIgnoredPlayers());
            SecureFrame push = sent.subList(beforeAdminUpdate, sent.size()).stream()
                    .filter(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                            && frame.logicalMessageId() != null
                            && !adminId.equals(frame.logicalMessageId())).findFirst().orElseThrow();
            assertEquals(Set.of(target), codec.decodeState(push.payload()).preferences().adminIgnoredPlayers());

            currentServer.set("backend-a");
            UUID languageId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 7, FrameType.PLAYER_PREFERENCES_SET,
                    languageId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.translationLanguage(owner, "en")));
            assertEquals("en", response(sent, codec, languageId).preferences().translationLanguage());
            UUID disableId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 8, FrameType.PLAYER_PREFERENCES_SET,
                    disableId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.translationEnabled(owner, false)));
            assertFalse(response(sent, codec, disableId).preferences().translationEnabled());

            UUID resetId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 9, FrameType.PLAYER_PREFERENCES_SET,
                    resetId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.translationLanguage(owner, null)));
            assertNull(response(sent, codec, resetId).preferences().translationLanguage());

            var stored = new AuthorityPlayerPreferencesStore(directory).get(owner);
            assertEquals(Set.of(target), stored.ignoredPlayers());
            assertEquals(Set.of(target), stored.adminIgnoredPlayers());
            assertNull(stored.translationLanguage());
            assertFalse(stored.translationEnabled());

            UUID enableAllId = UUID.randomUUID();
            int beforeEnableAll = sent.size();
            send(authority, secure, channel, info, session, 10, FrameType.PLAYER_PREFERENCES_SET,
                    enableAllId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminTranslationEnableAll(owner)));
            var enabledActor = response(sent, codec, enableAllId);
            assertEquals("OK", enabledActor.status());
            assertTrue(enabledActor.preferences().translationEnabled());
            Map<UUID, PlayerPreferencesCodec.Preferences> pushed = new HashMap<>();
            for (SecureFrame frame : sent.subList(beforeEnableAll, sent.size())) {
                if (frame.type() != FrameType.PLAYER_PREFERENCES_STATE
                        || Objects.equals(enableAllId, frame.logicalMessageId())) continue;
                var state = codec.decodeState(frame.payload());
                if ("OK".equals(state.status())) pushed.put(state.preferences().owner(), state.preferences());
            }
            assertTrue(pushed.get(owner).translationEnabled(), "online owner on source Paper should receive a push");
            assertTrue(pushed.get(remoteOwner).translationEnabled(), "online owner on another Paper should receive a push");
            assertEquals("ja", pushed.get(remoteOwner).translationLanguage());
            assertEquals(Set.of(target), pushed.get(remoteOwner).ignoredPlayers());
            var persistedRemote = new AuthorityPlayerPreferencesStore(directory).get(remoteOwner);
            assertTrue(persistedRemote.translationEnabled());
            assertEquals("ja", persistedRemote.translationLanguage());
            assertEquals(Set.of(target), persistedRemote.ignoredPlayers());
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

    private static RegisteredServer registered(ServerInfo info, List<SecureFrame> sent,
            SecureFrameCodec secure) {
        return stub(RegisteredServer.class, (method, args) -> switch (method.getName()) {
            case "getServerInfo" -> info;
            case "sendPluginMessage" -> { sent.add(secure.decode((byte[]) args[1])); yield true; }
            default -> defaultValue(method.getReturnType());
        });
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
