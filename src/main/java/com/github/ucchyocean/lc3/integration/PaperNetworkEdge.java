package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lc3.channel.ChannelManager;
import com.github.ucchyocean.lc3.channel.Channel;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.util.PlayerVisibility;
import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.core.network.AcceptedMessageCodec;
import com.github.ucchyocean.lunachat.core.network.RoutedMessageCodec;
import com.github.ucchyocean.lunachat.core.network.FrameAuthenticationException;
import com.github.ucchyocean.lunachat.core.network.FrameType;
import com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec;
import com.github.ucchyocean.lunachat.core.network.ChannelCreateCodec;
import com.github.ucchyocean.lunachat.api.ChannelId;
import com.github.ucchyocean.lunachat.core.network.ReliableOutbox;
import com.github.ucchyocean.lunachat.core.network.ReplayWindow;
import com.github.ucchyocean.lunachat.core.network.ReplayFrameException;
import com.github.ucchyocean.lunachat.core.network.SecureFrame;
import com.github.ucchyocean.lunachat.core.network.SecureFrameCodec;
import com.github.ucchyocean.lunachat.core.network.SharedPassphrase;
import com.github.ucchyocean.lunachat.core.network.PrivateMessageCodec;
import com.github.ucchyocean.lunachat.core.network.PresenceCodec;
import com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec;
import com.github.ucchyocean.lunachat.core.network.NetworkProtocol;
import com.github.ucchyocean.lunachat.core.network.ExternalTranslationDemandCodec;
import com.github.ucchyocean.lunachat.core.network.TranslationRpcCodec;
import com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.jetbrains.annotations.NotNull;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CompletableFuture;

/** Authenticated, bounded Paper edge. Local chat never depends on this transport. */
final class PaperNetworkEdge implements PluginMessageListener, AutoCloseable {
    static final String CHANNEL = NetworkProtocol.CHANNEL;
    static final int PROTOCOL = NetworkProtocol.VERSION;
    private static final long AUTHORITY_LEASE_MILLIS = 25_000L;
    private static final Duration PREFERENCE_RESPONSE_LIFETIME = Duration.ofSeconds(15);
    private static final long PREFERENCE_QUEUED_TIMEOUT_TICKS = 1200L;
    // Keep in sync with VelocityTranslationRuntime's accepted timeout-ms maximum (30 s).
    // The additional 5 s covers plugin-message scheduling and response transport.
    private static final Duration MAX_TRANSLATION_PROVIDER_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration TRANSLATION_RPC_TRANSPORT_MARGIN = Duration.ofSeconds(5);
    static final Duration MAX_TRANSLATION_RPC_LIFETIME = MAX_TRANSLATION_PROVIDER_TIMEOUT
            .plus(TRANSLATION_RPC_TRANSPORT_MARGIN);
    private static final int CANCELLED_PREFERENCE_RESPONSE_CAPACITY = 1024;
    private final LunaChatBukkit plugin;
    private final PaperIntegrationService integration;
    private volatile String nodeId = "";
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
    private final TranslationPhraseCodec translationPhraseCodec = new TranslationPhraseCodec();
    private final Map<UUID, PendingChange> changes = new LinkedHashMap<>();
    private record PendingChange(AuthoritySnapshotCodec.Change change, Instant expires,
            CompletableFuture<Boolean> completion) {}
    private static final class PendingCreate {
        private final String name;
        private final Instant expires;
        private final CompletableFuture<PaperIntegrationService.ChannelCreationResult> completion;
        private boolean applied;
        private PendingCreate(String name, Instant expires,
                CompletableFuture<PaperIntegrationService.ChannelCreationResult> completion) {
            this.name = name; this.expires = expires; this.completion = completion;
        }
    }
    private final Map<UUID, PendingCreate> creates = new LinkedHashMap<>();
    private AuthoritySnapshotCodec.Snapshot snapshot;
    private final ReliableOutbox outbox;
    private final int dedupCapacity;
    private record InboundPending(CompletableFuture<AcceptedMessage> completion, Instant expiresAt) {}
    private final Map<UUID, AcceptedMessage> inboundReceipts = new LinkedHashMap<>();
    private final Map<UUID, InboundPending> inboundPending = new LinkedHashMap<>();
    private final Map<UUID, CompletableFuture<PrivateMessageCodec.Result>> privateRequests = new LinkedHashMap<>();
    private record PendingTranslation(String original, CompletableFuture<TranslationResult> completion) {}
    private final Map<UUID, PendingTranslation> translationRequests = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.Semaphore translationSlots = new java.util.concurrent.Semaphore(512);
    private final Map<UUID, CompletableFuture<TranslationPhraseCodec.State>> phraseRequests =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.Semaphore phraseSlots = new java.util.concurrent.Semaphore(128);
    private record PendingPreference(UUID owner, Instant expires,
            CompletableFuture<PlayerPreferencesCodec.State> completion) {}
    private final Map<UUID, PendingPreference> preferenceRequests = new LinkedHashMap<>();
    private final Map<UUID, CompletableFuture<PlayerPreferencesCodec.State>> preferenceLoads = new LinkedHashMap<>();
    private final Map<UUID, Instant> cancelledPreferenceResponses = new LinkedHashMap<>();
    private final java.util.Set<UUID> queuedPreferenceLoads = new java.util.LinkedHashSet<>();
    private final java.util.Set<UUID> authorityPreferencesLoaded = new java.util.HashSet<>();
    private final Map<UUID, Instant> privateReceipts = new LinkedHashMap<>();
    private final Map<UUID, Instant> presenceReceipts = new LinkedHashMap<>();
    private final NetworkPlayerDirectory networkPlayers = new NetworkPlayerDirectory();
    private final UUID sessionId = UUID.randomUUID();
    private final long epoch = System.currentTimeMillis();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong playerPreferencesGeneration = new AtomicLong();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean catalogSynchronized = new AtomicBoolean();
    private long lastHelloMillis;
    private long firstHelloMillis;
    private boolean protocolHintReported;
    private volatile long lastAuthorityFrameMillis;
    private int taskId;

    static PaperNetworkEdge create(LunaChatBukkit plugin, PaperIntegrationService integration, LunaChatConfig config) {
        if (!config.getIntegrationSharePass().isBlank()) {
            return new PaperNetworkEdge(plugin, integration, config,
                    SharedPassphrase.derive(config.getIntegrationSharePass()));
        }
        byte[] secret;
        try {
            secret = Base64.getDecoder().decode(config.getIntegrationSharedSecret());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("integration.sharedSecret must be valid Base64", invalid);
        }
        if (secret.length < 32) {
            throw new IllegalArgumentException("network_edge requires integration.sharePass; legacy sharedSecret must decode to at least 32 bytes");
        }
        return new PaperNetworkEdge(plugin, integration, config, secret);
    }

    private PaperNetworkEdge(LunaChatBukkit plugin, PaperIntegrationService integration, LunaChatConfig config, byte[] secret) {
        this.plugin = plugin;
        this.integration = integration;
        this.secure = new SecureFrameCodec(PROTOCOL, secret,
                new ReplayWindow(config.getIntegrationDedupCapacity()), Clock.systemUTC());
        this.dedupCapacity = config.getIntegrationDedupCapacity();
        this.outbox = new ReliableOutbox(config.getIntegrationMaxPending(), 8, Duration.ofSeconds(1));
        Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, this);
        taskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(plugin, this::tick, 1L, 20L);
    }

    void offer(AcceptedMessage message, String sourceLanguage) {
        offer(message, sourceLanguage, Map.of());
    }

    void offer(AcceptedMessage message, String sourceLanguage, Map<String, String> translations) {
        AcceptedMessage canonical = messages.canonicalize(message);
        byte[] payload = routedMessages.encode(
                new RoutedMessageCodec.RoutedMessage(canonical, sourceLanguage, translations));
        if (!outbox.offer(canonical.messageId(), payload, canonical.expiresAt(), Instant.now())) {
            plugin.getLogger().warning("LunaChat network outbox full; local message remains local: " + message.messageId());
        }
    }

    CompletableFuture<PrivateMessageCodec.Result> requestPrivate(UUID sender, String senderName, String targetName,
            String content, String sourceLanguage) {
        CompletableFuture<PrivateMessageCodec.Result> result = new CompletableFuture<>();
        if (!isReady() || privateRequests.size() >= 256) { result.complete(new PrivateMessageCodec.Result("UNAVAILABLE", null, "", null)); return result; }
        UUID id = UUID.randomUUID(); privateRequests.put(id, result);
        Player carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        if (carrier == null) { privateRequests.remove(id); result.complete(new PrivateMessageCodec.Result("CARRIER_UNAVAILABLE", null, "", null)); return result; }
        send(carrier, FrameType.PRIVATE_REQUEST, id, privateMessages.encode(
                new PrivateMessageCodec.Request(sender, senderName, targetName, content, sourceLanguage)), Instant.now().plusSeconds(10));
        Bukkit.getScheduler().runTaskLater(plugin, () -> { CompletableFuture<PrivateMessageCodec.Result> p=privateRequests.remove(id); if(p!=null)p.complete(new PrivateMessageCodec.Result("TIMEOUT",null,"",null)); }, 200L);
        return result;
    }

    CompletableFuture<TranslationResult> translate(UUID recipient, String sourceLanguage,
            LanguageTag targetLanguage, String text) {
        return requestTranslation(new TranslationRpcCodec.Request(recipient, "", text,
                sourceLanguage == null ? "" : sourceLanguage, targetLanguage.value()), text);
    }

    CompletableFuture<TranslationResult> translateExternal(String channelId, String sourceLanguage,
            LanguageTag targetLanguage, String text) {
        return requestTranslation(new TranslationRpcCodec.Request(null, channelId, text,
                sourceLanguage == null ? "" : sourceLanguage, targetLanguage.value()), text);
    }

    private CompletableFuture<TranslationResult> requestTranslation(TranslationRpcCodec.Request request,
            String original) {
        if (!isReady() || !catalogSynchronized.get()) return CompletableFuture.completedFuture(
                TranslationResult.original(original, TranslationResult.Status.FALLBACK_CLOSED));
        if (!translationSlots.tryAcquire()) return CompletableFuture.completedFuture(
                TranslationResult.original(original, TranslationResult.Status.FALLBACK_OVERLOADED));
        UUID requestId = UUID.randomUUID();
        CompletableFuture<TranslationResult> completion = new CompletableFuture<>();
        PendingTranslation pending = new PendingTranslation(original, completion);
        if (translationRequests.putIfAbsent(requestId, pending) != null) {
            translationSlots.release();
            return CompletableFuture.completedFuture(TranslationResult.original(original,
                    TranslationResult.Status.FALLBACK_OVERLOADED));
        }
        byte[] payload;
        try {
            payload = translationRpc.encodeRequest(request);
        } catch (RuntimeException invalid) {
            removeTranslation(requestId);
            return CompletableFuture.completedFuture(
                    TranslationResult.original(original, TranslationResult.Status.FALLBACK_CLOSED));
        }
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (translationRequests.get(requestId) != pending) return;
                Player carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
                if (!isReady() || !catalogSynchronized.get() || carrier == null) {
                    PendingTranslation removed = removeTranslation(requestId);
                    if (removed != null) removed.completion().complete(TranslationResult.original(original,
                            TranslationResult.Status.FALLBACK_CLOSED));
                    return;
                }
                try {
                    Instant requestDeadline = translationRpcDeadline(Instant.now(),
                            MAX_TRANSLATION_PROVIDER_TIMEOUT);
                    send(carrier, FrameType.TRANSLATION_REQUEST, requestId, payload, requestDeadline);
                } catch (RuntimeException sendFailure) {
                    PendingTranslation removed = removeTranslation(requestId);
                    if (removed != null) removed.completion().complete(TranslationResult.original(original,
                            TranslationResult.Status.FALLBACK_CLOSED));
                    return;
                }
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    PendingTranslation pendingTranslation = removeTranslation(requestId);
                    if (pendingTranslation != null) pendingTranslation.completion().complete(TranslationResult.original(
                            original, TranslationResult.Status.FALLBACK_TIMEOUT));
                }, translationRpcTimeoutTicks(MAX_TRANSLATION_PROVIDER_TIMEOUT));
            });
        } catch (RuntimeException schedulerUnavailable) {
            PendingTranslation removed = removeTranslation(requestId);
            if (removed != null) removed.completion().complete(TranslationResult.original(original,
                    TranslationResult.Status.FALLBACK_CLOSED));
        }
        return completion;
    }

    private PendingTranslation removeTranslation(UUID id) {
        PendingTranslation removed = translationRequests.remove(id);
        if (removed != null) translationSlots.release();
        return removed;
    }

    static Instant translationRpcDeadline(Instant sentAt, Duration providerTimeout) {
        return sentAt.plus(translationRpcLifetime(providerTimeout));
    }

    static Duration translationRpcLifetime(Duration providerTimeout) {
        if (providerTimeout == null || providerTimeout.isNegative() || providerTimeout.isZero()) {
            throw new IllegalArgumentException("provider timeout must be positive");
        }
        return providerTimeout.plus(TRANSLATION_RPC_TRANSPORT_MARGIN);
    }

    static long translationRpcTimeoutTicks(Duration providerTimeout) {
        long timeoutMillis = translationRpcLifetime(providerTimeout).toMillis();
        // Bukkit scheduler delays are measured in 50 ms ticks; round up so the
        // local timeout cannot undercut the authenticated frame deadline.
        return Math.max(1L, (timeoutMillis + 49L) / 50L);
    }

    CompletableFuture<TranslationPhraseCodec.State> requestTranslationPhrases(TranslationPhraseCodec.Request request) {
        if (!isReady() || !catalogSynchronized.get()) return CompletableFuture.completedFuture(
                new TranslationPhraseCodec.State("UNAVAILABLE", 0, java.util.List.of()));
        if (!phraseSlots.tryAcquire()) return CompletableFuture.completedFuture(
                new TranslationPhraseCodec.State("UNAVAILABLE", 0, java.util.List.of()));
        UUID requestId = UUID.randomUUID();
        CompletableFuture<TranslationPhraseCodec.State> completion = new CompletableFuture<>();
        if (phraseRequests.putIfAbsent(requestId, completion) != null) {
            phraseSlots.release();
            return CompletableFuture.completedFuture(new TranslationPhraseCodec.State("UNAVAILABLE", 0, java.util.List.of()));
        }
        byte[] payload;
        try { payload = translationPhraseCodec.encodeRequest(request); }
        catch (RuntimeException invalid) {
            removePhraseRequest(requestId);
            return CompletableFuture.completedFuture(new TranslationPhraseCodec.State("INVALID", 0, java.util.List.of()));
        }
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!phraseRequests.containsKey(requestId)) return;
                Player carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
                if (carrier == null || !isReady() || !catalogSynchronized.get()) {
                    CompletableFuture<TranslationPhraseCodec.State> pending = removePhraseRequest(requestId);
                    if (pending != null) pending.complete(new TranslationPhraseCodec.State(
                            "UNAVAILABLE", 0, java.util.List.of()));
                    return;
                }
                send(carrier, FrameType.TRANSLATION_PHRASE_REQUEST, requestId, payload,
                        Instant.now().plusSeconds(10));
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    CompletableFuture<TranslationPhraseCodec.State> pending = removePhraseRequest(requestId);
                    if (pending != null) pending.complete(new TranslationPhraseCodec.State(
                            "TIMEOUT", 0, java.util.List.of()));
                }, 200L);
            });
        } catch (RuntimeException schedulerUnavailable) {
            CompletableFuture<TranslationPhraseCodec.State> pending = removePhraseRequest(requestId);
            if (pending != null) pending.complete(new TranslationPhraseCodec.State("UNAVAILABLE", 0, java.util.List.of()));
        }
        return completion;
    }

    private CompletableFuture<TranslationPhraseCodec.State> removePhraseRequest(UUID id) {
        CompletableFuture<TranslationPhraseCodec.State> removed = phraseRequests.remove(id);
        if (removed != null) phraseSlots.release();
        return removed;
    }

    synchronized void loadPlayerPreferences(UUID owner) {
        requestPlayerPreferences(owner);
    }

    synchronized void refreshPlayerPreferences(UUID owner) {
        authorityPreferencesLoaded.remove(owner);
        requestPlayerPreferences(owner);
    }

    synchronized CompletableFuture<PlayerPreferencesCodec.State> requestPlayerPreferences(UUID owner) {
        if (authorityPreferencesLoaded.contains(owner)) {
            return CompletableFuture.completedFuture(integration.cachedPlayerPreferences(owner));
        }
        CompletableFuture<PlayerPreferencesCodec.State> existing = preferenceLoads.get(owner);
        if (existing != null) return existing;
        CompletableFuture<PlayerPreferencesCodec.State> completion = new CompletableFuture<>();
        preferenceLoads.put(owner, completion);
        queuedPreferenceLoads.add(owner);
        if (preferenceReadCarrier() != null) pumpPreferenceLoads();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            synchronized (PaperNetworkEdge.this) {
                if (preferenceLoads.get(owner) != completion) return;
                boolean sent = preferenceRequests.values().stream().anyMatch(pending ->
                        pending.owner().equals(owner) && pending.completion() == completion);
                if (sent) return;
                preferenceLoads.remove(owner, completion);
                queuedPreferenceLoads.remove(owner);
                completion.complete(new PlayerPreferencesCodec.State("TIMEOUT",
                        integration.cachedPlayerPreferences(owner).preferences()));
            }
        }, PREFERENCE_QUEUED_TIMEOUT_TICKS);
        return completion;
    }

    CompletableFuture<PlayerPreferencesCodec.State> updatePlayerIgnore(UUID owner, UUID target, boolean ignored) {
        return updatePlayerPreference(owner, new PlayerPreferencesCodec.Mutation(owner, target, ignored));
    }

    CompletableFuture<PlayerPreferencesCodec.State> updateAdminPlayerIgnore(UUID owner, UUID target, boolean ignored) {
        return updatePlayerPreference(owner, PlayerPreferencesCodec.Mutation.adminIgnore(owner, target, ignored));
    }

    CompletableFuture<PlayerPreferencesCodec.State> updatePlayerTranslation(UUID owner,
            PlayerPreferencesCodec.Mutation mutation) {
        return updatePlayerPreference(owner, mutation);
    }

    CompletableFuture<PlayerPreferencesCodec.State> enableAllPlayerTranslations(UUID actor) {
        return sendPreferenceMutation(actor, PlayerPreferencesCodec.Mutation.adminTranslationEnableAll(actor));
    }

    private CompletableFuture<PlayerPreferencesCodec.State> updatePlayerPreference(UUID owner,
            PlayerPreferencesCodec.Mutation mutation) {
        if (mutation.kind() == PlayerPreferencesCodec.MutationKind.ADMIN_IGNORE
                || mutation.kind() == PlayerPreferencesCodec.MutationKind.ADMIN_TRANSLATION_ENABLE_ALL) {
            return sendPreferenceMutation(owner, mutation);
        }
        return requestPlayerPreferences(owner).thenCompose(current -> {
            if (!"OK".equals(current.status())) return CompletableFuture.completedFuture(current);
            return sendPreferenceMutation(owner, mutation);
        });
    }

    private CompletableFuture<PlayerPreferencesCodec.State> sendPreferenceMutation(UUID owner,
            PlayerPreferencesCodec.Mutation mutation) {
        if (!isReady()) return CompletableFuture.completedFuture(new PlayerPreferencesCodec.State("UNAVAILABLE",
                integration.cachedPlayerPreferences(owner).preferences()));
        CompletableFuture<PlayerPreferencesCodec.State> completion = new CompletableFuture<>();
        Player carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        if (carrier == null || preferenceRequests.size() >= 256) {
            completion.complete(new PlayerPreferencesCodec.State("UNAVAILABLE",
                    integration.cachedPlayerPreferences(owner).preferences()));
            return completion;
        }
        UUID requestId = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(15);
        preferenceRequests.put(requestId, new PendingPreference(owner, expires, completion));
        send(carrier, FrameType.PLAYER_PREFERENCES_SET, requestId,
                playerPreferences.encodeMutation(mutation), expires);
        return completion;
    }

    UUID networkPlayerId(String name) {
        return networkPlayers.idForName(name, isReady());
    }

    private synchronized void pumpPreferenceLoads() {
        Player carrier = preferenceReadCarrier();
        if (carrier == null) return;
        var iterator = queuedPreferenceLoads.iterator();
        while (iterator.hasNext() && preferenceRequests.size() < 256) {
            UUID owner = iterator.next();
            iterator.remove();
            UUID requestId = UUID.randomUUID();
            CompletableFuture<PlayerPreferencesCodec.State> completion = preferenceLoads.get(owner);
            if (completion == null || completion.isDone()) continue;
            Instant expires = Instant.now().plusSeconds(15);
            preferenceRequests.put(requestId, new PendingPreference(owner, expires, completion));
            send(carrier, FrameType.PLAYER_PREFERENCES_GET, requestId, playerPreferences.encodeRequest(owner),
                    expires);
        }
    }

    private void tick() {
        // Expire even with no carrier or while authority synchronization is down.
        var expired = new java.util.ArrayList<PendingChange>();
        changes.values().removeIf(pending -> {
            if (pending.expires().isAfter(Instant.now())) return false;
            expired.add(pending); return true;
        });
        expired.forEach(pending -> pending.completion().complete(false));
        var expiredPreferences = new java.util.ArrayList<Map.Entry<UUID, PendingPreference>>();
        preferenceRequests.entrySet().removeIf(entry -> {
            PendingPreference pending = entry.getValue();
            if (pending.expires().isAfter(Instant.now())) return false;
            expiredPreferences.add(Map.entry(entry.getKey(), pending));
            return true;
        });
        expiredPreferences.forEach(expiredPreference -> {
            rememberCancelledPreferenceResponse(expiredPreference.getKey(), expiredPreference.getValue().expires(),
                    Instant.now());
            PendingPreference pending = expiredPreference.getValue();
            preferenceLoads.remove(pending.owner(), pending.completion());
            queuedPreferenceLoads.remove(pending.owner());
            pending.completion().complete(new PlayerPreferencesCodec.State("TIMEOUT",
                    integration.cachedPlayerPreferences(pending.owner()).preferences()));
        });
        cancelledPreferenceResponses.values().removeIf(expiry -> !expiry.isAfter(Instant.now()));
        creates.values().removeIf(pending -> {
            if (pending.expires.isAfter(Instant.now())) return false;
            pending.completion.complete(PaperIntegrationService.ChannelCreationResult.UNAVAILABLE);
            return true;
        });
        long nowMillis = System.currentTimeMillis();
        if (catalogSynchronized.get() && authorityLeaseExpired(lastAuthorityFrameMillis, nowMillis)) {
            // Keep the authenticated session identity so a heartbeat can
            // revalidate it with STATE, but fail closed while preferences and
            // catalog freshness are unknown.
            catalogSynchronized.set(false);
            invalidatePlayerPreferences();
            integration.networkUnavailable("AUTHORITY_LEASE_EXPIRED");
        }
        Player carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        if (carrier == null) {
            integration.networkAwaitingPlayerCarrier();
            return;
        }
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!authorityPreferencesLoaded.contains(online.getUniqueId())
                    && !preferenceLoads.containsKey(online.getUniqueId())) {
                loadPlayerPreferences(online.getUniqueId());
            }
        }
        pumpPreferenceLoads();
        if (!isReady() || nowMillis - lastHelloMillis >= 10_000L) {
            send(carrier, FrameType.HELLO, null, new byte[0], Instant.now().plusSeconds(10));
            lastHelloMillis = nowMillis;
            if (firstHelloMillis == 0L) firstHelloMillis = nowMillis;
            if (!isReady() && !protocolHintReported && nowMillis - firstHelloMillis >= 15_000L) {
                protocolHintReported = true;
                integration.networkUnavailable("AUTHORITY_NOT_RESPONDING_CHECK_PAPER_VELOCITY_WIRE_VERSION_" + PROTOCOL);
            }
            return;
        }
        if (!isReady()) return;
        var iterator = changes.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!entry.getValue().expires().isAfter(Instant.now())) {
                entry.getValue().completion().complete(false); iterator.remove(); continue;
            }
            send(carrier, FrameType.MEMBER_CHANGE, entry.getKey(),
                    channelStates.encodeChange(entry.getValue().change()), entry.getValue().expires());
        }
        for (Map.Entry<UUID, PendingCreate> entry : creates.entrySet()) {
            PendingCreate pending = entry.getValue();
            if (!pending.applied) send(carrier, FrameType.CHANNEL_CREATE, entry.getKey(),
                    channelCreates.encode(new ChannelCreateCodec.Request(pending.name, false)), pending.expires);
        }
        for (ReliableOutbox.Attempt attempt : outbox.pollDue(Instant.now(), 32)) {
            SecureFrame frame = new SecureFrame(PROTOCOL, sessionId, epoch, attempt.sequence(), attempt.frameId(),
                    attempt.logicalMessageId(), FrameType.MESSAGE, Instant.now(), attempt.expiresAt(), attempt.payload());
            carrier.sendPluginMessage(plugin, CHANNEL, secure.encode(frame));
        }
    }

    /** Starts the carrier-dependent handshake immediately on player login. */
    void connectNow(Player carrier) {
        if (carrier == null || isReady()) return;
        integration.networkConnecting();
        send(carrier, FrameType.HELLO, null, new byte[0], Instant.now().plusSeconds(10));
        lastHelloMillis = System.currentTimeMillis();
    }

    private void send(Player carrier, FrameType type, UUID logicalId, byte[] payload, Instant expiresAt) {
        SecureFrame frame = new SecureFrame(PROTOCOL, sessionId, epoch, sequence.incrementAndGet(), UUID.randomUUID(),
                logicalId, type, Instant.now(), expiresAt, payload);
        carrier.sendPluginMessage(plugin, CHANNEL, secure.encode(frame));
    }

    @Override public void onPluginMessageReceived(@NotNull String channel, @NotNull Player player, byte @NotNull [] data) {
        if (!CHANNEL.equals(channel)) return;
        try {
            SecureFrame frame = secure.decode(data);
            if (!sessionId.equals(frame.sessionId()) || frame.epoch() != epoch) {
                // A delayed frame from the previous authority session must not
                // invalidate the currently authenticated session.
                plugin.getLogger().fine("Discarded stale LunaChat authority frame from another session");
                return;
            }
            lastAuthorityFrameMillis = System.currentTimeMillis();
            if (frame.type() == FrameType.READY) {
                String assignedNode = new String(frame.payload(), StandardCharsets.UTF_8).trim();
                if (assignedNode.isEmpty() || assignedNode.length() > 128) {
                    throw new FrameAuthenticationException("invalid assigned node identity");
                }
                nodeId = assignedNode;
                ready.set(true);
                firstHelloMillis = 0L;
                protocolHintReported = false;
                catalogSynchronized.set(false);
                integration.networkConnected();
                failPendingTranslations(TranslationResult.Status.FALLBACK_CLOSED);
                failPendingPhraseRequests();
                // A READY can follow an authority restart or session reset.
                // Never trust per-player state cached by the old session.
                invalidatePlayerPreferences();
            } else if (frame.type() == FrameType.STATE && ready.get()) {
                var catalog = channelStates.decode(frame.payload());
                boolean presenceResync = NetworkProtocol.PRESENCE_RESYNC_STATE_MARKER.equals(
                        frame.logicalMessageId());
                if (catalogSynchronized.get() && catalog.equals(snapshot)) {
                    // Authenticated heartbeats carry the same complete state. The
                    // frame above refreshed the authority lease; keep chat readiness
                    // and the live presence directory intact while acknowledging it.
                    if (presenceResync) networkPlayers.reset();
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (catalogSynchronized.get() && catalog.equals(snapshot)) {
                            send(player, FrameType.STATE, frame.logicalMessageId(), channelStates.encode(snapshot),
                                    Instant.now().plusSeconds(30));
                        }
                    });
                    return;
                }
                catalogSynchronized.set(false);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    try {
                        if (snapshot == null || catalog.revision() >= snapshot.revision()) {
                            integration.applyAuthoritySnapshot(catalog);
                            snapshot = catalog;
                        }
                        completeCreatedChannels();
                        // Velocity sends a complete presence snapshot after this
                        // acknowledgement. Drop entries left behind by any QUIT
                        // events missed while this edge was disconnected.
                        networkPlayers.reset();
                        catalogSynchronized.set(true);
                        // This full apply rebuilt the local directory; tell Velocity
                        // that it is now safe to replace the authority-side outbox.
                        UUID stateAcknowledgement = NetworkProtocol.PRESENCE_RESYNC_STATE_MARKER;
                        send(player, FrameType.STATE, stateAcknowledgement, channelStates.encode(snapshot),
                                Instant.now().plusSeconds(30));
                        Bukkit.getOnlinePlayers().forEach(online -> loadPlayerPreferences(online.getUniqueId()));
                    } catch (RuntimeException rejectedCatalog) {
                        catalogSynchronized.set(false);
                        invalidatePlayerPreferences();
                        integration.networkUnavailable("CHANNEL_CATALOG_REJECTED");
                        plugin.getLogger().warning("Rejected LunaChat authority catalog: " + rejectedCatalog.getMessage());
                    }
                });
            } else if (frame.type() == FrameType.EXTERNAL_TRANSLATION_DEMAND && ready.get()) {
                integration.applyExternalTranslationDemandSnapshot(externalTranslationDemands.decode(frame.payload()));
            } else if (frame.type() == FrameType.MEMBER_RESULT && frame.logicalMessageId() != null) {
                PendingChange pending = changes.remove(frame.logicalMessageId());
                if (pending != null) pending.completion().complete(
                        "APPLIED".equals(new String(frame.payload(), StandardCharsets.UTF_8)));
            } else if (frame.type() == FrameType.CHANNEL_CREATE_RESULT && frame.logicalMessageId() != null) {
                PendingCreate pending = creates.get(frame.logicalMessageId());
                if (pending != null) {
                    String result = new String(frame.payload(), StandardCharsets.UTF_8);
                    if ("APPLIED".equals(result)) {
                        pending.applied = true;
                        completeCreatedChannels();
                    } else {
                        creates.remove(frame.logicalMessageId());
                        pending.completion.complete("EXISTS".equals(result)
                                ? PaperIntegrationService.ChannelCreationResult.EXISTS
                                : PaperIntegrationService.ChannelCreationResult.REJECTED);
                    }
                }
            } else if (frame.type() == FrameType.ACK && frame.logicalMessageId() != null) {
                outbox.acknowledge(frame.logicalMessageId());
            } else if (frame.type() == FrameType.MESSAGE && frame.logicalMessageId() != null && isReady()) {
                RoutedMessageCodec.RoutedMessage routed = routedMessages.decode(frame.payload());
                AcceptedMessage proposed = routed.message();
                if (!frame.logicalMessageId().equals(proposed.messageId())) {
                    throw new FrameAuthenticationException("logical identity mismatch");
                }
                receiveMessage(player, routed);
            } else if (frame.type() == FrameType.PRIVATE_RESULT && frame.logicalMessageId() != null) {
                CompletableFuture<PrivateMessageCodec.Result> completion = privateRequests.remove(frame.logicalMessageId());
                if (completion != null) completion.complete(privateMessages.decodeResult(frame.payload()));
            } else if (frame.type() == FrameType.TRANSLATION_RESULT && frame.logicalMessageId() != null) {
                TranslationResult result = translationRpc.decodeResult(frame.payload());
                PendingTranslation pending = removeTranslation(frame.logicalMessageId());
                if (pending != null) pending.completion().complete(result);
            } else if (frame.type() == FrameType.TRANSLATION_PHRASE_STATE && frame.logicalMessageId() != null) {
                TranslationPhraseCodec.State state = translationPhraseCodec.decodeState(frame.payload());
                CompletableFuture<TranslationPhraseCodec.State> pending = removePhraseRequest(frame.logicalMessageId());
                if (pending != null) pending.complete(state);
            } else if (frame.type() == FrameType.PLAYER_PREFERENCES_STATE) {
                PlayerPreferencesCodec.State state = playerPreferences.decodeState(frame.payload());
                PendingPreference pending = frame.logicalMessageId() == null ? null
                        : preferenceRequests.get(frame.logicalMessageId());
                if (pending != null && !pending.owner().equals(state.preferences().owner())) {
                    throw new FrameAuthenticationException("player preference owner mismatch");
                }
                if (pending != null) preferenceRequests.remove(frame.logicalMessageId(), pending);
                if (frame.logicalMessageId() != null && pending == null) {
                    if (consumeCancelledPreferenceResponse(cancelledPreferenceResponses, frame.logicalMessageId(),
                            Instant.now())) {
                        plugin.getLogger().fine("Discarded stale LunaChat player-preference response");
                        return;
                    }
                    // Velocity also pushes authenticated preference snapshots
                    // with independent logical IDs; they have no local request.
                }
                long generation = playerPreferencesGeneration.get();
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (generation != playerPreferencesGeneration.get()) {
                        if (pending != null) pending.completion().complete(new PlayerPreferencesCodec.State(
                                "UNAVAILABLE", integration.cachedPlayerPreferences(pending.owner()).preferences()));
                        return;
                    }
                    PlayerPreferencesCodec.State applied = state;
                    if ("OK".equals(state.status())) {
                        try {
                            integration.replacePlayerPreferences(state.preferences());
                            authorityPreferencesLoaded.add(state.preferences().owner());
                        } catch (java.io.IOException failure) {
                            plugin.getLogger().warning("Could not apply LunaChat player preferences: "
                                    + failure.getClass().getSimpleName());
                            applied = new PlayerPreferencesCodec.State("UNAVAILABLE",
                                    integration.cachedPlayerPreferences(state.preferences().owner()).preferences());
                        }
                    }
                    if (pending != null) {
                        if (preferenceLoads.get(pending.owner()) == pending.completion()) {
                            preferenceLoads.remove(pending.owner());
                        }
                        pending.completion().complete(applied);
                    } else if (frame.logicalMessageId() != null) {
                        send(player, FrameType.PLAYER_PREFERENCES_ACK, frame.logicalMessageId(),
                                ("OK".equals(applied.status()) ? "APPLIED" : "RETRY")
                                        .getBytes(StandardCharsets.UTF_8),
                                Instant.now().plusSeconds(10));
                    }
                });
            } else if (frame.type() == FrameType.PRIVATE_DELIVERY && frame.logicalMessageId() != null && isReady()) {
                PrivateMessageCodec.Delivery delivery = privateMessages.decodeDelivery(frame.payload());
                UUID requestId = frame.logicalMessageId();
                Bukkit.getScheduler().runTask(plugin, () -> {
                    String status = receivePrivate(requestId, delivery);
                    send(player, FrameType.PRIVATE_ACK, requestId, status.getBytes(StandardCharsets.UTF_8), Instant.now().plusSeconds(10));
                });
            } else if (frame.type() == FrameType.PRESENCE && isReady()) {
                PresenceCodec.Event presence = presences.decode(frame.payload());
                plugin.getLogger().fine("Received network presence event: kind=" + presence.kind()
                        + ", player=" + presence.player() + ", name=" + presence.name()
                        + ", visibility=" + presence.visibility());
                if (admitPresence(frame.logicalMessageId(), frame.expiresAt())) {
                    updateNetworkPlayers(presence);
                    if (presence.kind() != PresenceCodec.Kind.SNAPSHOT) {
                        plugin.getLogger().fine("Ignored legacy network presence event because JOIN/QUIT rendering is Paper-local: "
                                + "kind=" + presence.kind() + ", player=" + presence.player());
                    }
                }
                send(player, FrameType.PRESENCE_ACK, frame.logicalMessageId(), new byte[0], Instant.now().plusSeconds(10));
            }
        } catch (ReplayFrameException replay) {
            plugin.getLogger().fine("Discarded replayed LunaChat network frame");
        } catch (Exception rejected) {
            catalogSynchronized.set(false);
            invalidatePlayerPreferences();
            integration.networkUnavailable("AUTHORITY_FRAME_REJECTED");
            plugin.getLogger().warning("Rejected LunaChat network frame: " + rejected.getMessage());
        }
    }

    private synchronized boolean admitPresence(UUID eventId, Instant expiresAt) {
        Instant now = Instant.now();
        presenceReceipts.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
        if (presenceReceipts.containsKey(eventId)) return false;
        if (presenceReceipts.size() >= dedupCapacity) {
            var oldest = presenceReceipts.keySet().iterator();
            if (oldest.hasNext()) presenceReceipts.remove(oldest.next());
        }
        presenceReceipts.put(eventId, expiresAt.plus(Duration.ofMinutes(5)));
        return true;
    }

    private synchronized String receivePrivate(UUID requestId, PrivateMessageCodec.Delivery delivery) {
        Instant now = Instant.now();
        privateReceipts.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
        if (privateReceipts.containsKey(requestId)) {
            plugin.getLogger().fine("PM duplicate delivery acknowledged: requestId=" + requestId);
            return "DELIVERED";
        }
        Player target = Bukkit.getPlayer(delivery.target());
        String status = target == null ? "NOT_FOUND"
                : integration.isPlayerIgnoring(delivery.target(), delivery.sender()) ? "DELIVERED"
                : deliverPrivate(target, delivery);
        if ("DELIVERED".equals(status)) privateReceipts.put(requestId, now.plusSeconds(30));
        plugin.getLogger().fine("PM delivery rendered: requestId=" + requestId + ", status=" + status);
        return status;
    }

    private String deliverPrivate(Player target, PrivateMessageCodec.Delivery delivery) {
        if (!target.getUniqueId().equals(delivery.target())) return "NOT_FOUND";
        ChannelManager manager = integration.channelManager();
        Channel channel = manager.createPersonalChannel(delivery.senderName() + ">" + delivery.targetName(), ChannelMember.getChannelMember(target));
        if (channel == null) return "RENDER_FAILED";
        channel.setVisible(false); channel.addMember(ChannelMember.getChannelMember(target));
        channel.setPrivateMessageTo(ChannelMember.getChannelMember(target));
        integration.withSourceLocale(delivery.sourceLanguage(), () -> channel.chat(
                new com.github.ucchyocean.lc3.member.ChannelMemberOther(delivery.senderName()), delivery.content()));
        com.github.ucchyocean.lc3.command.DataMaps.rememberPrivate(delivery.sender(), delivery.senderName(),
                delivery.target(), delivery.targetName());
        return "DELIVERED";
    }

    private synchronized void updateNetworkPlayers(PresenceCodec.Event event) {
        networkPlayers.apply(event);
        if (event.kind() == PresenceCodec.Kind.QUIT) {
            com.github.ucchyocean.lc3.command.DataMaps.clearPrivateReply(event.player());
        }
    }

    synchronized java.util.List<String> visibleNetworkPlayerNames(ChannelMember sender, String prefix) {
        String needle = prefix == null ? "" : prefix.toLowerCase(java.util.Locale.ROOT);
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        for (Player local : Bukkit.getOnlinePlayers()) {
            ChannelMember member = ChannelMember.getChannelMember(local);
            if (PlayerVisibility.isVisibleTo(sender, member) && local.getName().toLowerCase(java.util.Locale.ROOT).startsWith(needle)) names.add(local.getName());
        }
        names.addAll(networkPlayers.namesStartingWith(needle, isReady()));
        return java.util.List.copyOf(names);
    }

    private void receiveMessage(Player carrier, RoutedMessageCodec.RoutedMessage routed) {
        AcceptedMessage proposed = routed.message();
        Instant now = Instant.now();
        AcceptedMessage already;
        InboundPending pending;
        boolean start = false;
        synchronized (this) {
            purgeInbound(now);
            already = inboundReceipts.get(proposed.messageId());
            if (already == null) pending = inboundPending.get(proposed.messageId());
            else pending = null;
            if (already == null && pending == null) {
                if (inboundReceipts.size() + inboundPending.size() >= dedupCapacity) return;
                pending = new InboundPending(new CompletableFuture<>(), proposed.expiresAt().plus(Duration.ofMinutes(5)));
                inboundPending.put(proposed.messageId(), pending);
                start = true;
            }
        }
        if (already != null) {
            sendAck(carrier, already);
            return;
        }
        if (start) {
            InboundPending current = pending;
            integration.renderAccepted(proposed, routed.sourceLanguage()).whenComplete((accepted, error) -> {
                synchronized (this) {
                    inboundPending.remove(proposed.messageId());
                    if (error == null && accepted != null && accepted.expiresAt().isAfter(Instant.now())) {
                        purgeInbound(Instant.now());
                        if (inboundReceipts.size() < dedupCapacity) inboundReceipts.put(accepted.messageId(), accepted);
                    }
                }
                if (error == null && accepted != null && accepted.expiresAt().isAfter(Instant.now())) {
                    current.completion().complete(accepted);
                } else {
                    current.completion().complete(null);
                }
            });
        }
        pending.completion().whenComplete((accepted, error) -> {
            if (error == null && accepted != null && accepted.expiresAt().isAfter(Instant.now())) {
                Bukkit.getScheduler().runTask(plugin, () -> sendAck(carrier, accepted));
            }
        });
    }

    private void sendAck(Player carrier, AcceptedMessage accepted) {
        if (!ready.get()) return;
        send(carrier, FrameType.ACK, accepted.messageId(), messages.encode(accepted),
                Instant.now().plusSeconds(30));
    }

    boolean isReady() {
        return ready.get() && catalogSynchronized.get() && !nodeId.isBlank()
                && authorityLeaseValid(lastAuthorityFrameMillis, System.currentTimeMillis());
    }

    /**
     * Preference reads are safe once this authenticated node session has a
     * current authority lease and a plugin-message carrier. They do not depend
     * on the chat catalog; preference mutations and chat/RPC paths still use
     * {@link #isReady()}.
     */
    private Player preferenceReadCarrier() {
        if (!ready.get() || nodeId.isBlank()
                || !authorityLeaseValid(lastAuthorityFrameMillis, System.currentTimeMillis())) return null;
        return Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
    }

    synchronized void invalidatePlayerPreferences() {
        playerPreferencesGeneration.incrementAndGet();
        java.util.Set<UUID> owners = new java.util.HashSet<>(authorityPreferencesLoaded);
        Bukkit.getOnlinePlayers().forEach(player -> owners.add(player.getUniqueId()));
        authorityPreferencesLoaded.clear();

        // Requests belong to the session that issued them. Close them before
        // queueing fresh reads so late responses cannot restore stale cache
        // entries or hold the new session behind an old in-flight future.
        var staleRequests = new java.util.ArrayList<>(preferenceRequests.entrySet());
        for (Map.Entry<UUID, PendingPreference> staleRequest : staleRequests) {
            rememberCancelledPreferenceResponse(staleRequest.getKey(), staleRequest.getValue().expires(),
                    Instant.now());
        }
        preferenceRequests.clear();
        var staleLoads = new java.util.ArrayList<>(preferenceLoads.entrySet());
        preferenceLoads.clear();
        queuedPreferenceLoads.clear();
        for (UUID owner : owners) integration.markPlayerPreferencesUnloaded(owner);
        for (Map.Entry<UUID, PendingPreference> staleRequest : staleRequests) {
            PendingPreference pending = staleRequest.getValue();
            pending.completion().complete(new PlayerPreferencesCodec.State("UNAVAILABLE",
                    integration.cachedPlayerPreferences(pending.owner()).preferences()));
        }
        for (Map.Entry<UUID, CompletableFuture<PlayerPreferencesCodec.State>> load : staleLoads) {
            load.getValue().complete(new PlayerPreferencesCodec.State("UNAVAILABLE",
                    integration.cachedPlayerPreferences(load.getKey()).preferences()));
        }
        Bukkit.getOnlinePlayers().forEach(player -> loadPlayerPreferences(player.getUniqueId()));
    }

    private void cancelPreferenceRequests(UUID owner, CompletableFuture<PlayerPreferencesCodec.State> completion) {
        var cancelled = new java.util.ArrayList<Map.Entry<UUID, PendingPreference>>();
        preferenceRequests.entrySet().removeIf(entry -> {
            PendingPreference pending = entry.getValue();
            if (!pending.owner().equals(owner) || pending.completion() != completion) return false;
            cancelled.add(Map.entry(entry.getKey(), pending));
            return true;
        });
        for (Map.Entry<UUID, PendingPreference> request : cancelled) {
            rememberCancelledPreferenceResponse(request.getKey(), request.getValue().expires(), Instant.now());
        }
    }

    private void rememberCancelledPreferenceResponse(UUID requestId, Instant requestExpires, Instant now) {
        rememberCancelledPreferenceResponse(cancelledPreferenceResponses, requestId, requestExpires, now);
    }

    static void rememberCancelledPreferenceResponse(Map<UUID, Instant> cancelled, UUID requestId,
            Instant requestExpires, Instant now) {
        cancelled.values().removeIf(expiry -> !expiry.isAfter(now));
        Instant possibleResponseExpiry = requestExpires.plus(PREFERENCE_RESPONSE_LIFETIME);
        if (possibleResponseExpiry.isAfter(now)) cancelled.put(requestId, possibleResponseExpiry);
        while (cancelled.size() > CANCELLED_PREFERENCE_RESPONSE_CAPACITY) {
            cancelled.remove(cancelled.keySet().iterator().next());
        }
    }

    static boolean consumeCancelledPreferenceResponse(Map<UUID, Instant> cancelled, UUID requestId, Instant now) {
        Instant expiry = cancelled.remove(requestId);
        return expiry != null && expiry.isAfter(now);
    }

    static boolean authorityLeaseValid(long lastFrameMillis, long nowMillis) {
        return lastFrameMillis > 0L && nowMillis >= lastFrameMillis
                && nowMillis - lastFrameMillis <= AUTHORITY_LEASE_MILLIS;
    }

    static boolean authorityLeaseExpired(long lastFrameMillis, long nowMillis) {
        return lastFrameMillis > 0L && !authorityLeaseValid(lastFrameMillis, nowMillis);
    }

    CompletableFuture<Boolean> requestMembership(ChannelId channel, UUID player, boolean joined) {
        if (!Bukkit.isPrimaryThread()) {
            var completion = new CompletableFuture<Boolean>();
            Bukkit.getScheduler().runTask(plugin, () -> requestMembership(channel, player, joined)
                    .whenComplete((result, error) -> {
                        if (error != null) completion.completeExceptionally(error);
                        else completion.complete(result);
                    }));
            return completion;
        }
        if (!isReady() || snapshot == null || changes.size() >= 256) return CompletableFuture.completedFuture(false);
        var key = new AuthoritySnapshotCodec.Key(channel, player);
        if (changes.values().stream().anyMatch(p -> p.change().key().equals(key)))
            return CompletableFuture.completedFuture(false);
        var completion = new CompletableFuture<Boolean>();
        changes.put(UUID.randomUUID(), new PendingChange(new AuthoritySnapshotCodec.Change(key, joined,
                snapshot.version(key)), Instant.now().plusSeconds(30), completion));
        return completion;
    }

    CompletableFuture<PaperIntegrationService.ChannelCreationResult> requestChannelCreation(String name) {
        try { new ChannelCreateCodec.Request(name, false); }
        catch (IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(PaperIntegrationService.ChannelCreationResult.REJECTED);
        }
        if (!Bukkit.isPrimaryThread()) {
            var completion = new CompletableFuture<PaperIntegrationService.ChannelCreationResult>();
            Bukkit.getScheduler().runTask(plugin, () -> requestChannelCreation(name).whenComplete((result, error) -> {
                if (error != null) completion.completeExceptionally(error); else completion.complete(result);
            }));
            return completion;
        }
        if (!isReady() || snapshot == null || creates.size() >= 64) {
            return CompletableFuture.completedFuture(PaperIntegrationService.ChannelCreationResult.UNAVAILABLE);
        }
        if (creates.values().stream().anyMatch(pending -> pending.name.equalsIgnoreCase(name))) {
            return CompletableFuture.completedFuture(PaperIntegrationService.ChannelCreationResult.REJECTED);
        }
        var completion = new CompletableFuture<PaperIntegrationService.ChannelCreationResult>();
        creates.put(UUID.randomUUID(), new PendingCreate(name, Instant.now().plusSeconds(30), completion));
        return completion;
    }

    private void completeCreatedChannels() {
        var iterator = creates.entrySet().iterator();
        while (iterator.hasNext()) {
            PendingCreate pending = iterator.next().getValue();
            if (pending.applied && snapshot != null && snapshot.channels().stream()
                    .anyMatch(channel -> channel.name().equalsIgnoreCase(pending.name))) {
                iterator.remove();
                pending.completion.complete(PaperIntegrationService.ChannelCreationResult.CREATED);
            }
        }
    }

    String nodeId() {
        if (!isReady()) throw new IllegalStateException("network node identity is not assigned");
        return nodeId;
    }

    private synchronized void purgeInbound(Instant now) {
        inboundReceipts.values().removeIf(message -> !message.expiresAt().plus(Duration.ofMinutes(5)).isAfter(now));
        inboundPending.values().removeIf(pending -> !pending.expiresAt().isAfter(now));
    }

    @Override public void close() {
        failPendingTranslations(TranslationResult.Status.FALLBACK_CLOSED);
        failPendingPhraseRequests();
        changes.values().forEach(p -> p.completion().complete(false)); changes.clear();
        creates.values().forEach(p -> p.completion.complete(PaperIntegrationService.ChannelCreationResult.UNAVAILABLE));
        creates.clear();
        preferenceRequests.values().forEach(pending -> pending.completion().complete(
                new PlayerPreferencesCodec.State("UNAVAILABLE",
                        new PlayerPreferencesCodec.Preferences(pending.owner(), java.util.Set.of()))));
        preferenceRequests.clear();
        cancelledPreferenceResponses.clear();
        preferenceLoads.forEach((owner, completion) -> completion.complete(
                new PlayerPreferencesCodec.State("UNAVAILABLE",
                        new PlayerPreferencesCodec.Preferences(owner, java.util.Set.of()))));
        preferenceLoads.clear();
        queuedPreferenceLoads.clear();
        authorityPreferencesLoaded.clear();
        presenceReceipts.clear();
        networkPlayers.reset();
        ready.set(false);
        catalogSynchronized.set(false);
        nodeId = "";
        if (taskId != 0) Bukkit.getScheduler().cancelTask(taskId);
        Bukkit.getMessenger().unregisterIncomingPluginChannel(plugin, CHANNEL, this);
        Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
    }

    private void failPendingPhraseRequests() {
        phraseRequests.keySet().forEach(id -> {
            CompletableFuture<TranslationPhraseCodec.State> pending = removePhraseRequest(id);
            if (pending != null) pending.complete(new TranslationPhraseCodec.State("UNAVAILABLE", 0, java.util.List.of()));
        });
    }

    private void failPendingTranslations(TranslationResult.Status status) {
        translationRequests.forEach((id, pending) -> {
            if (removeTranslation(id) == pending) pending.completion().complete(
                    TranslationResult.original(pending.original(), status));
        });
    }
}
