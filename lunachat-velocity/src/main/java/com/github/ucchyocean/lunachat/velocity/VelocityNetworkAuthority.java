package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.core.InMemoryChannelDirectory;
import com.github.ucchyocean.lunachat.core.IntegrationRuntime;
import com.github.ucchyocean.lunachat.core.network.AcceptedMessageCodec;
import com.github.ucchyocean.lunachat.core.network.RoutedMessageCodec;
import com.github.ucchyocean.lunachat.core.network.ChannelStateCodec;
import com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec;
import com.github.ucchyocean.lunachat.core.network.ChannelCreateCodec;
import com.github.ucchyocean.lunachat.core.network.FrameAuthenticationException;
import com.github.ucchyocean.lunachat.core.network.FrameType;
import com.github.ucchyocean.lunachat.core.network.ReliableOutbox;
import com.github.ucchyocean.lunachat.core.network.ReplayWindow;
import com.github.ucchyocean.lunachat.core.network.ReplayFrameException;
import com.github.ucchyocean.lunachat.core.network.SecureFrame;
import com.github.ucchyocean.lunachat.core.network.SecureFrameCodec;
import com.github.ucchyocean.lunachat.core.network.PrivateMessageCodec;
import com.github.ucchyocean.lunachat.core.network.PresenceCodec;
import com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec;
import com.github.ucchyocean.lunachat.core.network.NetworkProtocol;
import com.github.ucchyocean.lunachat.core.network.ExternalTranslationDemandCodec;
import com.github.ucchyocean.lunachat.core.network.TranslationRpcCodec;
import com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import com.github.ucchyocean.lunachat.api.SourceLanguageDetector;
import com.github.ucchyocean.lunachat.api.RuntimeRole;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Velocity network authority and authenticated routing state machine. */
final class VelocityNetworkAuthority implements AutoCloseable {
    private record Session(UUID id, long epoch, long revision) {}
    private record PendingExternal(AcceptedMessage message, CompletableFuture<AcceptedMessage> completion) {}
    private enum LogicalAdmission { NEW, PENDING, DUPLICATE, FULL }
    private final ProxyServer proxy;
    private final Logger logger;
    private final ChannelIdentifier channel;
    private final int protocolVersion;
    private final AuthorityChannelStore store;
    private final AuthorityMembershipStore memberships;
    private final AuthorityPlayerPreferencesStore playerPreferenceStore;
    private final InMemoryChannelDirectory directory = new InMemoryChannelDirectory();
    private final SecureFrameCodec secure;
    private final AcceptedMessageCodec messages = new AcceptedMessageCodec();
    private final RoutedMessageCodec routedMessages = new RoutedMessageCodec();
    private final AuthoritySnapshotCodec channelStates = new AuthoritySnapshotCodec();
    private final ChannelCreateCodec channelCreates = new ChannelCreateCodec();
    private final PrivateMessageCodec privateMessages = new PrivateMessageCodec();
    private final PresenceCodec presences = new PresenceCodec();
    private final PlayerPreferencesCodec playerPreferences = new PlayerPreferencesCodec();
    private final ExternalTranslationDemandCodec externalTranslationDemands = new ExternalTranslationDemandCodec();
    private final TranslationRpcCodec translationRpc = new TranslationRpcCodec();
    private final TranslationPhraseCodec translationPhrases = new TranslationPhraseCodec();
    private volatile PresenceVisibilityProvider presenceVisibilityProvider;
    private record PendingPrivate(String sourceNode, String targetNode, UUID target, Instant expires, int attempts) {}
    private final Map<UUID, PendingPrivate> privatePending = new ConcurrentHashMap<>();
    private final Map<UUID, PrivateMessageCodec.Request> privateRequests = new ConcurrentHashMap<>();
    private final Map<UUID, SecureFrame> privateFrames = new ConcurrentHashMap<>();
    private record CreateKey(String node, UUID session, UUID request) {}
    private record CreateReceipt(ChannelCreateCodec.Request request, String result, Instant expires) {}
    private static final Duration PREFERENCE_PUSH_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration PREFERENCE_PUSH_RETRY = Duration.ofSeconds(1);
    private static final int MAX_PENDING_PREFERENCE_PUSHES = 4096;
    private static final int MAX_PENDING_PREFERENCE_OPERATIONS = 1024;
    private record PreferencePushKey(String node, UUID owner) {}
    private long preferencePushOrder;
    private static final class PendingPreferencePush {
        private final UUID id;
        private final UUID operationId;
        private final long order;
        private PreferencePushKey key;
        private PlayerPreferencesCodec.Preferences preferences;
        private final Instant expires;
        private Instant nextAttempt;
        private int attempts;
        private PendingPreferencePush(UUID id, UUID operationId, long order, PreferencePushKey key,
                PlayerPreferencesCodec.Preferences preferences, Instant expires, Instant nextAttempt) {
            this.id = id;
            this.operationId = operationId;
            this.order = order;
            this.key = key;
            this.preferences = preferences;
            this.expires = expires;
            this.nextAttempt = nextAttempt;
        }
    }
    private static final class PendingPreferenceOperation {
        private final String sourceNode;
        private final UUID sessionId;
        private final long epoch;
        private final UUID requestId;
        private PlayerPreferencesCodec.State response;
        private final Set<UUID> awaiting;
        private final Instant expires;
        private boolean failed;
        private PendingPreferenceOperation(String sourceNode, SecureFrame request,
                PlayerPreferencesCodec.State response, Set<UUID> awaiting, Instant expires, boolean failed) {
            this.sourceNode = sourceNode;
            this.sessionId = request.sessionId();
            this.epoch = request.epoch();
            this.requestId = request.logicalMessageId();
            this.response = response;
            this.awaiting = new HashSet<>(awaiting);
            this.expires = expires;
            this.failed = failed;
        }
    }
    private final Map<CreateKey, CreateReceipt> createReceipts = new LinkedHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, ReliableOutbox> outboxes = new ConcurrentHashMap<>();
    private final Map<String, ReliableOutbox> presenceOutboxes = new ConcurrentHashMap<>();
    private final java.util.Set<String> presenceResyncPending = ConcurrentHashMap.newKeySet();
    /**
     * External publishes remain pending until a Paper edge acknowledges that
     * LunaChat accepted and rendered the canonical message.  Putting a frame
     * in an outbox is transport admission only; it is not API admission.
     */
    private final Map<UUID, PendingExternal> pendingExternal = new ConcurrentHashMap<>();
    private final Map<UUID, PendingPreferencePush> pendingPreferencePushes = new LinkedHashMap<>();
    private final Map<PreferencePushKey, UUID> activePreferencePushes = new HashMap<>();
    private final Map<UUID, PendingPreferenceOperation> pendingPreferenceOperations = new LinkedHashMap<>();
    private final Map<UUID, Instant> inboundReceipts = new LinkedHashMap<>();
    private final Map<UUID, Instant> inboundPending = new LinkedHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final int pendingCapacity;
    private final int receiptCapacity;
    private final byte[] networkSecretFingerprint;
    private final IntegrationRuntime runtime;
    private volatile VelocityTranslationRuntime translationRuntime;
    private final VelocityTranslationPhraseStore translationPhraseStore;
    private record TranslationRequestKey(String node, UUID session, UUID request) {}
    private final java.util.Set<TranslationRequestKey> pendingTranslationRequests = ConcurrentHashMap.newKeySet();
    private static final int MAX_PENDING_TRANSLATION_REQUESTS = 512;
    private final java.util.concurrent.Semaphore translationSlots =
            new java.util.concurrent.Semaphore(MAX_PENDING_TRANSLATION_REQUESTS);
    private final ConcurrentHashMap<String, LongAdder> translationClosedReasons = new ConcurrentHashMap<>();
    private AutoCloseable externalTranslationDemandSubscription;

    VelocityNetworkAuthority(ProxyServer proxy, Logger logger, ChannelIdentifier channel,
            AuthorityChannelStore store, byte[] secret, int pendingCapacity, int receiptCapacity) throws IOException {
        this(proxy, logger, channel, store, secret, pendingCapacity, receiptCapacity,
                VelocityTranslationRuntime.disabled());
    }

    VelocityNetworkAuthority(ProxyServer proxy, Logger logger, ChannelIdentifier channel,
            AuthorityChannelStore store, byte[] secret, int pendingCapacity, int receiptCapacity,
            VelocityTranslationRuntime translationRuntime) throws IOException {
        this.proxy = proxy;
        this.logger = logger;
        this.channel = channel;
        this.protocolVersion = channel.getId().endsWith("network_v6") ? 6
                : channel.getId().endsWith("network_v7") ? 7
                : channel.getId().endsWith("network_v8") ? 8
                : channel.getId().endsWith("network_v9") ? 9 : NetworkProtocol.VERSION;
        this.store = store;
        this.memberships = new AuthorityMembershipStore(store.directory(), store.snapshot(), store.settings());
        this.playerPreferenceStore = new AuthorityPlayerPreferencesStore(store.directory());
        this.pendingCapacity = pendingCapacity;
        this.receiptCapacity = receiptCapacity;
        this.networkSecretFingerprint = fingerprint(secret);
        this.translationRuntime = Objects.requireNonNull(translationRuntime);
        this.translationPhraseStore = new VelocityTranslationPhraseStore(store.directory(), logger);
        directory.replace(store.snapshot());
        secure = new SecureFrameCodec(protocolVersion, secret, new ReplayWindow(receiptCapacity), Clock.systemUTC());
        proxy.getAllServers().forEach(server -> {
            String node = server.getServerInfo().getName();
            outboxes.put(node, new ReliableOutbox(pendingCapacity, 8, Duration.ofSeconds(1)));
            presenceOutboxes.put(node, new ReliableOutbox(pendingCapacity, 8, Duration.ofSeconds(1)));
        });
        runtime = IntegrationRuntime.authority(RuntimeRole.NETWORK_AUTHORITY, directory,
                new com.github.ucchyocean.lunachat.core.ExternalDeliverySink() {
                    @Override public java.util.concurrent.CompletionStage<AcceptedMessage> commit(AcceptedMessage message) {
                        return commitExternal(message, "");
                    }
                    @Override public java.util.concurrent.CompletionStage<AcceptedMessage> commit(
                            AcceptedMessage message, String sourceLanguage) {
                        return commitExternal(message, sourceLanguage);
                    }
                },
                Clock.systemUTC(), "velocity", pendingCapacity, receiptCapacity);
        externalTranslationDemandSubscription = runtime.observeExternalTranslationDemandChanges(
                this::publishExternalTranslationDemandSnapshot);
    }

    IntegrationRuntime runtime() { return runtime; }
    void setPresenceVisibilityProvider(PresenceVisibilityProvider provider) { presenceVisibilityProvider = provider; }
    synchronized java.util.List<com.github.ucchyocean.lunachat.api.ChannelDescriptor> channels() { return store.snapshot(); }
    synchronized AuthoritySnapshotCodec.Settings snapshotSettings() { return store.settings(); }
    @FunctionalInterface private interface StoreMutation { void run() throws IOException; }
    private synchronized void mutateStore(StoreMutation mutation) throws IOException {
        AuthorityChannelStore.State before = store.state();
        try { mutation.run(); refreshAuthority(); }
        catch (IOException failure) {
            try { store.restore(before); } catch (IOException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
    }
    synchronized void createChannel(String name, boolean external) throws IOException { mutateStore(() -> store.create(name, external)); }
    synchronized void deleteChannel(String name) throws IOException { mutateStore(() -> store.delete(name)); }
    synchronized void setAlias(String name, String alias) throws IOException { mutateStore(() -> store.alias(name, alias)); }
    synchronized void setSettings(String globalChannel, String defaultChannel, java.util.Set<String> force) throws IOException {
        mutateStore(() -> store.settings(globalChannel, defaultChannel, force));
    }
    /** Source-compatible test/migration helper: old default also denoted global. */
    synchronized void setSettings(String defaultChannel, java.util.Set<String> force) throws IOException {
        setSettings(defaultChannel, defaultChannel, force);
    }
    synchronized void setExternal(String name, boolean external) throws IOException { mutateStore(() -> store.external(name, external)); }
    synchronized void setJoinable(String name, boolean joinable) throws IOException {
        memberships.setJoinable(requireChannel(name).id(), joinable); publishAuthority();
    }
    synchronized void setPassword(String name, String password) throws IOException {
        if (password.length() > 64) throw new IOException("password exceeds 64 characters");
        updatePolicy(name, policy -> new AuthoritySnapshotCodec.Policy(policy.channel(), policy.moderators(), policy.banned(),
                policy.muted(), policy.banExpires(), policy.muteExpires(), password, policy.visible(), policy.worldRange()));
    }
    synchronized void setVisible(String name, boolean visible) throws IOException {
        updatePolicy(name, policy -> new AuthoritySnapshotCodec.Policy(policy.channel(), policy.moderators(), policy.banned(),
                policy.muted(), policy.banExpires(), policy.muteExpires(), policy.password(), visible, policy.worldRange()));
    }
    synchronized void setWorld(String name, boolean world) throws IOException {
        updatePolicy(name, policy -> new AuthoritySnapshotCodec.Policy(policy.channel(), policy.moderators(), policy.banned(),
                policy.muted(), policy.banExpires(), policy.muteExpires(), policy.password(), policy.visible(), world));
    }
    synchronized void setPlayerPolicy(String name, String field, UUID player, boolean enabled, Long expiry) throws IOException {
        updatePolicy(name, policy -> {
            Set<UUID> moderators = new HashSet<>(policy.moderators());
            Set<UUID> banned = new HashSet<>(policy.banned());
            Set<UUID> muted = new HashSet<>(policy.muted());
            Map<UUID, Long> banExpires = new HashMap<>(policy.banExpires());
            Map<UUID, Long> muteExpires = new HashMap<>(policy.muteExpires());
            Set<UUID> selected = switch (field) { case "moderator" -> moderators; case "ban" -> banned; case "mute" -> muted; default -> throw new IllegalArgumentException("unknown policy field"); };
            if (enabled) selected.add(player); else selected.remove(player);
            if (field.equals("ban")) { if (enabled && expiry != null) banExpires.put(player, expiry); else banExpires.remove(player); }
            if (field.equals("mute")) { if (enabled && expiry != null) muteExpires.put(player, expiry); else muteExpires.remove(player); }
            return new AuthoritySnapshotCodec.Policy(policy.channel(), moderators, banned, muted, banExpires, muteExpires,
                    policy.password(), policy.visible(), policy.worldRange());
        });
    }
    private void updatePolicy(String name, java.util.function.UnaryOperator<AuthoritySnapshotCodec.Policy> mutation) throws IOException {
        memberships.setPolicy(requireChannel(name).id(), mutation); publishAuthority();
    }
    private com.github.ucchyocean.lunachat.api.ChannelDescriptor requireChannel(String name) throws IOException {
        return store.find(name).orElseThrow(() -> new IOException("channel not found"));
    }
    private void publishAuthority() {
        directory.replace(store.snapshot());
        for (String node : sessions.keySet()) sendState(node);
    }
    synchronized String statusLine() {
        List<String> registeredNodes = proxy.getAllServers().stream()
                .map(server -> server.getServerInfo().getName()).sorted().toList();
        List<String> synchronizedNodes = registeredNodes.stream().filter(this::isCatalogSynchronized).toList();
        List<String> unsynchronizedNodes = registeredNodes.stream().filter(node -> !isCatalogSynchronized(node)).toList();
        VelocityTranslationRuntime translation = translationRuntime;
        return "LunaChat authority READY: channels=" + store.snapshot().size() + ", connectedBackends="
                + sessions.size() + ", synchronizedBackends=" + synchronizedNodes.size() + ", synchronizedNodes="
                + synchronizedNodes + ", unsynchronizedNodes=" + unsynchronizedNodes + ", revision="
                + memberships.snapshot().revision() + ", translation=" + translation.status()
                + ", translationClosedReasons=" + translationClosedReasons.entrySet().stream()
                        .filter(entry -> entry.getValue().sum() > 0)
                        .sorted(Map.Entry.comparingByKey())
                        .map(entry -> entry.getKey() + ":" + entry.getValue().sum()).toList()
                + ", translationPhrases=" + translationPhraseStore.list(0).total();
    }

    synchronized String reloadConfiguration() {
        byte[] candidateSecret = null;
        int candidatePending;
        int candidateReceipts;
        try {
            java.util.Properties networkConfig = new VelocityNetworkConfig(store.directory()).load();
            candidateSecret = LunaChatVelocity.resolveSecret(networkConfig);
            candidatePending = VelocityNetworkConfig.bounded(networkConfig, "maxPending", 256);
            candidateReceipts = VelocityNetworkConfig.bounded(networkConfig, "receiptCapacity", 4096);
        } catch (Exception invalidNetworkConfig) {
            if (candidateSecret != null) java.util.Arrays.fill(candidateSecret, (byte) 0);
            return "LunaChat config reload rejected; current config kept (network.properties is invalid)";
        }
        try {
            if (!MessageDigest.isEqual(networkSecretFingerprint, fingerprint(candidateSecret))
                    || candidatePending != pendingCapacity || candidateReceipts != receiptCapacity) {
                return "LunaChat config reload not applied: network.properties transport settings changed; "
                        + "restart Velocity and every Paper backend together. Other settings were left unchanged.";
            }
        } finally {
            java.util.Arrays.fill(candidateSecret, (byte) 0);
        }

        VelocityTranslationRuntime replacement = VelocityTranslationRuntime.load(store.directory(), logger);
        if (!replacement.canActivateAfterReload()) {
            String rejectedStatus = replacement.status();
            replacement.close();
            return "LunaChat translation config reload rejected; current config kept ("
                    + rejectedStatus + ")";
        }
        final int reloadedPhrases;
        try {
            reloadedPhrases = translationPhraseStore.reload();
        } catch (IOException failure) {
            replacement.close();
            return "LunaChat config reload rejected; current config kept (translation phrase file could not be read)";
        }
        VelocityTranslationRuntime previous = translationRuntime;
        if (previous != null) previous.retire();
        replacement.inheritRateBudget(previous);
        translationRuntime = replacement;
        return "LunaChat live config reloaded: " + replacement.status()
                + ", translationPhrases=" + reloadedPhrases
                + ". Active requests on the previous provider are draining; queued requests fall back to original text.";
    }

    private static byte[] fingerprint(byte[] secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
    private void refreshAuthority() throws IOException {
        memberships.refreshCatalog(store.snapshot(), store.settings());
        publishAuthority();
    }

    synchronized void handle(PluginMessageEvent event) {
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!(event.getSource() instanceof ServerConnection source)) return;
        String sourceNode = source.getServerInfo().getName();
        try {
            SecureFrame frame = secure.decode(event.getData());
            if (frame.type() == FrameType.HELLO) {
                Session existing = sessions.get(sourceNode);
                // A periodic heartbeat is not a new handshake. Replaying the
                // READY handshake here would reset Paper's synchronized flag.
                // A STATE response refreshes Paper's authority lease without
                // opening an unauthenticated window for in-flight messages.
                if (existing != null && existing.id().equals(frame.sessionId())
                        && existing.epoch() == frame.epoch() && isCatalogSynchronized(sourceNode)) {
                    sendState(sourceNode);
                    return;
                }
                sessions.put(sourceNode, new Session(frame.sessionId(), frame.epoch(), -1));
                sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.READY, null,
                        sourceNode.getBytes(StandardCharsets.UTF_8), Instant.now().plusSeconds(10));
                sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.STATE, null,
                        channelStates.encode(memberships.snapshot()), Instant.now().plusSeconds(30));
                sendExternalTranslationDemandState(sourceNode);
                return;
            }
            requireSession(sourceNode, frame);
            if (frame.type() == FrameType.STATE) {
                var acknowledged = channelStates.decode(frame.payload());
                if (acknowledged.revision() < memberships.snapshot().revision()) {
                    sendState(sourceNode);
                    return;
                }
                if (!memberships.snapshot().equals(acknowledged)) {
                    throw new FrameAuthenticationException("channel catalog acknowledgement mismatch");
                }
                Session session = sessions.get(sourceNode);
                boolean catalogWasSynchronized = isCatalogSynchronized(sourceNode);
                sessions.put(sourceNode, new Session(session.id(), session.epoch(), acknowledged.revision()));
                ReliableOutbox presenceOutbox = presenceOutboxes.get(sourceNode);
                boolean presenceResyncAcknowledged =
                        NetworkProtocol.PRESENCE_RESYNC_STATE_MARKER.equals(frame.logicalMessageId());
                boolean presenceDirectoryRebuilt = !catalogWasSynchronized || presenceResyncAcknowledged;
                if (presenceOutbox != null && presenceDirectoryRebuilt) {
                    presenceOutbox.clear();
                }
                if (presenceResyncAcknowledged) presenceResyncPending.remove(sourceNode);
                if (protocolVersion >= 7 && presenceDirectoryRebuilt) sendPresenceSnapshot(sourceNode);
            } else if (frame.type() == FrameType.MEMBER_CHANGE && frame.logicalMessageId() != null) {
                // Only authenticated server connections reach this path. Paper
                // invokes it after its existing command permissions/events.
                var change = channelStates.decodeChange(frame.payload());
                String result;
                try { result = memberships.change(change); }
                catch (IOException unavailable) {
                    logger.error("LunaChat membership update could not be persisted; existing state retained", unavailable);
                    result = "UNAVAILABLE";
                }
                sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.MEMBER_RESULT,
                        frame.logicalMessageId(), result.getBytes(StandardCharsets.UTF_8), Instant.now().plusSeconds(30));
                for (String node : sessions.keySet()) sendState(node);
            } else if ((frame.type() == FrameType.PLAYER_PREFERENCES_GET
                    || frame.type() == FrameType.PLAYER_PREFERENCES_SET) && frame.logicalMessageId() != null) {
                handlePlayerPreferences(sourceNode, frame);
            } else if (frame.type() == FrameType.TRANSLATION_REQUEST && frame.logicalMessageId() != null) {
                handleTranslationRequest(sourceNode, frame);
            } else if (frame.type() == FrameType.TRANSLATION_PHRASE_REQUEST
                    && frame.logicalMessageId() != null) {
                handleTranslationPhraseRequest(sourceNode, frame);
            } else if (frame.type() == FrameType.PLAYER_PREFERENCES_ACK && frame.logicalMessageId() != null) {
                handlePlayerPreferencesAck(sourceNode, frame);
            } else if (frame.type() == FrameType.CHANNEL_CREATE && frame.logicalMessageId() != null) {
                if (!isCatalogSynchronized(sourceNode)) return;
                var request = channelCreates.decode(frame.payload());
                createReceipts.values().removeIf(receipt -> !receipt.expires().isAfter(Instant.now()));
                var key = new CreateKey(sourceNode, frame.sessionId(), frame.logicalMessageId());
                var receipt = createReceipts.get(key);
                String result;
                if (receipt != null) {
                    if (!receipt.request().equals(request)) throw new FrameAuthenticationException("create request identity mismatch");
                    result = receipt.result();
                } else if (createReceipts.size() >= receiptCapacity) {
                    result = "UNAVAILABLE";
                } else if (store.find(request.name()).isPresent()) {
                    result = "EXISTS";
                } else {
                    try {
                        store.create(request.name(), request.acceptsExternalMessages());
                        refreshAuthority();
                        result = "APPLIED";
                    } catch (IOException unavailable) {
                        logger.error("LunaChat canonical channel could not be persisted; request rejected", unavailable);
                        result = "UNAVAILABLE";
                    }
                }
                if (receipt == null && !result.equals("UNAVAILABLE")) {
                    createReceipts.put(key, new CreateReceipt(request, result, frame.expiresAt().plusSeconds(30)));
                }
                sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.CHANNEL_CREATE_RESULT,
                        frame.logicalMessageId(), result.getBytes(StandardCharsets.UTF_8), Instant.now().plusSeconds(30));
            } else if (frame.type() == FrameType.MESSAGE && frame.logicalMessageId() != null) {
                if (!isCatalogSynchronized(sourceNode)) {
                    // requireSession already authenticated this sender. The
                    // outbox retries without an ACK after catalog sync finishes.
                    logger.debug("Deferred LunaChat message from {} pending catalog synchronization", sourceNode);
                    return;
                }
                RoutedMessageCodec.RoutedMessage routed = decodeRoutedMessage(frame.payload());
                AcceptedMessage accepted = routed.message();
                if (!frame.logicalMessageId().equals(accepted.messageId()) || !sourceNode.equals(accepted.sourceServerId())) {
                    throw new FrameAuthenticationException("message identity mismatch");
                }
                LogicalAdmission admission = reserveLogical(accepted.messageId(), accepted.expiresAt());
                if (admission == LogicalAdmission.DUPLICATE) {
                    sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.ACK, accepted.messageId(),
                            new byte[0], Instant.now().plusSeconds(30));
                } else if (admission == LogicalAdmission.NEW) {
                    runtime.authorityGateway().acceptAsync(accepted, routed.sourceLanguage(), routed.translations())
                            .whenComplete((admitted, failure) -> {
                        if (failure == null && Boolean.TRUE.equals(admitted)
                                && completeLogical(accepted.messageId(), accepted.expiresAt())) {
                            enqueueForOtherBackends(sourceNode, accepted, routed.sourceLanguage(), routed.translations());
                            sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.ACK, accepted.messageId(),
                                    new byte[0], Instant.now().plusSeconds(30));
                        } else {
                            releaseLogical(accepted.messageId());
                        }
                    });
                }
            } else if (frame.type() == FrameType.PRIVATE_REQUEST && frame.logicalMessageId() != null) {
                handlePrivateRequest(source, frame);
            } else if (frame.type() == FrameType.PRIVATE_ACK && frame.logicalMessageId() != null) {
                handlePrivateAck(sourceNode, frame);
            } else if (frame.type() == FrameType.PRESENCE_ACK && frame.logicalMessageId() != null) {
                logger.debug("Received PRESENCE_ACK from {}: eventId={}", sourceNode, frame.logicalMessageId());
                ReliableOutbox presenceOutbox = presenceOutboxes.get(sourceNode);
                if (presenceOutbox != null) presenceOutbox.acknowledge(frame.logicalMessageId());
            } else if (frame.type() == FrameType.ACK && frame.logicalMessageId() != null) {
                ReliableOutbox outbox = outboxes.get(sourceNode);
                byte[] proposedPayload = outbox == null ? null
                        : outbox.payload(frame.logicalMessageId(), Instant.now()).orElse(null);
                if (frame.payload().length == 0) {
                    if (proposedPayload == null) return;
                    AcceptedMessage proposed = decodeRoutedMessage(proposedPayload).message();
                    if (proposed.origin().kind() == com.github.ucchyocean.lunachat.api.OriginKind.EXTERNAL
                            || pendingExternal.containsKey(frame.logicalMessageId())) {
                        throw new FrameAuthenticationException("external acknowledgement payload is required");
                    }
                    outbox.acknowledge(frame.logicalMessageId());
                    return;
                }
                AcceptedMessage acknowledged = messages.decode(frame.payload());
                if (!frame.logicalMessageId().equals(acknowledged.messageId())) {
                    throw new FrameAuthenticationException("acknowledgement identity mismatch");
                }
                if (proposedPayload != null) validateStableIdentity(decodeRoutedMessage(proposedPayload).message(), acknowledged);
                PendingExternal pending = validateExternalAcknowledgement(acknowledged);
                if (outbox != null) outbox.acknowledge(frame.logicalMessageId());
                completeExternalAcknowledgement(pending, acknowledged);
            }
        } catch (ReplayFrameException replay) {
            logger.debug("Discarded replayed LunaChat frame from {}", sourceNode);
        } catch (Exception rejected) {
            sessions.remove(sourceNode);
            logger.warn("Rejected LunaChat frame from {}: {}", sourceNode, rejected.getMessage());
        }
    }

    private void handleTranslationRequest(String sourceNode, SecureFrame frame) throws IOException {
        TranslationRpcCodec.Request request = translationRpc.decodeRequest(frame.payload());
        VelocityTranslationRuntime requestRuntime = translationRuntime;
        TranslationRequestKey key = new TranslationRequestKey(sourceNode, frame.sessionId(), frame.logicalMessageId());
        if (!isCatalogSynchronized(sourceNode)) {
            rejectTranslationRequest(sourceNode, frame, request, "CATALOG_NOT_SYNCHRONIZED");
            return;
        }
        if (!translationSlots.tryAcquire()) {
            sendTranslationResult(sourceNode, frame, request.text(), TranslationResult.Status.FALLBACK_OVERLOADED);
            return;
        }
        if (!pendingTranslationRequests.add(key)) {
            translationSlots.release();
            sendTranslationResult(sourceNode, frame, request.text(), TranslationResult.Status.FALLBACK_OVERLOADED);
            return;
        }

        LanguageTag target = LanguageTag.parse(request.targetLanguage()).orElse(null);
        if (request.recipient() != null) {
            var player = proxy.getPlayer(request.recipient()).orElse(null);
            if (player == null || !player.isActive() || !sourceNode.equals(currentServerName(player))) {
                rejectTranslationRequest(key, sourceNode, frame, request, "RECIPIENT_UNAVAILABLE_OR_MOVED");
                return;
            }
            PlayerPreferencesCodec.Preferences preferences = playerPreferenceStore.get(request.recipient());
            LanguageTag requestedTarget = requestRuntime.resolveAllowedLanguage(target);
            LanguageTag selectedPreference = preferences.translationLanguage() == null ? null
                    : requestRuntime.resolveAllowedLanguage(
                            LanguageTag.parse(preferences.translationLanguage()).orElse(null));
            // Paper observes the connected client's locale directly and selects
            // the target for each local recipient. Velocity's effective locale
            // may still be the proxy fallback during join/transfer, so using it
            // as a second authority creates false CLOSED results. An explicit
            // persisted user choice remains authoritative on both sides.
            if (!preferences.translationEnabled()) {
                rejectTranslationRequest(key, sourceNode, frame, request, "TRANSLATION_DISABLED");
                return;
            }
            if (requestedTarget == null) {
                rejectTranslationRequest(key, sourceNode, frame, request, "TARGET_LANGUAGE_NOT_ALLOWED");
                return;
            }
            if (preferences.translationLanguage() != null
                    && (selectedPreference == null || !sameLanguage(selectedPreference, requestedTarget))) {
                rejectTranslationRequest(key, sourceNode, frame, request, "EXPLICIT_TARGET_MISMATCH");
                return;
            }
            target = requestedTarget;
        } else {
            com.github.ucchyocean.lunachat.api.ChannelId channelId;
            try { channelId = new com.github.ucchyocean.lunachat.api.ChannelId(request.channelId()); }
            catch (IllegalArgumentException invalid) {
                rejectTranslationRequest(key, sourceNode, frame, request, "EXTERNAL_CHANNEL_INVALID");
                return;
            }
            target = requestRuntime.resolveAllowedLanguage(target);
            if (target == null) {
                rejectTranslationRequest(key, sourceNode, frame, request, "TARGET_LANGUAGE_NOT_ALLOWED");
                return;
            }
            if (!externalTranslationDemanded(channelId, target)) {
                rejectTranslationRequest(key, sourceNode, frame, request, "NO_EXTERNAL_TRANSLATION_DEMAND");
                return;
            }
        }
        if (!requestRuntime.enabled()) {
            rejectTranslationRequest(key, sourceNode, frame, request, "TRANSLATION_DISABLED");
            return;
        }
        if (request.text().codePointCount(0, request.text().length())
                > requestRuntime.maximumMessageLength()) {
            rejectTranslationRequest(key, sourceNode, frame, request, "MESSAGE_TOO_LONG");
            return;
        }
        LanguageTag source = LanguageTag.parse(request.sourceLanguage()).orElseGet(() ->
                SourceLanguageDetector.detect(request.text()).flatMap(LanguageTag::parse).orElse(null));
        String sourceFailureReason = source == null ? "SOURCE_LANGUAGE_UNDETECTED" : "SOURCE_LANGUAGE_NOT_ALLOWED";
        source = requestRuntime.resolveAllowedLanguage(source);
        if (source == null) {
            rejectTranslationRequest(key, sourceNode, frame, request, sourceFailureReason);
            return;
        }
        String phrase = translationPhraseStore.find(request.text(), source, target);
        if (phrase != null) {
            completeTranslationRequest(key, sourceNode, frame, request,
                    TranslationResult.translated(phrase), null);
            return;
        }
        LanguageTag resolvedTarget = target;
        LanguageTag resolvedSource = source;
        requestRuntime.translate(request.text(), resolvedSource, resolvedTarget)
                .whenComplete((result, failure) -> {
                    TranslationResult completed = failure == null && result != null ? result
                            : TranslationResult.original(request.text(), TranslationResult.Status.FALLBACK_PROVIDER_ERROR);
                    if (!translationRequestStillValid(sourceNode, request, resolvedTarget, requestRuntime)) {
                        recordTranslationClosedReason("REQUEST_INVALIDATED");
                        completed = TranslationResult.original(request.text(), TranslationResult.Status.FALLBACK_CLOSED);
                    }
                    completeTranslationRequest(key, sourceNode, frame, request, completed, null, requestRuntime);
                });
    }

    private void rejectTranslationRequest(String sourceNode, SecureFrame frame,
            TranslationRpcCodec.Request request, String reason) {
        recordTranslationClosedReason(reason);
        sendTranslationResult(sourceNode, frame, request.text(), TranslationResult.Status.FALLBACK_CLOSED);
    }

    private void rejectTranslationRequest(TranslationRequestKey key, String sourceNode, SecureFrame frame,
            TranslationRpcCodec.Request request, String reason) {
        recordTranslationClosedReason(reason);
        completeTranslationRequest(key, sourceNode, frame, request, null,
                TranslationResult.Status.FALLBACK_CLOSED);
    }

    private void recordTranslationClosedReason(String reason) {
        translationClosedReasons.computeIfAbsent(reason, ignored -> new LongAdder()).increment();
    }

    private void handleTranslationPhraseRequest(String sourceNode, SecureFrame frame) throws IOException {
        TranslationPhraseCodec.Request request = translationPhrases.decodeRequest(frame.payload());
        TranslationPhraseCodec.State response;
        if (!isCatalogSynchronized(sourceNode)) {
            response = new TranslationPhraseCodec.State("UNAVAILABLE", 0, List.of());
        } else {
            try {
                response = switch (request.action()) {
                    case LIST -> translationPhraseStore.list(request.offset());
                    case ADD -> translationPhraseStore.add(request);
                    case REMOVE -> translationPhraseStore.remove(request);
                };
            } catch (IOException unavailable) {
                logger.warn("Could not persist shared translation phrasebook from node {}: {}",
                        sourceNode, unavailable.getClass().getSimpleName());
                response = new TranslationPhraseCodec.State("UNAVAILABLE", 0, List.of());
            }
        }
        sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.TRANSLATION_PHRASE_STATE,
                frame.logicalMessageId(), translationPhrases.encodeState(response), Instant.now().plusSeconds(15));
    }

    private boolean translationRequestStillValid(String sourceNode, TranslationRpcCodec.Request request,
            LanguageTag expectedTarget, VelocityTranslationRuntime requestRuntime) {
        Session session = sessions.get(sourceNode);
        if (session == null || !isCatalogSynchronized(sourceNode)) return false;
        if (request.recipient() == null) {
            var channelId = new com.github.ucchyocean.lunachat.api.ChannelId(request.channelId());
            return externalTranslationDemanded(channelId, expectedTarget);
        }
        var player = proxy.getPlayer(request.recipient()).orElse(null);
        if (player == null || !player.isActive() || !sourceNode.equals(currentServerName(player))) return false;
        PlayerPreferencesCodec.Preferences preferences = playerPreferenceStore.get(request.recipient());
        if (!preferences.translationEnabled()) return false;
        LanguageTag allowedTarget = requestRuntime.resolveAllowedLanguage(expectedTarget);
        if (allowedTarget == null) return false;
        if (preferences.translationLanguage() == null) return true;
        LanguageTag selectedPreference = requestRuntime.resolveAllowedLanguage(
                LanguageTag.parse(preferences.translationLanguage()).orElse(null));
        return selectedPreference != null && sameLanguage(selectedPreference, allowedTarget);
    }

    private void completeTranslationRequest(TranslationRequestKey key, String sourceNode, SecureFrame frame,
            TranslationRpcCodec.Request request, TranslationResult result, TranslationResult.Status fallback) {
        completeTranslationRequest(key, sourceNode, frame, request, result, fallback, translationRuntime);
    }

    private void completeTranslationRequest(TranslationRequestKey key, String sourceNode, SecureFrame frame,
            TranslationRpcCodec.Request request, TranslationResult result, TranslationResult.Status fallback,
            VelocityTranslationRuntime outcomeRuntime) {
        if (pendingTranslationRequests.remove(key)) translationSlots.release();
        TranslationResult response = result == null
                ? TranslationResult.original(request.text(), fallback == null
                        ? TranslationResult.Status.FALLBACK_CLOSED : fallback) : result;
        Session current = sessions.get(sourceNode);
        if (current == null || !current.id().equals(frame.sessionId()) || current.epoch() != frame.epoch()) return;
        if (outcomeRuntime != null) outcomeRuntime.recordOutcome(response, logger);
        sendTranslationResult(sourceNode, frame, response.text(), response.status());
    }

    private void sendTranslationResult(String sourceNode, SecureFrame request, String text,
            TranslationResult.Status status) {
        try {
            sendNow(sourceNode, request.sessionId(), request.epoch(), FrameType.TRANSLATION_RESULT,
                    request.logicalMessageId(), translationRpc.encodeResult(new TranslationResult(text, status)),
                    Instant.now().plusSeconds(10));
        } catch (RuntimeException invalidResult) {
            logger.warn("Could not encode LunaChat translation response for node {}: {}",
                    sourceNode, invalidResult.getClass().getSimpleName());
        }
    }

    private static String currentServerName(com.velocitypowered.api.proxy.Player player) {
        return player.getCurrentServer().map(connection -> connection.getServerInfo().getName()).orElse("");
    }

    private static boolean sameLanguage(LanguageTag first, LanguageTag second) {
        java.util.Locale a = java.util.Locale.forLanguageTag(first.value());
        java.util.Locale b = java.util.Locale.forLanguageTag(second.value());
        return a.getLanguage().equalsIgnoreCase(b.getLanguage())
                && (a.getScript().isEmpty() || b.getScript().isEmpty()
                        || a.getScript().equalsIgnoreCase(b.getScript()));
    }

    private boolean externalTranslationDemanded(com.github.ucchyocean.lunachat.api.ChannelId channel,
            LanguageTag target) {
        return runtime.externalTranslationDemandSnapshot().getOrDefault(channel, Set.of()).stream()
                .map(LanguageTag::parse).flatMap(Optional::stream)
                .anyMatch(demand -> sameLanguage(demand, target));
    }

    private void handlePlayerPreferences(String sourceNode, SecureFrame frame) throws IOException {
        UUID owner;
        String status;
        PlayerPreferencesCodec.Preferences value;
        Set<UUID> pushIds = Set.of();
        boolean pushUnavailable = false;
        if (frame.type() == FrameType.PLAYER_PREFERENCES_GET) {
            owner = playerPreferences.decodeRequest(frame.payload());
            value = playerPreferenceStore.get(owner);
            // Preference reads are independent of the channel catalog. The
            // authenticated session plus the live player-to-node check still
            // prevents a backend from reading another node's player's data.
            status = playerIsOnSource(owner, sourceNode) ? "OK" : "REJECTED";
        } else {
            PlayerPreferencesCodec.Mutation mutation = playerPreferences.decodeMutation(frame.payload());
            owner = mutation.owner();
            value = playerPreferenceStore.get(owner);
            if (!isCatalogSynchronized(sourceNode)) {
                status = "UNAVAILABLE";
            } else if (mutation.kind() != PlayerPreferencesCodec.MutationKind.ADMIN_IGNORE
                    && !playerIsOnSource(owner, sourceNode)) {
                status = "REJECTED";
            } else {
                try {
                    if (mutation.kind() == PlayerPreferencesCodec.MutationKind.ADMIN_TRANSLATION_ENABLE_ALL) {
                        Set<UUID> onlineOwners = proxy.getAllPlayers().stream()
                                .map(com.velocitypowered.api.proxy.Player::getUniqueId)
                                .collect(java.util.stream.Collectors.toUnmodifiableSet());
                        Map<UUID, PlayerPreferencesCodec.Preferences> onlineStates =
                                playerPreferenceStore.enableTranslationForAll(onlineOwners);
                        value = playerPreferenceStore.get(owner);
                        PreferencePushBatch batch = queuePlayerPreferencesToOnlinePlayers(
                                onlineStates, frame.logicalMessageId(), Instant.now());
                        pushIds = batch.ids();
                        pushUnavailable = batch.unavailable();
                    } else {
                        value = playerPreferenceStore.update(mutation);
                    }
                    status = "OK";
                    if (mutation.kind() == PlayerPreferencesCodec.MutationKind.ADMIN_IGNORE) {
                        PreferencePushBatch batch = queuePlayerPreferencesToOwner(
                                sourceNode, owner, value, frame.logicalMessageId(), Instant.now());
                        pushIds = batch.ids();
                        pushUnavailable = batch.unavailable();
                    }
                } catch (IOException unavailable) {
                    logger.error("LunaChat player preferences could not be persisted; existing state retained", unavailable);
                    status = "UNAVAILABLE";
                }
            }
        }
        PlayerPreferencesCodec.State response = new PlayerPreferencesCodec.State(status, value);
        if ("OK".equals(status) && (!pushIds.isEmpty() || pushUnavailable)) {
            beginPlayerPreferenceOperation(sourceNode, frame, response, pushIds, pushUnavailable);
        } else {
            sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.PLAYER_PREFERENCES_STATE,
                    frame.logicalMessageId(), playerPreferences.encodeState(response), Instant.now().plusSeconds(15));
        }
    }

    private record PreferencePushBatch(Set<UUID> ids, boolean unavailable) {}

    /** Queues committed snapshots to online owners; successful command results wait for Paper ACKs. */
    private PreferencePushBatch queuePlayerPreferencesToOnlinePlayers(
            Map<UUID, PlayerPreferencesCodec.Preferences> onlineStates, UUID operationId, Instant now) {
        Set<UUID> ids = new LinkedHashSet<>();
        boolean unavailable = false;
        if (onlineStates.size() > MAX_PENDING_PREFERENCE_PUSHES) {
            return new PreferencePushBatch(Set.of(), true);
        }
        for (Map.Entry<UUID, PlayerPreferencesCodec.Preferences> entry : onlineStates.entrySet()) {
            UUID owner = entry.getKey();
            PlayerPreferencesCodec.Preferences value = entry.getValue();
            var player = proxy.getPlayer(owner).orElse(null);
            String node = player == null || !player.isActive() ? null : player.getCurrentServer()
                    .map(server -> server.getServerInfo().getName()).orElse(null);
            // A player who disconnected after the durable write reloads the latest state on join.
            if (node == null) continue;
            UUID id = queuePlayerPreferencePush(node, operationId, value, now);
            if (id == null) unavailable = true;
            else ids.add(id);
        }
        return new PreferencePushBatch(Set.copyOf(ids), unavailable);
    }

    /** Admin-owned ignore updates may target an offline player or a player on another Paper backend. */
    private PreferencePushBatch queuePlayerPreferencesToOwner(String sourceNode, UUID owner,
            PlayerPreferencesCodec.Preferences value, UUID operationId, Instant now) {
        var player = proxy.getPlayer(owner).orElse(null);
        String node = player == null ? null : player.getCurrentServer()
                .map(server -> server.getServerInfo().getName()).orElse(null);
        if (node == null || node.equals(sourceNode)) return new PreferencePushBatch(Set.of(), false);
        UUID id = queuePlayerPreferencePush(node, operationId, value, now);
        return id == null ? new PreferencePushBatch(Set.of(), true)
                : new PreferencePushBatch(Set.of(id), false);
    }

    private synchronized UUID queuePlayerPreferencePush(String node, UUID operationId,
            PlayerPreferencesCodec.Preferences value, Instant now) {
        if (node == null || node.isBlank() || operationId == null) return null;
        PreferencePushKey key = new PreferencePushKey(node, value.owner());
        UUID currentId = activePreferencePushes.get(key);
        if (pendingPreferencePushes.size() >= MAX_PENDING_PREFERENCE_PUSHES && currentId == null) return null;
        UUID id = UUID.randomUUID();
        UUID supersededId = activePreferencePushes.put(key, id);
        if (supersededId != null) {
            PendingPreferencePush superseded = pendingPreferencePushes.remove(supersededId);
            if (superseded != null) {
                PendingPreferenceOperation oldOperation = pendingPreferenceOperations.get(superseded.operationId);
                if (oldOperation != null) {
                    oldOperation.failed = true;
                    oldOperation.awaiting.remove(supersededId);
                    if (oldOperation.awaiting.isEmpty()) finishPlayerPreferenceOperation(oldOperation, true, now);
                }
            }
        }
        Instant expires = now.plus(PREFERENCE_PUSH_TIMEOUT);
        pendingPreferencePushes.put(id, new PendingPreferencePush(id, operationId, ++preferencePushOrder, key, value,
                expires, now));
        return id;
    }

    private synchronized void beginPlayerPreferenceOperation(String sourceNode, SecureFrame request,
            PlayerPreferencesCodec.State response, Set<UUID> pushIds, boolean unavailable) {
        Instant now = Instant.now();
        if (pendingPreferenceOperations.size() >= MAX_PENDING_PREFERENCE_OPERATIONS) {
            pushIds.forEach(this::removePlayerPreferencePush);
            sendNow(sourceNode, request.sessionId(), request.epoch(), FrameType.PLAYER_PREFERENCES_STATE,
                    request.logicalMessageId(), playerPreferences.encodeState(new PlayerPreferencesCodec.State(
                            "PARTIAL", response.preferences())), now.plusSeconds(15));
            return;
        }
        PendingPreferenceOperation operation = new PendingPreferenceOperation(sourceNode, request,
                response, pushIds, now.plus(PREFERENCE_PUSH_TIMEOUT), unavailable);
        pendingPreferenceOperations.put(request.logicalMessageId(), operation);
        for (UUID pushId : pushIds) {
            PendingPreferencePush push = pendingPreferencePushes.get(pushId);
            if (push != null) attemptPlayerPreferencePush(push, now);
        }
        if (operation.awaiting.isEmpty()) finishPlayerPreferenceOperation(operation, operation.failed, now);
    }

    private synchronized void handlePlayerPreferencesAck(String sourceNode, SecureFrame frame)
            throws FrameAuthenticationException {
        PendingPreferencePush push = pendingPreferencePushes.get(frame.logicalMessageId());
        if (push == null) return;
        // A player may have moved while a retry was in flight; that old backend's
        // ACK is stale and must not tear down an otherwise valid session.
        if (!push.key.node().equals(sourceNode)) return;
        String status = new String(frame.payload(), StandardCharsets.UTF_8);
        if ("RETRY".equals(status)) {
            push.nextAttempt = Instant.now();
            return;
        }
        if (!"APPLIED".equals(status)) {
            throw new FrameAuthenticationException("invalid player preference acknowledgement status");
        }
        if (!pendingPreferencePushes.containsKey(push.id)) return;
        removePlayerPreferencePush(push.id);
        PendingPreferenceOperation operation = pendingPreferenceOperations.get(push.operationId);
        if (operation != null) {
            operation.awaiting.remove(push.id);
            if (operation.awaiting.isEmpty()) finishPlayerPreferenceOperation(operation, operation.failed, Instant.now());
        }
    }

    private synchronized void processPlayerPreferencePushes(Instant now) {
        for (PendingPreferenceOperation operation : new ArrayList<>(pendingPreferenceOperations.values())) {
            if (!operation.expires.isAfter(now)) finishPlayerPreferenceOperation(operation, true, now);
        }
        for (PendingPreferencePush push : new ArrayList<>(pendingPreferencePushes.values())) {
            if (!pendingPreferencePushes.containsKey(push.id)) continue;
            if (!push.expires.isAfter(now)) continue;
            var owner = proxy.getPlayer(push.key.owner()).orElse(null);
            if (owner == null || !owner.isActive()) {
                completePlayerPreferencePush(push, now);
                continue;
            }
            String currentNode = owner.getCurrentServer()
                    .map(server -> server.getServerInfo().getName()).orElse(null);
            if (currentNode == null) continue;
            if (!currentNode.equals(push.key.node())) {
                PreferencePushKey nextKey = new PreferencePushKey(currentNode, push.key.owner());
                PlayerPreferencesCodec.Preferences latest = playerPreferenceStore.get(push.key.owner());
                UUID supersededId = activePreferencePushes.get(nextKey);
                PendingPreferencePush superseded = supersededId == null || supersededId.equals(push.id)
                        ? null : pendingPreferencePushes.get(supersededId);
                if (superseded != null) {
                    // The destination may already have a push from a newer
                    // preference mutation. Keep the newer operation's ID and
                    // ACK contract, but refresh its payload from the durable
                    // authority store so it cannot deliver a stale snapshot.
                    if (superseded.order > push.order) {
                        refreshPlayerPreferencePush(superseded, latest);
                        retirePlayerPreferencePush(push, now);
                        continue;
                    }
                    retirePlayerPreferencePush(superseded, now);
                } else if (supersededId != null && !supersededId.equals(push.id)) {
                    // Repair an orphaned key defensively before rehoming.
                    activePreferencePushes.remove(nextKey, supersededId);
                }
                activePreferencePushes.remove(push.key, push.id);
                push.key = nextKey;
                refreshPlayerPreferencePush(push, latest);
                activePreferencePushes.put(nextKey, push.id);
                push.nextAttempt = now;
            }
            if (!push.nextAttempt.isAfter(now)) attemptPlayerPreferencePush(push, now);
        }
    }

    private void attemptPlayerPreferencePush(PendingPreferencePush push, Instant now) {
        Session session = sessions.get(push.key.node());
        if (session != null && isCatalogSynchronized(push.key.node())) {
            PlayerPreferencesCodec.State state = new PlayerPreferencesCodec.State("OK", push.preferences);
            if (!sendNow(push.key.node(), session.id(), session.epoch(), FrameType.PLAYER_PREFERENCES_STATE,
                    push.id, playerPreferences.encodeState(state), push.expires)) {
                logger.debug("Player-preference snapshot send deferred: node={}, owner={}",
                        push.key.node(), push.key.owner());
            }
            push.attempts++;
        }
        push.nextAttempt = now.plus(PREFERENCE_PUSH_RETRY);
    }

    private synchronized void finishPlayerPreferenceOperation(PendingPreferenceOperation operation,
            boolean unavailable, Instant now) {
        if (!pendingPreferenceOperations.remove(operation.requestId, operation)) return;
        for (UUID pushId : new ArrayList<>(operation.awaiting)) removePlayerPreferencePush(pushId);
        String status = unavailable ? "PARTIAL" : operation.response.status();
        PlayerPreferencesCodec.State response = new PlayerPreferencesCodec.State(status,
                operation.response.preferences());
        sendNow(operation.sourceNode, operation.sessionId, operation.epoch, FrameType.PLAYER_PREFERENCES_STATE,
                operation.requestId, playerPreferences.encodeState(response), now.plusSeconds(15));
    }

    private synchronized void removePlayerPreferencePush(UUID id) {
        PendingPreferencePush removed = pendingPreferencePushes.remove(id);
        if (removed != null) activePreferencePushes.remove(removed.key, id);
    }

    /** Retires a superseded push without letting its operation report success. */
    private synchronized void retirePlayerPreferencePush(PendingPreferencePush push, Instant now) {
        if (!pendingPreferencePushes.containsKey(push.id)) return;
        removePlayerPreferencePush(push.id);
        PendingPreferenceOperation operation = pendingPreferenceOperations.get(push.operationId);
        if (operation != null) {
            operation.failed = true;
            operation.awaiting.remove(push.id);
            if (operation.awaiting.isEmpty()) finishPlayerPreferenceOperation(operation, true, now);
        }
    }

    private void refreshPlayerPreferencePush(PendingPreferencePush push,
            PlayerPreferencesCodec.Preferences latest) {
        push.preferences = latest;
        PendingPreferenceOperation operation = pendingPreferenceOperations.get(push.operationId);
        if (operation != null) {
            operation.response = new PlayerPreferencesCodec.State(operation.response.status(), latest);
        }
    }

    private synchronized void completePlayerPreferencePush(PendingPreferencePush push, Instant now) {
        if (pendingPreferencePushes.remove(push.id) == null) return;
        activePreferencePushes.remove(push.key, push.id);
        PendingPreferenceOperation operation = pendingPreferenceOperations.get(push.operationId);
        if (operation != null) {
            operation.awaiting.remove(push.id);
            if (operation.awaiting.isEmpty()) finishPlayerPreferenceOperation(operation, operation.failed, now);
        }
    }

    private boolean playerIsOnSource(UUID owner, String sourceNode) {
        var player = proxy.getPlayer(owner).orElse(null);
        return player != null && player.isActive() && player.getCurrentServer()
                .map(server -> server.getServerInfo().getName().equals(sourceNode)).orElse(false);
    }

    private void handlePrivateRequest(ServerConnection source, SecureFrame frame) throws IOException, FrameAuthenticationException {
        PrivateMessageCodec.Request request = privateMessages.decodeRequest(frame.payload());
        logger.debug("PM request received: requestId={}, sourceNode={}", frame.logicalMessageId(), source.getServerInfo().getName());
        var sender = proxy.getPlayer(request.sender()).orElse(null);
        String sourceNode = source.getServerInfo().getName();
        PrivateSenderValidation.Result senderValidation = PrivateSenderValidation.validate(
                sender == null ? null : new PrivateSenderValidation.PlayerState(sender.getUniqueId(),
                        sender.getUsername(), sender.getCurrentServer().map(s -> s.getServerInfo().getName()).orElse(null), sender.isActive()),
                request.sender(), request.senderName(), sourceNode);
        if (!senderValidation.accepted()) {
            logger.info("PM sender rejected: requestId={}, reason={}", frame.logicalMessageId(), senderValidation.reason());
            sendPrivateResult(sourceNode, frame, senderValidation.resultStatus(), null, "", null);
            return;
        }
        var matches = proxy.getAllPlayers().stream()
                .filter(player -> player.getUsername().equalsIgnoreCase(request.targetName())).toList();
        if (matches.size() != 1) { sendNow(sourceNode, frame.sessionId(), frame.epoch(), FrameType.PRIVATE_RESULT,
                frame.logicalMessageId(), privateMessages.encode(new PrivateMessageCodec.Result("NOT_FOUND", null, "", null)), Instant.now().plusSeconds(10)); return; }
        var target = matches.iterator().next();
        if (target.getUniqueId().equals(request.sender())) { sendPrivateResult(sourceNode, frame, "SELF", null, "", null); return; }
        PresenceCodec.Visibility visibility = visibilityOf(target);
        if (visibility != PresenceCodec.Visibility.PUBLIC) {
            logger.info("PM visibility rejected: requestId={}, state={}", frame.logicalMessageId(), visibility);
            sendPrivateResult(sourceNode, frame, "NOT_FOUND", null, "", null); return;
        }
        var current = target.getCurrentServer();
        if (current.isEmpty()) { sendPrivateResult(sourceNode, frame, "NOT_FOUND", null, "", null); return; }
        String targetNode = current.get().getServerInfo().getName();
        if (!isCatalogSynchronized(targetNode)) { sendPrivateResult(sourceNode, frame, "BACKEND_UNAVAILABLE", null, "", null); return; }
        if (request.content().isEmpty()) {
            // `/tell <player>` opens the reply target without sending an empty chat message.
            sendPrivateResult(sourceNode, frame, "READY", target.getUniqueId(), target.getUsername(), null);
            logger.debug("PM conversation opened: requestId={}, sourceNode={}, targetNode={}",
                    frame.logicalMessageId(), sourceNode, targetNode);
            return;
        }
        privatePending.put(frame.logicalMessageId(), new PendingPrivate(sourceNode, targetNode, target.getUniqueId(), frame.expiresAt(), 0));
        privateRequests.put(frame.logicalMessageId(), request); privateFrames.put(frame.logicalMessageId(), frame);
        logger.debug("PM delivery queued: requestId={}, sourceNode={}, targetNode={}", frame.logicalMessageId(),
                sourceNode, targetNode);
        sendPrivateDelivery(frame.logicalMessageId(), frame, request, target.getUniqueId(), target.getUsername(), targetNode);
    }

    private void sendPrivateDelivery(UUID id, SecureFrame requestFrame, PrivateMessageCodec.Request request, UUID target, String targetName, String node) {
        Session session = sessions.get(node); if (session == null) return;
        sendNow(node, session.id(), session.epoch(), FrameType.PRIVATE_DELIVERY, id,
                privateMessages.encode(new PrivateMessageCodec.Delivery(request.sender(), request.senderName(), target,
                        targetName, request.content(), request.sourceLanguage())), requestFrame.expiresAt());
    }

    private void handlePrivateAck(String targetNode, SecureFrame frame) throws IOException, FrameAuthenticationException {
        PendingPrivate pending = privatePending.get(frame.logicalMessageId());
        if (pending == null) return;
        if (!pending.targetNode().equals(targetNode)) return;
        String status = new String(frame.payload(), StandardCharsets.UTF_8);
        if (!Set.of("DELIVERED", "NOT_FOUND", "RENDER_FAILED").contains(status)) {
            throw new FrameAuthenticationException("invalid private acknowledgement status");
        }
        PrivateMessageCodec.Request request = privateRequests.get(frame.logicalMessageId());
        privatePending.remove(frame.logicalMessageId()); privateRequests.remove(frame.logicalMessageId()); privateFrames.remove(frame.logicalMessageId());
        Session source = sessions.get(pending.sourceNode()); if (source == null) return;
        sendNow(pending.sourceNode(), source.id(), source.epoch(), FrameType.PRIVATE_RESULT, frame.logicalMessageId(),
                privateMessages.encode(new PrivateMessageCodec.Result(status, pending.target(),
                        request == null ? "" : request.targetName(), null)), Instant.now().plusSeconds(10));
        logger.debug("PM delivery result: requestId={}, status={}", frame.logicalMessageId(), status);
    }

    private void sendPrivateResult(String node, SecureFrame frame, String status, UUID target, String name, String content) {
        Session session=sessions.get(node); if(session!=null) sendNow(node,session.id(),session.epoch(),FrameType.PRIVATE_RESULT,frame.logicalMessageId(),privateMessages.encode(new PrivateMessageCodec.Result(status,target,name,content)),Instant.now().plusSeconds(10));
    }

    private synchronized CompletableFuture<AcceptedMessage> commitExternal(AcceptedMessage message) {
        return commitExternal(message, "");
    }

    private synchronized CompletableFuture<AcceptedMessage> commitExternal(AcceptedMessage message, String sourceLanguage) {
        AcceptedMessage canonical = messages.canonicalize(message);
        CompletableFuture<AcceptedMessage> completion = new CompletableFuture<>();
        PendingExternal pending = new PendingExternal(canonical, completion);
        pendingExternal.put(canonical.messageId(), pending);
        int committed = 0;
        Instant now = Instant.now();
        boolean hasSynchronizedBackend = outboxes.keySet().stream().anyMatch(this::isCatalogSynchronized);
        if (hasSynchronizedBackend) {
            byte[] payload = encodeRoutedMessage(canonical, sourceLanguage);
            List<String> rejectedBackends = new ArrayList<>();
            for (Map.Entry<String, ReliableOutbox> entry : outboxes.entrySet()) {
                // Include cold backends in bounded coverage; tick() waits for
                // their session/catalog handshake before attempting delivery.
                if (entry.getValue().offer(canonical.messageId(), payload, canonical.expiresAt(), now)) {
                    committed++;
                } else {
                    rejectedBackends.add(entry.getKey());
                }
            }
            if (!rejectedBackends.isEmpty()) {
                logger.warn("External message {} admitted with partial backend coverage ({}/{}); rejected backends={}",
                        canonical.messageId(), committed, outboxes.size(), rejectedBackends.stream().sorted().toList());
            }
        }
        if (!hasSynchronizedBackend) logger.debug(
                "External message {} unavailable because no backend is synchronized: {}",
                canonical.messageId(), outboxes.keySet().stream().sorted().toList());
        if (committed == 0) {
            pendingExternal.remove(canonical.messageId(), pending);
            completion.complete(null);
        }
        return completion;
    }

    private PendingExternal validateExternalAcknowledgement(AcceptedMessage acknowledged)
            throws FrameAuthenticationException {
        PendingExternal pending = pendingExternal.get(acknowledged.messageId());
        if (pending != null) validateStableIdentity(pending.message(), acknowledged);
        return pending;
    }

    /** Completes API admission with the content finalized by the accepting Paper. */
    private void completeExternalAcknowledgement(PendingExternal pending, AcceptedMessage acknowledged) {
        if (pending == null) return;
        if (pendingExternal.remove(acknowledged.messageId(), pending)) {
            pending.completion().complete(acknowledged);
        }
    }

    private static void validateStableIdentity(AcceptedMessage proposed, AcceptedMessage acknowledged)
            throws FrameAuthenticationException {
        if (!proposed.messageId().equals(acknowledged.messageId())
                || !proposed.channelId().equals(acknowledged.channelId())
                || !proposed.origin().equals(acknowledged.origin())
                || !proposed.author().equals(acknowledged.author())
                || !proposed.sourceServerId().equals(acknowledged.sourceServerId())
                || !proposed.createdAt().equals(acknowledged.createdAt())
                || !proposed.expiresAt().equals(acknowledged.expiresAt())) {
            throw new FrameAuthenticationException("acknowledgement changed message identity");
        }
    }

    private void enqueueForOtherBackends(String sourceNode, AcceptedMessage message, String sourceLanguage,
            Map<String, String> translations) {
        AcceptedMessage canonical = messages.canonicalize(message);
        byte[] payload = encodeRoutedMessage(canonical, sourceLanguage, translations);
        Instant now = Instant.now();
        outboxes.forEach((node, outbox) -> {
            if (!node.equals(sourceNode) && !outbox.offer(canonical.messageId(), payload, canonical.expiresAt(), now)) {
                logger.warn("Network outbox for {} rejected logical message {}", node, canonical.messageId());
            }
        });
    }

    private RoutedMessageCodec.RoutedMessage decodeRoutedMessage(byte[] payload) throws IOException {
        if (protocolVersion < 9) return new RoutedMessageCodec.RoutedMessage(messages.decode(payload), "");
        return routedMessages.decode(payload);
    }

    private byte[] encodeRoutedMessage(AcceptedMessage message, String sourceLanguage) {
        return encodeRoutedMessage(message, sourceLanguage, Map.of());
    }

    private byte[] encodeRoutedMessage(AcceptedMessage message, String sourceLanguage,
            Map<String, String> translations) {
        if (protocolVersion < 9) return messages.encode(message);
        RoutedMessageCodec.RoutedMessage routed = new RoutedMessageCodec.RoutedMessage(
                message, sourceLanguage, translations);
        return protocolVersion < 14 ? routedMessages.encodeLegacy(routed) : routedMessages.encode(routed);
    }

    void tick() {
        tick(Instant.now());
    }

    void tick(Instant now) {
        java.util.Set<String> activeNodes = proxy.getAllServers().stream()
                .map(server -> server.getServerInfo().getName()).collect(java.util.stream.Collectors.toUnmodifiableSet());
        activeNodes.forEach(node -> outboxes.computeIfAbsent(node,
                ignored -> new ReliableOutbox(pendingCapacity, 8, Duration.ofSeconds(1))));
        activeNodes.forEach(node -> presenceOutboxes.computeIfAbsent(node,
                ignored -> new ReliableOutbox(pendingCapacity, 8, Duration.ofSeconds(1))));
        outboxes.keySet().stream().filter(node -> !activeNodes.contains(node)).toList().forEach(node -> {
            outboxes.remove(node);
            presenceOutboxes.remove(node);
            sessions.remove(node);
        });
        directory.replace(store.snapshot());
        synchronized (this) {
            pendingExternal.forEach((messageId, pending) -> {
                boolean queued = outboxes.values().stream().anyMatch(outbox -> outbox.contains(messageId, now));
                if ((!pending.message().expiresAt().isAfter(now) || !queued)
                        && pendingExternal.remove(messageId, pending)) {
                    pending.completion().complete(null);
                }
            });
        }
        synchronized (this) {
            inboundReceipts.values().removeIf(expiry -> !expiry.isAfter(now));
            inboundPending.values().removeIf(expiry -> !expiry.isAfter(now));
        }
        processPrivatePending(now);
        processPlayerPreferencePushes(now);
        outboxes.forEach((node, outbox) -> {
            Session session = sessions.get(node);
            if (session == null) return;
            if (!isCatalogSynchronized(node)) { sendState(node); return; }
            for (ReliableOutbox.Attempt attempt : outbox.pollDue(now, 32)) {
                sendAttempt(node, session, attempt);
            }
        });
        presenceOutboxes.forEach((node, outbox) -> {
            Session session = sessions.get(node);
            if (session == null || !isCatalogSynchronized(node)) return;
            for (ReliableOutbox.Attempt attempt : outbox.pollDue(now, 32)) {
                sendPresenceAttempt(node, session, attempt);
            }
        });
    }

    private void processPrivatePending(Instant now) {
        privatePending.forEach((id, pending) -> {
            if (!pending.expires().isAfter(now)) {
                completePrivateFailure(id, pending, "TIMEOUT");
                return;
            }
            var target = proxy.getPlayer(pending.target()).orElse(null);
            var current = target == null || !target.isActive() ? null : target.getCurrentServer().orElse(null);
            if (current == null) {
                completePrivateFailure(id, pending, "NOT_FOUND");
                return;
            }
            String node = current.getServerInfo().getName();
            if (node.equals(pending.targetNode())) return;
            if (pending.attempts() >= 1 || !isCatalogSynchronized(node)) {
                completePrivateFailure(id, pending, "BACKEND_UNAVAILABLE");
                return;
            }
            PrivateMessageCodec.Request request = privateRequests.get(id);
            SecureFrame requestFrame = privateFrames.get(id);
            PendingPrivate retried = new PendingPrivate(pending.sourceNode(), node, pending.target(),
                    pending.expires(), pending.attempts() + 1);
            if (request == null || requestFrame == null || !privatePending.replace(id, pending, retried)) return;
            sendPrivateDelivery(id, requestFrame, request, pending.target(), target.getUsername(), node);
        });
    }

    private void completePrivateFailure(UUID id, PendingPrivate pending, String status) {
        if (!privatePending.remove(id, pending)) return;
        PrivateMessageCodec.Request request = privateRequests.remove(id);
        SecureFrame requestFrame = privateFrames.remove(id);
        if (requestFrame == null) return;
        sendPrivateResult(pending.sourceNode(), requestFrame, status, pending.target(),
                request == null ? "" : request.targetName(), null);
        logger.debug("PM delivery result: requestId={}, status={}", id, status);
    }

    void publishPresence(PresenceCodec.Event event) {
        // JOIN/QUIT is intentionally Paper-local. Keep the Wire 9 PRESENCE
        // snapshot for tab completion, but never enqueue a network event that
        // could turn a backend switch into a cross-server MOVE notification.
        logger.debug("Ignored network presence publication: kind={}, player={}", event.kind(), event.player());
    }

    /** Wire 8 edges update the player directory without rendering JOIN/QUIT chat. */
    synchronized void refreshPlayerDirectory(com.velocitypowered.api.proxy.Player player, String server) {
        sendPlayerDirectoryUpdate(new PresenceCodec.Event(UUID.randomUUID(), player.getUniqueId(),
                player.getUsername(), PresenceCodec.Kind.SNAPSHOT, null, server, visibilityOf(player)));
    }

    synchronized void removePlayerFromDirectory(UUID player, String name) {
        sendPlayerDirectoryUpdate(new PresenceCodec.Event(UUID.randomUUID(), player, name,
                PresenceCodec.Kind.QUIT, null, null, PresenceCodec.Visibility.PUBLIC));
    }

    private void sendPlayerDirectoryUpdate(PresenceCodec.Event update) {
        if (protocolVersion < 8) return;
        byte[] payload = presences.encode(update);
        Instant now = Instant.now();
        sessions.forEach((node, session) -> {
            if (isCatalogSynchronized(node)) {
                ReliableOutbox outbox = presenceOutboxes.computeIfAbsent(node,
                        ignored -> new ReliableOutbox(pendingCapacity, 8, Duration.ofSeconds(1)));
                if (!outbox.offer(update.eventId(), payload, now.plusSeconds(10), now)) {
                    logger.warn("LunaChat presence outbox full; requesting a full player snapshot: node={}, player={}, kind={}",
                            node, update.player(), update.kind());
                    // A dropped QUIT could leave an offline name in Paper's
                    // tell suggestions. Force the existing catalog-ACK/full-
                    // snapshot flow to replace the directory from Velocity.
                    if (presenceResyncPending.add(node)) sendState(node);
                    return;
                }
                // Send the first attempt immediately; tick() retries until ACK.
                for (ReliableOutbox.Attempt attempt : outbox.pollDue(now, 32)) {
                    sendPresenceAttempt(node, session, attempt);
                }
            }
        });
    }

    private void sendPresenceSnapshot(String node) {
        Session session = sessions.get(node); if (session == null) return;
        proxy.getAllPlayers().forEach(player -> player.getCurrentServer().ifPresent(server -> {
            PresenceCodec.Visibility visibility = visibilityOf(player);
            PresenceCodec.Event snapshot = new PresenceCodec.Event(UUID.randomUUID(), player.getUniqueId(),
                    player.getUsername(), PresenceCodec.Kind.SNAPSHOT, null, server.getServerInfo().getName(), visibility);
            sendNow(node, session.id(), session.epoch(), FrameType.PRESENCE, snapshot.eventId(),
                    presences.encode(snapshot), Instant.now().plusSeconds(10));
        }));
    }

    private PresenceCodec.Visibility visibilityOf(com.velocitypowered.api.proxy.Player player) {
        PresenceVisibilityProvider provider = presenceVisibilityProvider;
        PresenceVisibilityPolicy.Decision decision = PresenceVisibilityPolicy.resolve(provider, player);
        if (decision.publicFallback()) {
            logger.warn("Presence snapshot visibility lookup failed; using PUBLIC fallback for online player {}",
                    player.getUniqueId());
        }
        return decision.visibility();
    }

    private synchronized LogicalAdmission reserveLogical(UUID logicalId, Instant expiry) {
        Instant now = Instant.now();
        inboundReceipts.values().removeIf(value -> !value.isAfter(now));
        inboundPending.values().removeIf(value -> !value.isAfter(now));
        if (inboundReceipts.containsKey(logicalId)) return LogicalAdmission.DUPLICATE;
        if (inboundPending.containsKey(logicalId)) return LogicalAdmission.PENDING;
        if (inboundReceipts.size() + inboundPending.size() >= receiptCapacity) return LogicalAdmission.FULL;
        inboundPending.put(logicalId, expiry);
        return LogicalAdmission.NEW;
    }

    private synchronized boolean completeLogical(UUID logicalId, Instant expiry) {
        if (inboundPending.remove(logicalId) == null || !expiry.isAfter(Instant.now())) return false;
        inboundReceipts.put(logicalId, expiry.plus(Duration.ofMinutes(5)));
        return true;
    }

    private synchronized void releaseLogical(UUID logicalId) {
        inboundPending.remove(logicalId);
    }

    private void requireSession(String node, SecureFrame frame) throws FrameAuthenticationException {
        Session expected = sessions.get(node);
        if (expected == null || !expected.id().equals(frame.sessionId()) || expected.epoch() != frame.epoch()) {
            throw new FrameAuthenticationException("unknown or stale session");
        }
    }

    private boolean isCatalogSynchronized(String node) {
        Session session = sessions.get(node);
        return session != null && session.revision() == memberships.snapshot().revision();
    }

    private void sendState(String node) {
        Session session = sessions.get(node);
        if (session != null) {
            UUID logicalId = presenceResyncPending.contains(node)
                    ? NetworkProtocol.PRESENCE_RESYNC_STATE_MARKER : null;
            sendNow(node, session.id(), session.epoch(), FrameType.STATE, logicalId,
                    channelStates.encode(memberships.snapshot()), Instant.now().plusSeconds(30));
            sendExternalTranslationDemandState(node);
        }
    }

    private synchronized void publishExternalTranslationDemandSnapshot(
            Map<com.github.ucchyocean.lunachat.api.ChannelId, Set<String>> demands) {
        if (protocolVersion < 15) return;
        for (String node : sessions.keySet()) sendExternalTranslationDemandState(node, demands);
    }

    private void sendExternalTranslationDemandState(String node) {
        sendExternalTranslationDemandState(node, runtime.externalTranslationDemandSnapshot());
    }

    private void sendExternalTranslationDemandState(String node,
            Map<com.github.ucchyocean.lunachat.api.ChannelId, Set<String>> demands) {
        if (protocolVersion < 15) return;
        Session session = sessions.get(node);
        if (session != null) sendNow(node, session.id(), session.epoch(), FrameType.EXTERNAL_TRANSLATION_DEMAND,
                null, externalTranslationDemands.encode(demands), Instant.now().plusSeconds(30));
    }

    private void sendAttempt(String node, Session session, ReliableOutbox.Attempt attempt) {
        SecureFrame frame = new SecureFrame(protocolVersion, session.id(), session.epoch(), attempt.sequence(), attempt.frameId(),
                attempt.logicalMessageId(), FrameType.MESSAGE, Instant.now(), attempt.expiresAt(), attempt.payload());
        boolean sent = proxy.getServer(node).map(server -> server.sendPluginMessage(channel, secure.encode(frame)))
                .orElse(false);
        if (!sent) {
            ReliableOutbox outbox = outboxes.get(node);
            if (outbox != null) outbox.rescheduleUnsent(attempt, Instant.now().plusSeconds(1));
            logger.debug("Message dispatch deferred because Velocity could not send the plugin message: node={}, logicalId={}",
                    node, attempt.logicalMessageId());
        }
    }

    private void sendPresenceAttempt(String node, Session session, ReliableOutbox.Attempt attempt) {
        SecureFrame frame = new SecureFrame(protocolVersion, session.id(), session.epoch(), attempt.sequence(),
                attempt.frameId(), attempt.logicalMessageId(), FrameType.PRESENCE, Instant.now(),
                attempt.expiresAt(), attempt.payload());
        logger.debug("Dispatching presence frame to node {}: frameId={}, logicalId={}, attempt={}",
                node, attempt.frameId(), attempt.logicalMessageId(), attempt.attempt());
        boolean sent = proxy.getServer(node).map(server -> server.sendPluginMessage(channel, secure.encode(frame)))
                .orElse(false);
        if (!sent) {
            ReliableOutbox outbox = presenceOutboxes.get(node);
            if (outbox != null) outbox.rescheduleUnsent(attempt, Instant.now().plusSeconds(1));
            logger.debug("Presence dispatch deferred because Velocity could not send the plugin message: node={}, eventId={}",
                    node, attempt.logicalMessageId());
        }
    }

    private boolean sendNow(String node, UUID sessionId, long epoch, FrameType type, UUID logicalId,
            byte[] payload, Instant expiresAt) {
        SecureFrame frame = new SecureFrame(protocolVersion, sessionId, epoch, sequence.incrementAndGet(), UUID.randomUUID(),
                logicalId, type, Instant.now(), expiresAt, payload);
        var server = proxy.getServer(node).orElse(null);
        return server != null && server.sendPluginMessage(channel, secure.encode(frame));
    }

    @Override public void close() {
        if (externalTranslationDemandSubscription != null) {
            try { externalTranslationDemandSubscription.close(); }
            catch (Exception ignored) { }
            externalTranslationDemandSubscription = null;
        }
        sessions.clear();
        presenceOutboxes.clear();
        presenceResyncPending.clear();
        pendingExternal.values().forEach(pending -> pending.completion().complete(null));
        pendingExternal.clear();
        synchronized (this) {
            pendingPreferencePushes.clear();
            activePreferencePushes.clear();
            pendingPreferenceOperations.clear();
        }
        runtime.close();
        VelocityTranslationRuntime translation = translationRuntime;
        translationRuntime = VelocityTranslationRuntime.disabled();
        if (translation != null) translation.close();
    }
}
