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
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class VelocityPlayerPreferencesProtocolTest {
    @TempDir Path directory;

    @Test void authenticatedOnlinePlayerCanReadPreferencesBeforeCatalogSyncButCannotMutate() throws Exception {
        UUID owner = UUID.randomUUID();
        ServerInfo info = new ServerInfo("backend-a", new InetSocketAddress("127.0.0.1", 25565));
        ServerConnection connection = stub(ServerConnection.class, (method, args) ->
                method.getName().equals("getServerInfo") ? info : defaultValue(method.getReturnType()));
        com.velocitypowered.api.proxy.Player player = stub(com.velocitypowered.api.proxy.Player.class,
                (method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "isActive" -> true;
                    case "getCurrentServer" -> Optional.of(connection);
                    default -> defaultValue(method.getReturnType());
                });
        MinecraftChannelIdentifier channel = MinecraftChannelIdentifier.create(
                "lunachat", "network_v" + NetworkProtocol.VERSION);
        SecureFrameCodec secure = new SecureFrameCodec(NetworkProtocol.VERSION, new byte[32],
                new ReplayWindow(128), Clock.systemUTC());
        List<SecureFrame> sent = new ArrayList<>();
        List<SecureFrame> attempts = new ArrayList<>();
        RegisteredServer backend = registered(info, sent, attempts, secure);
        ProxyServer proxy = stub(ProxyServer.class, (method, args) -> switch (method.getName()) {
            case "getAllServers" -> List.of(backend);
            case "getAllPlayers" -> List.of(player);
            case "getServer" -> info.getName().equals(args[0]) ? Optional.of(backend) : Optional.empty();
            case "getPlayer" -> owner.equals(args[0]) ? Optional.of(player) : Optional.empty();
            default -> defaultValue(method.getReturnType());
        });
        AuthorityPlayerPreferencesStore seed = new AuthorityPlayerPreferencesStore(directory);
        seed.update(PlayerPreferencesCodec.Mutation.translationLanguage(owner, "ja"));

        try (VelocityNetworkAuthority authority = new VelocityNetworkAuthority(proxy,
                LoggerFactory.getLogger(getClass()), channel, new AuthorityChannelStore(directory),
                new byte[32], 32, 128)) {
            UUID session = UUID.randomUUID();
            send(authority, secure, channel, info, session, 1, FrameType.HELLO, null, new byte[0]);
            assertTrue(sent.stream().anyMatch(frame -> frame.type() == FrameType.STATE),
                    "HELLO must leave a catalog snapshot awaiting Paper's acknowledgement");

            PlayerPreferencesCodec codec = new PlayerPreferencesCodec();
            UUID getId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 2, FrameType.PLAYER_PREFERENCES_GET,
                    getId, codec.encodeRequest(owner));
            PlayerPreferencesCodec.State loaded = response(sent, codec, getId);
            assertEquals("OK", loaded.status());
            assertEquals("ja", loaded.preferences().translationLanguage());

            UUID mutationId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 3, FrameType.PLAYER_PREFERENCES_SET,
                    mutationId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.translationLanguage(owner, "en")));
            assertEquals("UNAVAILABLE", response(sent, codec, mutationId).status(),
                    "preference mutations must remain gated on catalog synchronization");
            assertEquals("ja", new AuthorityPlayerPreferencesStore(directory).get(owner).translationLanguage(),
                    "an unsynchronized backend must not mutate the persisted preference");
        }
    }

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
        List<SecureFrame> attempts = new ArrayList<>();
        AtomicBoolean remoteDeliveryAllowed = new AtomicBoolean(true);
        ServerInfo backendInfo = new ServerInfo("backend-a", new InetSocketAddress("127.0.0.1", 25565));
        List<RegisteredServer> backends = List.of(registered(backendInfo, sent, attempts, secure),
                registered(remoteBackendInfo, sent, attempts, secure, remoteDeliveryAllowed));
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
            SecureFrame adminPush = sent.subList(beforeAdminUpdate, sent.size()).stream()
                    .filter(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                            && frame.logicalMessageId() != null
                            && !adminId.equals(frame.logicalMessageId())).findFirst().orElseThrow();
            assertTrue(sent.subList(beforeAdminUpdate, sent.size()).stream().noneMatch(frame ->
                    frame.type() == FrameType.PLAYER_PREFERENCES_STATE && adminId.equals(frame.logicalMessageId())),
                    "admin result must wait for the remote Paper apply ACK");
            send(authority, secure, channel, remoteBackendInfo, remoteSession, 3,
                    FrameType.PLAYER_PREFERENCES_ACK, adminPush.logicalMessageId(),
                    "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var adminState = response(sent, codec, adminId);
            assertEquals("OK", adminState.status());
            assertEquals(Set.of(target), adminState.preferences().adminIgnoredPlayers());
            assertEquals(Set.of(target), codec.decodeState(adminPush.payload()).preferences().adminIgnoredPlayers());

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
            Map<UUID, PlayerPreferencesCodec.Preferences> pushed = new HashMap<>();
            for (SecureFrame frame : sent.subList(beforeEnableAll, sent.size())) {
                if (frame.type() != FrameType.PLAYER_PREFERENCES_STATE
                        || Objects.equals(enableAllId, frame.logicalMessageId())) continue;
                var state = codec.decodeState(frame.payload());
                if ("OK".equals(state.status())) pushed.put(state.preferences().owner(), state.preferences());
            }
            assertEquals(Set.of(owner, remoteOwner), pushed.keySet());
            assertTrue(sent.subList(beforeEnableAll, sent.size()).stream().noneMatch(frame ->
                    frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                            && enableAllId.equals(frame.logicalMessageId())),
                    "bulk result must wait for every online Paper apply ACK");
            SecureFrame localPush = null;
            for (SecureFrame frame : sent.subList(beforeEnableAll, sent.size())) {
                if (frame.type() == FrameType.PLAYER_PREFERENCES_STATE && frame.logicalMessageId() != null
                        && !enableAllId.equals(frame.logicalMessageId())
                        && codec.decodeState(frame.payload()).preferences().owner().equals(owner)) {
                    localPush = frame;
                    break;
                }
            }
            assertNotNull(localPush);
            send(authority, secure, channel, info, session, 11, FrameType.PLAYER_PREFERENCES_ACK,
                    localPush.logicalMessageId(), "RETRY".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            remoteDeliveryAllowed.set(false);
            int attemptsBeforeRetry = attempts.size();
            authority.tick(java.time.Instant.now().plusSeconds(2));
            List<SecureFrame> retriedPushes = attempts.subList(attemptsBeforeRetry, attempts.size()).stream()
                    .filter(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                            && frame.logicalMessageId() != null
                            && !enableAllId.equals(frame.logicalMessageId())).toList();
            assertEquals(2, retriedPushes.size(), "both live owners must get a retry after lost/negative ACKs");
            Map<UUID, SecureFrame> initialById = new HashMap<>();
            for (SecureFrame frame : sent.subList(beforeEnableAll, attemptsBeforeRetry)) {
                if (frame.type() == FrameType.PLAYER_PREFERENCES_STATE && frame.logicalMessageId() != null
                        && !enableAllId.equals(frame.logicalMessageId())) initialById.put(frame.logicalMessageId(), frame);
            }
            Set<UUID> initialFrameIds = initialById.values().stream()
                    .map(SecureFrame::frameId).collect(java.util.stream.Collectors.toSet());
            for (SecureFrame retry : retriedPushes) {
                SecureFrame initial = initialById.get(retry.logicalMessageId());
                assertNotNull(initial, "retry must retain its logical identity");
                assertNotEquals(initial.frameId(), retry.frameId(),
                        "retry must use a fresh secure-frame identity");
            }
            assertTrue(sent.stream().noneMatch(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                    && enableAllId.equals(frame.logicalMessageId())),
                    "bulk result must remain pending until every online Paper apply ACK");
            send(authority, secure, channel, remoteBackendInfo, remoteSession, 4,
                    FrameType.PLAYER_PREFERENCES_ACK, localPush.logicalMessageId(),
                    "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            List<SecureFrame> deliveredAfterRetry = new ArrayList<>(sent.subList(beforeEnableAll, sent.size()));
            for (SecureFrame frame : deliveredAfterRetry) {
                if (frame.type() != FrameType.PLAYER_PREFERENCES_STATE || frame.logicalMessageId() == null
                        || Objects.equals(enableAllId, frame.logicalMessageId())) continue;
                if (initialFrameIds.contains(frame.frameId())) continue;
                UUID pushedOwner = codec.decodeState(frame.payload()).preferences().owner();
                boolean local = pushedOwner.equals(owner);
                assertTrue(local, "remote delivery was deliberately dropped by the transport fake");
                send(authority, secure, channel, info, session, 12,
                        FrameType.PLAYER_PREFERENCES_ACK, frame.logicalMessageId(),
                        "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            assertTrue(sent.stream().noneMatch(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                    && enableAllId.equals(frame.logicalMessageId())),
                    "one backend ACK must not complete a multi-backend update");
            remoteDeliveryAllowed.set(true);
            int attemptsBeforeRecovery = attempts.size();
            authority.tick(java.time.Instant.now().plusSeconds(3));
            SecureFrame recoveredRemotePush = attempts.subList(attemptsBeforeRecovery, attempts.size()).stream()
                    .filter(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                            && frame.logicalMessageId() != null
                    && !enableAllId.equals(frame.logicalMessageId())).findFirst().orElseThrow();
            assertEquals(remoteOwner, codec.decodeState(recoveredRemotePush.payload()).preferences().owner());
            SecureFrame remoteInitial = null;
            for (SecureFrame frame : initialById.values()) {
                if (codec.decodeState(frame.payload()).preferences().owner().equals(remoteOwner)) {
                    remoteInitial = frame;
                    break;
                }
            }
            assertNotNull(remoteInitial);
            assertEquals(remoteInitial.logicalMessageId(), recoveredRemotePush.logicalMessageId());
            assertNotEquals(remoteInitial.frameId(), recoveredRemotePush.frameId());
            send(authority, secure, channel, remoteBackendInfo, remoteSession, 5,
                    FrameType.PLAYER_PREFERENCES_ACK, recoveredRemotePush.logicalMessageId(),
                    "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var enabledActor = response(sent, codec, enableAllId);
            assertEquals("OK", enabledActor.status());
            assertTrue(enabledActor.preferences().translationEnabled());
            assertTrue(pushed.get(owner).translationEnabled(), "online owner on source Paper should receive a push");
            assertTrue(pushed.get(remoteOwner).translationEnabled(), "online owner on another Paper should receive a push");
            assertEquals("ja", pushed.get(remoteOwner).translationLanguage());
            assertEquals(Set.of(target), pushed.get(remoteOwner).ignoredPlayers());
            var persistedRemote = new AuthorityPlayerPreferencesStore(directory).get(remoteOwner);
            assertTrue(persistedRemote.translationEnabled());
            assertEquals("ja", persistedRemote.translationLanguage());
            assertEquals(Set.of(target), persistedRemote.ignoredPlayers());

            UUID timeoutId = UUID.randomUUID();
            int beforeTimeout = sent.size();
            send(authority, secure, channel, info, session, 13, FrameType.PLAYER_PREFERENCES_SET,
                    timeoutId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminTranslationEnableAll(owner)));
            assertTrue(sent.subList(beforeTimeout, sent.size()).stream().noneMatch(frame ->
                    frame.type() == FrameType.PLAYER_PREFERENCES_STATE && timeoutId.equals(frame.logicalMessageId())));

            UUID supersedingId = UUID.randomUUID();
            int beforeSuperseding = sent.size();
            send(authority, secure, channel, info, session, 14, FrameType.PLAYER_PREFERENCES_SET,
                    supersedingId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminTranslationEnableAll(owner)));
            assertEquals("PARTIAL", response(sent, codec, timeoutId).status(),
                    "a newer snapshot must retire the superseded operation instead of reporting success");
            List<SecureFrame> supersedingPushes = new ArrayList<>();
            for (SecureFrame frame : sent.subList(beforeSuperseding, sent.size())) {
                if (frame.type() == FrameType.PLAYER_PREFERENCES_STATE && frame.logicalMessageId() != null
                        && !supersedingId.equals(frame.logicalMessageId())
                        && !timeoutId.equals(frame.logicalMessageId())) supersedingPushes.add(frame);
            }
            assertEquals(2, supersedingPushes.size());
            SecureFrame sourcePush = null;
            SecureFrame remotePush = null;
            for (SecureFrame frame : supersedingPushes) {
                UUID pushedOwner = codec.decodeState(frame.payload()).preferences().owner();
                if (pushedOwner.equals(owner)) sourcePush = frame;
                if (pushedOwner.equals(remoteOwner)) remotePush = frame;
            }
            assertNotNull(sourcePush);
            assertNotNull(remotePush);
            send(authority, secure, channel, info, session, 15, FrameType.PLAYER_PREFERENCES_ACK,
                    sourcePush.logicalMessageId(), "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertTrue(sent.stream().noneMatch(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                    && supersedingId.equals(frame.logicalMessageId())),
                    "bulk result must wait for the last backend ACK");
            send(authority, secure, channel, remoteBackendInfo, remoteSession, 6,
                    FrameType.PLAYER_PREFERENCES_ACK, remotePush.logicalMessageId(),
                    "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertEquals("OK", response(sent, codec, supersedingId).status());

            UUID finalTimeoutId = UUID.randomUUID();
            send(authority, secure, channel, info, session, 16, FrameType.PLAYER_PREFERENCES_SET,
                    finalTimeoutId, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminTranslationEnableAll(owner)));
            authority.tick(java.time.Instant.now().plusSeconds(9));
            PlayerPreferencesCodec.State timedOut = response(sent, codec, finalTimeoutId);
            assertEquals("PARTIAL", timedOut.status(),
                    "durable preferences with a missing Paper ACK must not be reported as success");
            assertTrue(timedOut.preferences().translationEnabled());
        }
    }

    @Test void migratingPendingPreferencePushUsesLatestStateAndKeepsNewerDestinationOperation() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID actorOnB = UUID.randomUUID();
        UUID firstIgnored = UUID.randomUUID();
        UUID secondIgnored = UUID.randomUUID();
        UUID thirdIgnored = UUID.randomUUID();
        AtomicReference<String> ownerServer = new AtomicReference<>("backend-a");
        ServerInfo infoA = new ServerInfo("backend-a", new InetSocketAddress("127.0.0.1", 25565));
        ServerInfo infoB = new ServerInfo("backend-b", new InetSocketAddress("127.0.0.1", 25566));
        ServerConnection connectionA = stub(ServerConnection.class, (method, args) ->
                method.getName().equals("getServerInfo") ? infoA : defaultValue(method.getReturnType()));
        ServerConnection connectionB = stub(ServerConnection.class, (method, args) ->
                method.getName().equals("getServerInfo") ? infoB : defaultValue(method.getReturnType()));
        com.velocitypowered.api.proxy.Player ownerPlayer = stub(com.velocitypowered.api.proxy.Player.class,
                (method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> owner;
                    case "getUsername" -> "Owner";
                    case "isActive" -> true;
                    case "getCurrentServer" -> Optional.of(ownerServer.get().equals("backend-a")
                            ? connectionA : connectionB);
                    default -> defaultValue(method.getReturnType());
                });
        com.velocitypowered.api.proxy.Player actorPlayer = stub(com.velocitypowered.api.proxy.Player.class,
                (method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> actorOnB;
                    case "getUsername" -> "Actor";
                    case "isActive" -> true;
                    case "getCurrentServer" -> Optional.of(connectionB);
                    default -> defaultValue(method.getReturnType());
                });
        List<com.velocitypowered.api.proxy.Player> onlinePlayers = List.of(ownerPlayer, actorPlayer);
        MinecraftChannelIdentifier channel = MinecraftChannelIdentifier.create(
                "lunachat", "network_v" + NetworkProtocol.VERSION);
        SecureFrameCodec secure = new SecureFrameCodec(NetworkProtocol.VERSION, new byte[32],
                new ReplayWindow(128), Clock.systemUTC());
        List<SecureFrame> sent = new ArrayList<>();
        List<SecureFrame> attemptsA = new ArrayList<>();
        List<SecureFrame> attemptsB = new ArrayList<>();
        List<RegisteredServer> backends = List.of(registered(infoA, sent, attemptsA, secure),
                registered(infoB, sent, attemptsB, secure));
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
            UUID sessionA = UUID.randomUUID();
            send(authority, secure, channel, infoA, sessionA, 1, FrameType.HELLO, null, new byte[0]);
            SecureFrame catalogA = sent.stream().filter(frame -> frame.type() == FrameType.STATE)
                    .findFirst().orElseThrow();
            send(authority, secure, channel, infoA, sessionA, 2, FrameType.STATE, null, catalogA.payload());

            UUID sessionB = UUID.randomUUID();
            send(authority, secure, channel, infoB, sessionB, 1, FrameType.HELLO, null, new byte[0]);
            SecureFrame catalogB = sent.stream().filter(frame -> frame.type() == FrameType.STATE)
                    .reduce((first, last) -> last).orElseThrow();
            send(authority, secure, channel, infoB, sessionB, 2, FrameType.STATE, null, catalogB.payload());

            PlayerPreferencesCodec codec = new PlayerPreferencesCodec();

            // An older admin update queues a push on A while the owner is there.
            UUID oldOperation = UUID.randomUUID();
            int beforeOldOperation = sent.size();
            send(authority, secure, channel, infoB, sessionB, 3, FrameType.PLAYER_PREFERENCES_SET,
                    oldOperation, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminIgnore(
                            owner, firstIgnored, true)));
            SecureFrame oldPush = preferencePush(sent, codec, oldOperation, owner, beforeOldOperation);
            assertEquals(Set.of(firstIgnored), codec.decodeState(oldPush.payload())
                    .preferences().adminIgnoredPlayers());

            // A newer update queues a destination push on B with both changes.
            ownerServer.set("backend-b");
            UUID newOperation = UUID.randomUUID();
            int beforeNewOperation = sent.size();
            send(authority, secure, channel, infoA, sessionA, 3, FrameType.PLAYER_PREFERENCES_SET,
                    newOperation, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminIgnore(
                            owner, secondIgnored, true)));
            SecureFrame newPush = preferencePush(sent, codec, newOperation, owner, beforeNewOperation);
            assertEquals(Set.of(firstIgnored, secondIgnored), codec.decodeState(newPush.payload())
                    .preferences().adminIgnoredPlayers());

            // A local update on B is answered directly and creates no push,
            // but it is now the durable state that any rehomed push must carry.
            UUID latestLocalOperation = UUID.randomUUID();
            send(authority, secure, channel, infoB, sessionB, 4, FrameType.PLAYER_PREFERENCES_SET,
                    latestLocalOperation, codec.encodeMutation(PlayerPreferencesCodec.Mutation.translationLanguage(
                            owner, "en")));
            assertEquals("OK", response(sent, codec, latestLocalOperation).status());

            // The delayed A push now follows the owner to B and collides with
            // the newer B push. The newer logical operation must remain active.
            authority.tick(Instant.now().plusSeconds(2));
            assertEquals("PARTIAL", response(sent, codec, oldOperation).status(),
                    "the superseded old operation must not report success");
            assertTrue(sent.stream().noneMatch(frame -> frame.type() == FrameType.PLAYER_PREFERENCES_STATE
                    && newOperation.equals(frame.logicalMessageId())),
                    "the newer operation must still wait for the surviving destination push ACK");
            assertTrue(attemptsB.stream().noneMatch(frame -> oldPush.logicalMessageId().equals(frame.logicalMessageId())),
                    "an old push must not replace the newer push at its destination");
            SecureFrame retriedNewPush = attemptsB.stream()
                    .filter(frame -> newPush.logicalMessageId().equals(frame.logicalMessageId()))
                    .reduce((first, last) -> last).orElseThrow();
            assertNotEquals(newPush.frameId(), retriedNewPush.frameId(),
                    "retry must retain logical identity while using a new frame identity");
            assertEquals(Set.of(firstIgnored, secondIgnored), codec.decodeState(retriedNewPush.payload())
                    .preferences().adminIgnoredPlayers());
            assertEquals("en", codec.decodeState(retriedNewPush.payload())
                    .preferences().translationLanguage(),
                    "the surviving destination push must carry the latest durable state");

            // A delayed ACK from A is ignored after rehoming; B's ACK completes
            // only the newer operation.
            send(authority, secure, channel, infoA, sessionA, 4, FrameType.PLAYER_PREFERENCES_ACK,
                    oldPush.logicalMessageId(), "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            send(authority, secure, channel, infoB, sessionB, 5, FrameType.PLAYER_PREFERENCES_ACK,
                    newPush.logicalMessageId(), "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            PlayerPreferencesCodec.State collisionCompleted = response(sent, codec, newOperation);
            assertEquals("OK", collisionCompleted.status());
            assertEquals("en", collisionCompleted.preferences().translationLanguage(),
                    "the newer operation's response must also reflect its refreshed snapshot");

            // Also cover a rehome with no destination push: a later local
            // mutation is returned immediately on B, and the old queued push
            // must be refreshed from the durable store before retrying there.
            ownerServer.set("backend-a");
            UUID rehomeOperation = UUID.randomUUID();
            int beforeRehomeOperation = sent.size();
            send(authority, secure, channel, infoB, sessionB, 6, FrameType.PLAYER_PREFERENCES_SET,
                    rehomeOperation, codec.encodeMutation(PlayerPreferencesCodec.Mutation.adminIgnore(
                            owner, thirdIgnored, true)));
            SecureFrame rehomePush = preferencePush(sent, codec, rehomeOperation, owner, beforeRehomeOperation);
            ownerServer.set("backend-b");
            UUID localOperation = UUID.randomUUID();
            send(authority, secure, channel, infoB, sessionB, 7, FrameType.PLAYER_PREFERENCES_SET,
                    localOperation, codec.encodeMutation(PlayerPreferencesCodec.Mutation.translationLanguage(
                            owner, "ja")));
            assertEquals("OK", response(sent, codec, localOperation).status());

            authority.tick(Instant.now().plusSeconds(2));
            SecureFrame rehomedPush = attemptsB.stream()
                    .filter(frame -> rehomePush.logicalMessageId().equals(frame.logicalMessageId()))
                    .reduce((first, last) -> last).orElseThrow();
            PlayerPreferencesCodec.Preferences latest = codec.decodeState(rehomedPush.payload()).preferences();
            assertEquals(Set.of(firstIgnored, secondIgnored, thirdIgnored), latest.adminIgnoredPlayers());
            assertEquals("ja", latest.translationLanguage());
            send(authority, secure, channel, infoB, sessionB, 8, FrameType.PLAYER_PREFERENCES_ACK,
                    rehomePush.logicalMessageId(), "APPLIED".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            PlayerPreferencesCodec.State completed = response(sent, codec, rehomeOperation);
            assertEquals("OK", completed.status());
            assertEquals("ja", completed.preferences().translationLanguage(),
                    "the completing response must not restore the stale pre-migration state");
        }
    }

    private static SecureFrame preferencePush(List<SecureFrame> frames, PlayerPreferencesCodec codec,
            UUID operationId, UUID owner, int startIndex) throws Exception {
        for (int i = startIndex; i < frames.size(); i++) {
            SecureFrame frame = frames.get(i);
            if (frame.type() != FrameType.PLAYER_PREFERENCES_STATE || frame.logicalMessageId() == null
                    || operationId.equals(frame.logicalMessageId())) continue;
            if (owner.equals(codec.decodeState(frame.payload()).preferences().owner())) return frame;
        }
        throw new AssertionError("preference push not found for owner " + owner);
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
            List<SecureFrame> attempts, SecureFrameCodec secure) {
        return registered(info, sent, attempts, secure, new AtomicBoolean(true));
    }

    private static RegisteredServer registered(ServerInfo info, List<SecureFrame> sent,
            List<SecureFrame> attempts, SecureFrameCodec secure, AtomicBoolean deliveryAllowed) {
        return stub(RegisteredServer.class, (method, args) -> switch (method.getName()) {
            case "getServerInfo" -> info;
            case "sendPluginMessage" -> {
                SecureFrame frame = secure.decode((byte[]) args[1]);
                attempts.add(frame);
                boolean delivered = deliveryAllowed.get();
                if (delivered) sent.add(frame);
                yield delivered;
            }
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
