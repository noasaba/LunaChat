package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.bukkit.event.LunaChatBukkitPlayerSpeechEvent;
import com.github.ucchyocean.lc3.channel.Channel;
import com.github.ucchyocean.lc3.channel.ChannelManager;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberBukkit;
import com.github.ucchyocean.lunachat.api.*;
import com.github.ucchyocean.lunachat.core.ExternalDeliverySink;
import com.github.ucchyocean.lunachat.core.InMemoryChannelDirectory;
import com.github.ucchyocean.lunachat.core.IntegrationRuntime;
import com.github.ucchyocean.lunachat.core.network.PrivateMessageCodec;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicePriority;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.io.IOException;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/** Paper discovery/lifecycle adapter around the platform-independent runtime. */
public final class PaperIntegrationService {
    public enum ChannelCreationResult { CREATED, EXISTS, REJECTED, UNAVAILABLE }
    private static final Duration MAX_EXTERNAL_TRANSLATION_WAIT = PaperNetworkEdge.MAX_TRANSLATION_RPC_LIFETIME;
    private record Pending(AcceptedMessage proposed, CompletableFuture<AcceptedMessage> completion) {}
    private static volatile PaperIntegrationService current;
    private final LunaChatBukkit plugin;
    private final ChannelManager manager;
    private final InMemoryChannelDirectory directory = new InMemoryChannelDirectory();
    private final ThreadLocal<Pending> externalCall = new ThreadLocal<>();
    private final ThreadLocal<Boolean> canonicalRender = new ThreadLocal<>();
    private final ThreadLocal<UUID> messageAuthor = new ThreadLocal<>();
    private final ThreadLocal<String> sourceLanguage = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> SUPPRESS_TRANSLATION = new ThreadLocal<>();
    private final IntegrationRuntime runtime;
    private final PaperNetworkEdge networkEdge;
    private final OrderedMessagePublisher outboundMessages;
    private volatile PaperTranslationDispatcher translation;
    private final PlayerTranslationPreferences translationPreferences;
    private final PlayerIgnorePreferences playerIgnorePreferences;
    private final java.util.function.Consumer<Runnable> dispatch;
    private final java.util.logging.Logger logger;
    private volatile com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.Settings authoritySettings =
            com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.Settings.empty();

    private PaperIntegrationService(LunaChatBukkit plugin, ChannelManager manager) {
        this.plugin = plugin;
        this.manager = manager;
        dispatch = task -> Bukkit.getScheduler().runTask(plugin, task);
        logger = plugin.getLogger();
        LunaChatConfig config = plugin.getLunaChatConfig();
        outboundMessages = new OrderedMessagePublisher(config.getIntegrationMaxPending(),
                this::deliverOutboundMessage, logger::warning);
        translationPreferences = "network_edge".equals(config.getIntegrationRole())
                ? PlayerTranslationPreferences.networkCache()
                : PlayerTranslationPreferences.open(new java.io.File(plugin.getDataFolder(), "translation-preferences.yml"), logger);
        playerIgnorePreferences = "network_edge".equals(config.getIntegrationRole())
                ? PlayerIgnorePreferences.inMemory()
                : PlayerIgnorePreferences.open(new java.io.File(plugin.getDataFolder(), "player-ignores.yml"), logger);
        refresh();
        if ("network_edge".equals(config.getIntegrationRole())) {
            runtime = IntegrationRuntime.edge(directory, Clock.systemUTC());
            networkEdge = PaperNetworkEdge.create(plugin, this, config);
            translation = createTranslationDispatcher(config);
        } else if ("standalone".equals(config.getIntegrationRole())) {
            runtime = IntegrationRuntime.authority(RuntimeRole.STANDALONE_AUTHORITY, directory,
                    new com.github.ucchyocean.lunachat.core.ExternalDeliverySink() {
                        @Override public java.util.concurrent.CompletionStage<AcceptedMessage> commit(AcceptedMessage message) {
                            return deliverExternal(message);
                        }
                        @Override public java.util.concurrent.CompletionStage<AcceptedMessage> commit(
                                AcceptedMessage message, String locale) {
                            return deliverExternal(message, locale);
                        }
                    }, Clock.systemUTC(), config.getIntegrationServerId(),
                    config.getIntegrationMaxPending(), config.getIntegrationDedupCapacity());
            networkEdge = null;
            translation = createTranslationDispatcher(config);
        } else {
            throw new IllegalArgumentException("Unknown integration.role: " + config.getIntegrationRole());
        }
    }

    /** Platform seam for delivery tests; production still dispatches on Bukkit's main thread. */
    PaperIntegrationService(ChannelManager manager, java.util.function.Consumer<Runnable> dispatch,
            java.util.logging.Logger logger) {
        this.plugin = null; this.manager = manager; this.dispatch = dispatch; this.logger = logger;
        this.networkEdge = null;
        this.outboundMessages = new OrderedMessagePublisher(256, this::deliverOutboundMessage, logger::warning);
        this.translation = null;
        this.translationPreferences = PlayerTranslationPreferences.inMemory();
        this.playerIgnorePreferences = PlayerIgnorePreferences.inMemory();
        refresh();
        runtime = IntegrationRuntime.authority(RuntimeRole.STANDALONE_AUTHORITY, directory,
                new ExternalDeliverySink() {
                    @Override public CompletionStage<AcceptedMessage> commit(AcceptedMessage message) {
                        return deliverExternal(message);
                    }

                    @Override public CompletionStage<AcceptedMessage> commit(AcceptedMessage message, String locale) {
                        return deliverExternal(message, locale);
                    }
                }, Clock.systemUTC(), "delivery-test", 32, 128);
    }

    public static PaperIntegrationService start(LunaChatBukkit plugin, ChannelManager manager) {
        PaperIntegrationService service = new PaperIntegrationService(plugin, manager);
        current = service;
        Bukkit.getServicesManager().register(LunaChatIntegrationApi.class, service.runtime, plugin, ServicePriority.Normal);
        return service;
    }

    public static PaperIntegrationService current() { return current; }

    public void refresh() {
        directory.replace(channelSnapshot());
    }

    List<ChannelDescriptor> channelSnapshot() {
        return manager.getChannels().stream().filter(channel -> !channel.isPersonalChat() && channel.isVisible())
                .map(channel -> new ChannelDescriptor(channel.getChannelId(), channel.getName(),
                        channel.getAlias().isBlank() ? Set.of() : Set.of(channel.getAlias()),
                        channel.isAcceptsExternalMessages() && !channel.isWorldRange())).toList();
    }

    private java.util.concurrent.CompletionStage<AcceptedMessage> deliverExternal(AcceptedMessage proposed) {
        return renderAccepted(proposed);
    }

    private java.util.concurrent.CompletionStage<AcceptedMessage> deliverExternal(AcceptedMessage proposed, String locale) {
        return renderAccepted(proposed, locale);
    }

    java.util.concurrent.CompletionStage<AcceptedMessage> renderAccepted(AcceptedMessage proposed) {
        return renderAccepted(proposed, "");
    }

    java.util.concurrent.CompletionStage<AcceptedMessage> renderAccepted(AcceptedMessage proposed, String sourceLocale) {
        CompletableFuture<AcceptedMessage> completion = new CompletableFuture<>();
        dispatch.accept(() -> {
            Channel channel = manager.getChannels().stream()
                    .filter(candidate -> candidate.getChannelId().equals(proposed.channelId())).findFirst().orElse(null);
            if (channel == null || (proposed.origin().kind() == OriginKind.EXTERNAL
                    && !channel.isAcceptsExternalMessages())) {
                completion.complete(null);
                return;
            }
            boolean preserveCanonicalContent = preservesCanonicalContent(runtime.runtimeRole(), proposed.origin().kind());
            if (preserveCanonicalContent) canonicalRender.set(Boolean.TRUE);
            if (proposed.author() instanceof MessageAuthor.Player player) messageAuthor.set(player.uuid());
            if (sourceLocale != null && !sourceLocale.isBlank()) sourceLanguage.set(sourceLocale);
            if (!preserveCanonicalContent) externalCall.set(new Pending(proposed, completion));
            try {
                String displayName = switch (proposed.author()) {
                    case MessageAuthor.Player player -> player.displayName();
                    case MessageAuthor.External external -> external.displayName();
                    case MessageAuthor.System system -> system.name();
                };
                String displaySource = displaySourceFor(proposed);
                String rendered = preserveCanonicalContent
                        ? channel.chatFromAcceptedSource(displayName, displaySource, proposed.content())
                        : channel.chatFromOtherSourceAndReturn(displayName, displaySource, proposed.content());
                if (!completion.isDone()) completion.complete(withContent(proposed, rendered));
            } catch (RuntimeException error) {
                logger.warning("LunaChat external rendering failed: messageId=" + proposed.messageId()
                        + ", error=" + error.getClass().getSimpleName()
                        + (error.getStackTrace().length == 0 ? "" : ", at=" + error.getStackTrace()[0]));
                completion.completeExceptionally(error);
            } finally {
                externalCall.remove();
                canonicalRender.remove();
                messageAuthor.remove();
                sourceLanguage.remove();
            }
        });
        return completion;
    }

    /**
     * Origin namespaces are routing/audit metadata, not Minecraft player display
     * suffixes.  External bridges already provide their own display name.
     */
    static String displaySourceFor(AcceptedMessage message) {
        return message.origin().kind() == OriginKind.SYSTEM ? message.origin().namespace() : null;
    }

    /**
     * Minecraft/system messages arriving at an edge were finalized by their
     * source Paper. External messages originate at Velocity and therefore must
     * pass through one Paper's LunaChat filters and events before acknowledgement.
     */
    static boolean preservesCanonicalContent(RuntimeRole role, OriginKind origin) {
        return role == RuntimeRole.NETWORK_EDGE && origin != OriginKind.EXTERNAL;
    }

    private static AcceptedMessage withContent(AcceptedMessage proposed, String content) {
        return new AcceptedMessage(proposed.messageId(), proposed.channelId(), proposed.channelName(),
                proposed.origin(), proposed.author(), proposed.sourceServerId(), content,
                proposed.createdAt(), proposed.expiresAt());
    }

    /** Called after filters/events and the Bukkit delivery loop have completed. */
    public void accepted(Channel channel, ChannelMember member, String finalContent,
            int recipientsBeforeEvents, int deliveredRecipients) {
        accepted(channel, member, finalContent, recipientsBeforeEvents, deliveredRecipients, null);
    }

    /** Preserves the effective per-message source language in network message metadata. */
    public void accepted(Channel channel, ChannelMember member, String finalContent,
            int recipientsBeforeEvents, int deliveredRecipients, String effectiveSourceLanguage) {
        if (channel.isPersonalChat()) return;
        if (Boolean.TRUE.equals(canonicalRender.get())) return;
        Pending pending = externalCall.get();
        if (pending != null) {
            AcceptedMessage proposed = pending.proposed();
            if (deliveredRecipients == 0) {
                logger.warning("LunaChat external delivery had no local recipients: messageId="
                        + proposed.messageId() + ", channelId=" + channel.getChannelId()
                        + ", channel=" + channel.getName() + ", recipientsBeforeEvents="
                        + recipientsBeforeEvents + ", recipientsAfterEvents=" + deliveredRecipients
                        + ", broadcast=" + channel.isBroadcastChannel()
                        + ", configuredMembers=" + channel.getMembers().size());
            } else {
                logger.fine("LunaChat external delivery completed: messageId="
                        + proposed.messageId() + ", channelId=" + channel.getChannelId()
                        + ", recipients=" + deliveredRecipients);
            }
            pending.completion().complete(new AcceptedMessage(proposed.messageId(), channel.getChannelId(),
                    channel.getName(), proposed.origin(), proposed.author(), proposed.sourceServerId(), finalContent,
                    proposed.createdAt(), proposed.expiresAt()));
            return;
        }
        String locale = effectiveSourceLanguage;
        if (locale == null || locale.isBlank()) locale = currentSourceLocale();
        if ((locale == null || locale.isBlank())
                && member instanceof ChannelMemberBukkit bukkit && bukkit.getPlayer() != null) {
            locale = playerLanguage(bukkit.getPlayer());
        }
        if (runtime.runtimeRole() == RuntimeRole.NETWORK_EDGE) {
            if (networkEdge != null && networkEdge.isReady()) {
                publishLocalMessage(localMessage(channel, member, finalContent), locale, true);
            }
            return;
        }
        publishLocalMessage(localMessage(channel, member, finalContent), locale, false);
    }

    private void publishLocalMessage(AcceptedMessage message, String sourceLanguage, boolean networked) {
        OrderedMessagePublisher.Reservation reservation =
                outboundMessages.reserve(message, sourceLanguage, networked);
        if (reservation == null) {
            outboundMessages.publishOriginalOnSaturation(message, sourceLanguage, networked);
            return;
        }
        try {
            externalTranslation(message, sourceLanguage)
                    .orTimeout(outboundTranslationWaitMillis(message.expiresAt(), Instant.now()),
                            java.util.concurrent.TimeUnit.MILLISECONDS)
                    .whenComplete((translations, failure) -> {
                        if (failure != null) {
                            logger.warning("LunaChat external translation failed; sending original message ("
                                    + failure.getClass().getSimpleName() + ").");
                            outboundMessages.complete(reservation, Map.of());
                        } else {
                            outboundMessages.complete(reservation, translations);
                        }
                    });
        } catch (RuntimeException failure) {
            logger.warning("LunaChat external translation failed; sending original message ("
                    + failure.getClass().getSimpleName() + ").");
            outboundMessages.complete(reservation, Map.of());
        }
    }

    static long outboundTranslationWaitMillis(Instant expiresAt, Instant now) {
        long untilExpiry = Math.max(0L, Duration.between(now, expiresAt).toMillis());
        return Math.min(MAX_EXTERNAL_TRANSLATION_WAIT.toMillis(), untilExpiry);
    }

    private void deliverOutboundMessage(OrderedMessagePublisher.OutboundMessage outbound) {
        if (outbound.networked()) {
            if (networkEdge != null) {
                networkEdge.offer(outbound.message(), outbound.sourceLanguage(), outbound.translations());
            }
        } else {
            runtime.authorityGateway().accept(outbound.message(), outbound.sourceLanguage(), outbound.translations());
        }
    }

    private java.util.concurrent.CompletableFuture<Map<String, String>> externalTranslation(
            AcceptedMessage message, String sourceLanguage) {
        if (plugin == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(Map.of());
        }
        if (networkEdge != null) {
            Set<String> targets = runtime.externalTranslationDemandSnapshot()
                    .getOrDefault(message.channelId(), Set.of());
            if (targets.isEmpty() || translation == null) {
                return java.util.concurrent.CompletableFuture.completedFuture(Map.of());
            }
            List<java.util.concurrent.CompletableFuture<Map.Entry<String, String>>> translations = targets.stream()
                    .map(target -> {
                        LanguageTag language = LanguageTag.parse(target).orElse(null);
                        if (language == null) return java.util.concurrent.CompletableFuture
                                .<Map.Entry<String, String>>completedFuture(null);
                        return translation.translateForExternalTarget(message.content(), sourceLanguage, language,
                                message.channelId().value()).thenApply(result -> result
                                        .filter(value -> !value.equals(message.content()))
                                        .map(value -> Map.entry(language.value(), value)).orElse(null));
                    }).toList();
            return java.util.concurrent.CompletableFuture.allOf(
                    translations.toArray(java.util.concurrent.CompletableFuture[]::new)).thenApply(ignored -> {
                        Map<String, String> result = new java.util.HashMap<>();
                        translations.stream().map(java.util.concurrent.CompletableFuture::join)
                                .filter(java.util.Objects::nonNull)
                                .forEach(entry -> result.put(entry.getKey(), entry.getValue()));
                        return Map.copyOf(result);
                    });
        }
        return externalTranslation(runtime, translation, plugin.getLunaChatConfig().isTranslationExternalEnabled(),
                plugin.getLunaChatConfig().getTranslationExternalTargetLanguage(), message, sourceLanguage);
    }

    static java.util.concurrent.CompletableFuture<Map<String, String>> externalTranslation(
            IntegrationRuntime runtime, PaperTranslationDispatcher translation, boolean enabled,
            LanguageTag target, AcceptedMessage message, String sourceLanguage) {
        if (!enabled || translation == null || runtime == null || target == null
                || !runtime.isExternalTranslationDemanded(message.channelId(), target.value())) {
            return java.util.concurrent.CompletableFuture.completedFuture(Map.of());
        }
        return translation.translateForExternalTarget(message.content(), sourceLanguage, target,
                message.channelId().value())
                .thenApply(translated -> translated
                        .map(text -> Map.of(target.value(), text))
                        .orElseGet(Map::of));
    }

    /** True while a network-authority-finalized message is being displayed. */
    public boolean isCanonicalRender() {
        return Boolean.TRUE.equals(canonicalRender.get());
    }

    public String currentSourceLocale() { return sourceLanguage.get(); }

    public UUID currentMessageAuthorId() { return messageAuthor.get(); }

    public boolean isTranslationActive() { return translation != null; }
    public boolean isNetworkEdge() { return runtime.runtimeRole() == RuntimeRole.NETWORK_EDGE; }

    /** Reports this Paper process' local translation setup without revealing any credential values. */
    public String translationProviderStatus() {
        if (plugin == null) return "§c翻訳プロバイダー状態はPaperプラグイン上でのみ確認できます。";
        if (networkEdge != null) return "§7翻訳プロバイダーとDBキャッシュはVelocityが管理します。"
                + " §7Paper outcomes=" + translation.diagnosticSummary()
                + " §7Velocityで/lcv statusを確認してください。";
        return PaperTranslationDispatcher.translationRuntimeStatus(plugin.getLunaChatConfig()).toAdminMessage();
    }

    public Optional<LanguageTag> playerTranslationLanguage(UUID playerId) {
        return translationPreferences.get(playerId);
    }

    public List<LanguageTag> translationAllowedLanguages() {
        return plugin == null ? List.of(LanguageTag.of("en"), LanguageTag.of("ja"))
                : plugin.getLunaChatConfig().getTranslationAllowedLanguages();
    }

    /** Resolves a user-supplied alias to the canonical configured translation language. */
    public Optional<LanguageTag> matchTranslationLanguage(LanguageTag requested) {
        return LanguageTag.matchAllowed(requested, translationAllowedLanguages());
    }

    public boolean isPlayerTranslationEnabled(UUID playerId) {
        return translationPreferences.isTranslationEnabled(playerId);
    }

    public java.util.Set<UUID> playerIgnoredPlayers(UUID playerId) {
        return playerIgnorePreferences.get(playerId);
    }

    public java.util.Set<UUID> adminIgnoredPlayers(UUID playerId) {
        return playerIgnorePreferences.getAdmin(playerId);
    }

    public boolean usesNetworkAuthority() { return networkEdge != null; }

    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            playerIgnorePreferences(UUID playerId) {
        if (networkEdge != null) return networkEdge.requestPlayerPreferences(playerId);
        return java.util.concurrent.CompletableFuture.completedFuture(cachedPlayerPreferences(playerId));
    }

    public boolean isPlayerIgnoring(UUID recipientId, UUID senderId) {
        if (recipientId == null || senderId == null || recipientId.equals(senderId)) return false;
        // In network mode, fail closed until the authoritative ignore list has
        // been loaded for this backend session, avoiding a transfer-time leak.
        if (networkEdge != null && !playerIgnorePreferences.isLoaded(recipientId)) return true;
        return com.github.ucchyocean.lunachat.core.network.PlayerIgnorePolicy.hides(
                recipientId, senderId, union(playerIgnorePreferences.get(recipientId),
                        playerIgnorePreferences.getAdmin(recipientId)));
    }

    private static java.util.Set<UUID> union(java.util.Set<UUID> first, java.util.Set<UUID> second) {
        java.util.HashSet<UUID> result = new java.util.HashSet<>(first);
        result.addAll(second);
        return java.util.Set.copyOf(result);
    }

    public boolean hasPlayerIgnorePreferences(UUID playerId) {
        return networkEdge == null || playerIgnorePreferences.isLoaded(playerId);
    }

    void markPlayerIgnorePreferencesUnloaded(UUID playerId) {
        playerIgnorePreferences.markUnloaded(playerId);
    }

    void replacePlayerIgnorePreferences(UUID playerId, java.util.Set<UUID> ignored) throws IOException {
        playerIgnorePreferences.replace(playerId, ignored);
    }

    void replacePlayerPreferences(com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.Preferences value)
            throws IOException {
        playerIgnorePreferences.replace(value.owner(), value.ignoredPlayers(), value.adminIgnoredPlayers());
        translationPreferences.replaceNetwork(value.owner(), value.translationLanguage() == null ? null
                : LanguageTag.of(value.translationLanguage()), value.translationEnabled());
    }

    void markPlayerPreferencesUnloaded(UUID playerId) {
        playerIgnorePreferences.markUnloaded(playerId);
        translationPreferences.markUnloaded(playerId);
    }

    com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State cachedPlayerPreferences(UUID playerId) {
        return new com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State("OK",
                new com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.Preferences(playerId,
                        playerIgnorePreferences.get(playerId), playerIgnorePreferences.getAdmin(playerId),
                        translationPreferences.get(playerId).map(LanguageTag::value).orElse(null),
                        translationPreferences.isTranslationEnabled(playerId)));
    }

    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            updatePlayerIgnore(UUID owner, UUID target, boolean ignored) {
        if (networkEdge != null) return networkEdge.updatePlayerIgnore(owner, target, ignored);
        java.util.Set<UUID> updated = new java.util.HashSet<>(playerIgnorePreferences.get(owner));
        if (ignored) updated.add(target); else updated.remove(target);
        try {
            playerIgnorePreferences.replace(owner, updated);
            return java.util.concurrent.CompletableFuture.completedFuture(cachedPlayerPreferences(owner));
        } catch (IOException failure) {
            return java.util.concurrent.CompletableFuture.failedFuture(failure);
        }
    }

    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            updateAdminPlayerIgnore(UUID owner, UUID target, boolean ignored) {
        if (networkEdge != null) return networkEdge.updateAdminPlayerIgnore(owner, target, ignored);
        java.util.Set<UUID> updated = new java.util.HashSet<>(playerIgnorePreferences.getAdmin(owner));
        if (ignored) updated.add(target); else updated.remove(target);
        try {
            playerIgnorePreferences.replace(owner, playerIgnorePreferences.get(owner), updated);
            return java.util.concurrent.CompletableFuture.completedFuture(cachedPlayerPreferences(owner));
        } catch (IOException failure) {
            return java.util.concurrent.CompletableFuture.failedFuture(failure);
        }
    }

    public java.util.UUID playerIdForName(String playerName) {
        if (playerName == null || playerName.isBlank()) return null;
        Player local = Bukkit.getPlayerExact(playerName);
        if (local != null) return local.getUniqueId();
        if (networkEdge != null) {
            java.util.UUID online = networkEdge.networkPlayerId(playerName);
            if (online != null) return online;
        }
        String cached = com.github.ucchyocean.lc3.LunaChat.getUUIDCacheData().getUUIDFromName(playerName);
        if (cached == null) return null;
        try { return UUID.fromString(cached); }
        catch (IllegalArgumentException malformed) { return null; }
    }

    public void setPlayerTranslationLanguage(UUID playerId, LanguageTag language) throws IOException {
        if (networkEdge != null) throw new IOException("Use updatePlayerTranslationLanguage in network mode");
        translationPreferences.set(playerId, language);
    }

    public void setPlayerTranslationEnabled(UUID playerId, boolean enabled) throws IOException {
        if (networkEdge != null) throw new IOException("Use updatePlayerTranslationEnabled in network mode");
        translationPreferences.setTranslationEnabled(playerId, enabled);
    }

    /** A selected locale describes both the player's source and recipient language. */
    public String playerLanguage(Player player) {
        if (player == null) return "";
        return PlayerTranslationPreferences.languageOrClient(
                translationPreferences.get(player.getUniqueId()), player.getLocale());
    }

    public boolean resetPlayerTranslationLanguage(UUID playerId) throws IOException {
        if (networkEdge != null) throw new IOException("Use resetPlayerTranslationLanguageAsync in network mode");
        return translationPreferences.reset(playerId);
    }

    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            playerTranslationPreferences(UUID playerId) {
        return networkEdge == null
                ? java.util.concurrent.CompletableFuture.completedFuture(cachedPlayerPreferences(playerId))
                : networkEdge.requestPlayerPreferences(playerId);
    }

    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            updatePlayerTranslationLanguage(UUID playerId, LanguageTag language) {
        if (language == null) return java.util.concurrent.CompletableFuture.failedFuture(
                new IllegalArgumentException("missing translation language"));
        if (networkEdge != null) return networkEdge.updatePlayerTranslation(playerId,
                com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.Mutation.translationLanguage(
                        playerId, language.value()));
        try {
            translationPreferences.set(playerId, language);
            return java.util.concurrent.CompletableFuture.completedFuture(cachedPlayerPreferences(playerId));
        } catch (IOException failure) { return java.util.concurrent.CompletableFuture.failedFuture(failure); }
    }

    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            resetPlayerTranslationLanguageAsync(UUID playerId) {
        if (networkEdge != null) return networkEdge.updatePlayerTranslation(playerId,
                com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.Mutation.translationLanguage(playerId, null));
        try {
            translationPreferences.reset(playerId);
            return java.util.concurrent.CompletableFuture.completedFuture(cachedPlayerPreferences(playerId));
        } catch (IOException failure) { return java.util.concurrent.CompletableFuture.failedFuture(failure); }
    }

    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            updatePlayerTranslationEnabled(UUID playerId, boolean enabled) {
        if (networkEdge != null) return networkEdge.updatePlayerTranslation(playerId,
                com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.Mutation.translationEnabled(playerId, enabled));
        try {
            translationPreferences.setTranslationEnabled(playerId, enabled);
            return java.util.concurrent.CompletableFuture.completedFuture(cachedPlayerPreferences(playerId));
        } catch (IOException failure) { return java.util.concurrent.CompletableFuture.failedFuture(failure); }
    }

    /** Enables automatic translation for every saved and currently online network player. */
    public java.util.concurrent.CompletableFuture<com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State>
            enableAllPlayerTranslations(UUID actor) {
        if (networkEdge != null) return networkEdge.enableAllPlayerTranslations(actor);
        return java.util.concurrent.CompletableFuture.completedFuture(new
                com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec.State("UNAVAILABLE",
                cachedPlayerPreferences(actor).preferences()));
    }

    public void playerDisconnected(UUID playerId) {
        PaperTranslationDispatcher.disconnected(playerId);
    }

    public void withSourceLocale(String locale, Runnable action) {
        if (locale != null && !locale.isBlank()) sourceLanguage.set(locale);
        try { action.run(); }
        finally { sourceLanguage.remove(); }
    }

    public boolean dispatchTranslation(String locale, String body, List<ChannelMember> recipients,
            com.github.ucchyocean.lc3.util.ClickableFormat format) {
        return dispatchTranslation(locale, body, recipients, format, null);
    }

    public boolean dispatchTranslation(String locale, String body, List<ChannelMember> recipients,
            com.github.ucchyocean.lc3.util.ClickableFormat format, UUID senderId) {
        return dispatchTranslation(locale, body, recipients, format, senderId, null);
    }

    public boolean dispatchTranslation(String locale, String body, List<ChannelMember> recipients,
            com.github.ucchyocean.lc3.util.ClickableFormat format, UUID senderId, Channel channel) {
        if (translation == null || Boolean.TRUE.equals(SUPPRESS_TRANSLATION.get())) return false;
        return translation.dispatch(locale, body, recipients, format == null ? null : format.toString(),
                senderId, channel);
    }

    public boolean dispatchNormalTranslation(String locale, String body, java.util.Collection<Player> recipients,
            String format, String displayName, boolean clickable, String japanizeTemplate, String japanizeText) {
        return dispatchNormalTranslation(locale, body, recipients, format, displayName, clickable,
                japanizeTemplate, japanizeText, null);
    }

    public boolean dispatchNormalTranslation(String locale, String body, java.util.Collection<Player> recipients,
            String format, String displayName, boolean clickable, String japanizeTemplate, String japanizeText,
            UUID senderId) {
        if (translation == null || Boolean.TRUE.equals(SUPPRESS_TRANSLATION.get())) return false;
        return translation.dispatchNormal(locale, body, recipients, format, displayName, clickable,
                japanizeTemplate, japanizeText, senderId);
    }

    public static void runWithoutTranslation(Runnable action) {
        SUPPRESS_TRANSLATION.set(Boolean.TRUE);
        try { action.run(); }
        finally { SUPPRESS_TRANSLATION.remove(); }
    }

    private AcceptedMessage localMessage(Channel channel, ChannelMember member, String finalContent) {
        Instant now = Instant.now();
        UUID logicalId = UUID.randomUUID();
        MessageAuthor author;
        MessageOrigin origin;
        if (member instanceof ChannelMemberBukkit bukkit && bukkit.getPlayer() != null) {
            Player player = bukkit.getPlayer();
            author = new MessageAuthor.Player(player.getUniqueId(), player.getName(), member.getDisplayName());
            origin = new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", logicalId.toString());
        } else {
            author = new MessageAuthor.System(member == null ? "system" : member.getDisplayName());
            origin = new MessageOrigin(OriginKind.SYSTEM, "lunachat.system", logicalId.toString());
        }
        String sourceServerId = networkEdge == null
                ? plugin.getLunaChatConfig().getIntegrationServerId() : networkEdge.nodeId();
        return new AcceptedMessage(logicalId, channel.getChannelId(), channel.getName(),
                origin, author, sourceServerId, finalContent,
                now, now.plus(Duration.ofMinutes(5)));
    }

    public LunaChatIntegrationApi api() { return runtime; }

    ChannelManager channelManager() { return manager; }

    public CompletableFuture<PrivateMessageCodec.Result> requestPrivate(
            UUID sender, String senderName, String targetName, String content) {
        return requestPrivate(sender, senderName, targetName, content, "");
    }

    public CompletableFuture<PrivateMessageCodec.Result> requestPrivate(
            UUID sender, String senderName, String targetName, String content, String sourceLocale) {
        if (networkEdge == null) return CompletableFuture.completedFuture(
                new PrivateMessageCodec.Result("UNAVAILABLE", null, "", null));
        return requestPrivateFromPlayer(Bukkit.getPlayer(sender), content,
                player -> networkEdge.requestPrivate(player.getUniqueId(), senderName, targetName, content, sourceLocale));
    }

    static CompletableFuture<PrivateMessageCodec.Result> requestPrivateFromPlayer(Player player, String content,
            Function<Player, CompletableFuture<PrivateMessageCodec.Result>> send) {
        if (player == null) {
            return CompletableFuture.completedFuture(new PrivateMessageCodec.Result("NOT_FOUND", null, "", null));
        }
        if (!content.isEmpty() && LunaChatBukkitPlayerSpeechEvent.isDenied(player)) {
            return CompletableFuture.completedFuture(new PrivateMessageCodec.Result("MUTED", null, "", null));
        }
        return send.apply(player);
    }

    public java.util.List<String> visibleNetworkPlayerNames(ChannelMember sender, String prefix) {
        return networkEdge == null ? java.util.List.of() : networkEdge.visibleNetworkPlayerNames(sender, prefix);
    }

    public boolean isNetworkPresenceReady() {
        return networkEdge != null && networkEdge.isReady();
    }

    void networkConnected() {
        runtime.mutableStatus().update(NetworkState.DEGRADED, "AWAITING_CHANNEL_CATALOG");
    }

    /** The transport cannot send plugin messages until Paper has a player carrier. */
    void networkAwaitingPlayerCarrier() {
        runtime.mutableStatus().update(NetworkState.DEGRADED, carrierDiagnostic(false));
    }

    /** A carrier exists and HELLO is being sent; authority has not replied yet. */
    void networkConnecting() {
        runtime.mutableStatus().update(NetworkState.DEGRADED, carrierDiagnostic(true));
    }

    static String carrierDiagnostic(boolean carrierPresent) {
        return carrierPresent ? "AUTHORITY_CONNECTING" : "AWAITING_PLAYER_CARRIER";
    }

    void applyAuthorityCatalog(List<ChannelDescriptor> catalog) {
        manager.applyAuthoritySnapshot(catalog);
        directory.replace(channelSnapshot());
        runtime.mutableStatus().update(NetworkState.READY, "AUTHORITY_CATALOG_SYNCHRONIZED");
    }

    void applyExternalTranslationDemandSnapshot(Map<ChannelId, Set<String>> demands) {
        runtime.replaceNetworkExternalTranslationDemandSnapshot(demands);
    }

    void applyAuthoritySnapshot(com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.Snapshot snapshot) {
        boolean defaultChanged = !authoritySettings.defaultChannel().equals(snapshot.settings().defaultChannel());
        manager.applyAuthoritySnapshot(snapshot);
        authoritySettings = snapshot.settings();
        directory.replace(channelSnapshot());
        runtime.mutableStatus().update(NetworkState.READY, "AUTHORITY_MEMBERSHIP_SYNCHRONIZED");
        if (plugin != null) Bukkit.getOnlinePlayers().forEach(player ->
                dispatch.accept(() -> applyAuthorityLogin(player, defaultChanged)));
    }

    /** Applies Velocity defaults only after the authenticated STATE snapshot exists. */
    public void applyAuthorityLogin(Player player) {
        if (networkEdge != null) {
            markPlayerPreferencesUnloaded(player.getUniqueId());
            networkEdge.refreshPlayerPreferences(player.getUniqueId());
        }
        applyAuthorityLogin(player, false);
    }

    private void applyAuthorityLogin(Player player, boolean forceAuthorityDefault) {
        if (networkEdge == null) return;
        if (!networkEdge.isReady()) { networkEdge.connectNow(player); return; }
        ChannelMember member = ChannelMember.getChannelMember(player);
        for (String name : authoritySettings.forceJoinChannels()) {
            Channel channel = manager.getChannel(name);
            if (channel == null || channel.getMembers().contains(member)) continue;
            channel.requestAuthorityMembership(member, true).thenAccept(applied -> {
                if (applied && com.github.ucchyocean.lc3.LunaChat.getAPI().getDefaultChannel(player.getName()) == null)
                    com.github.ucchyocean.lc3.LunaChat.getAPI().setDefaultChannel(player.getName(), channel.getName());
            });
        }
        if ((forceAuthorityDefault || com.github.ucchyocean.lc3.LunaChat.getAPI().getDefaultChannel(player.getName()) == null)
                && !authoritySettings.defaultChannel().isEmpty()) {
            Channel channel = manager.getChannel(authoritySettings.defaultChannel());
            if (channel != null) com.github.ucchyocean.lc3.LunaChat.getAPI().setDefaultChannel(player.getName(), channel.getName());
        }
    }

    public CompletableFuture<Boolean> requestMembership(Channel channel, ChannelMember member, boolean joined) {
        String identity = member.toString();
        if (networkEdge == null || identity == null || !identity.startsWith("$")) {
            return CompletableFuture.completedFuture(false);
        }
        return networkEdge.requestMembership(channel.getChannelId(), UUID.fromString(identity.substring(1)), joined);
    }

    public CompletableFuture<ChannelCreationResult> requestChannelCreation(String name) {
        if (networkEdge == null) return CompletableFuture.completedFuture(ChannelCreationResult.UNAVAILABLE);
        return networkEdge.requestChannelCreation(name);
    }

    void networkUnavailable(String diagnostic) {
        runtime.mutableStatus().update(NetworkState.UNAVAILABLE, diagnostic);
    }

    public void stop() {
        outboundMessages.close();
        if (plugin != null) Bukkit.getServicesManager().unregister(LunaChatIntegrationApi.class, runtime);
        if (networkEdge != null) networkEdge.close();
        if (translation != null) translation.close();
        runtime.close();
        if (current == this) current = null;
    }

    public void reloadTranslation() {
        PaperTranslationDispatcher previous = translation;
        if (previous != null) previous.close();
        translation = createTranslationDispatcher(plugin.getLunaChatConfig());
    }

    private PaperTranslationDispatcher createTranslationDispatcher(LunaChatConfig config) {
        if (networkEdge == null) return PaperTranslationDispatcher.create(config, logger, translationPreferences);
        return PaperTranslationDispatcher.networkClient(config, logger, translationPreferences,
                (recipient, channelId, source, target, text) -> recipient == null
                        ? networkEdge.translateExternal(channelId, source, target, text)
                        : networkEdge.translate(recipient, source, target, text));
    }

    public List<TranslationPhraseBook.Entry> translationPhrases() {
        return PaperTranslationDispatcher.loadPhraseEntries(logger);
    }

    public CompletableFuture<com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec.State>
            translationPhraseRequest(com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec.Request request) {
        if (networkEdge != null) return networkEdge.requestTranslationPhrases(request);
        try {
            var codec = new com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec();
            List<TranslationPhraseBook.Entry> entries = new java.util.ArrayList<>(translationPhrases());
            String status = "OK";
            switch (request.action()) {
                case LIST -> {
                    entries.sort(java.util.Comparator.comparing((TranslationPhraseBook.Entry entry) -> entry.source().value())
                            .thenComparing(entry -> entry.target().value()).thenComparing(TranslationPhraseBook.Entry::text));
                    int from = Math.min(request.offset(), entries.size());
                    int to = Math.min(entries.size(), from + codec.PAGE_SIZE);
                    return CompletableFuture.completedFuture(new com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec.State(
                            "OK", entries.size(), entries.subList(from, to)));
                }
                case ADD -> {
                    TranslationPhraseBook.Entry entry = new TranslationPhraseBook.Entry(LanguageTag.of(request.source()),
                            request.text(), LanguageTag.of(request.target()), request.translation());
                    entries.removeIf(existing -> existing.source().equals(entry.source())
                            && existing.target().equals(entry.target()) && existing.text().equals(entry.text()));
                    entries.add(entry);
                }
                case REMOVE -> {
                    boolean removed = entries.removeIf(existing -> existing.source().value().equals(request.source())
                            && existing.target().value().equals(request.target()) && existing.text().equals(request.text()));
                    if (!removed) status = "NOT_FOUND";
                }
            }
            if ("NOT_FOUND".equals(status)) return CompletableFuture.completedFuture(
                    new com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec.State(status, entries.size(), List.of()));
            PaperTranslationDispatcher.savePhraseEntries(logger, entries);
            PaperTranslationDispatcher currentTranslation = translation;
            if (currentTranslation != null) currentTranslation.reloadPhraseBook(logger);
            return CompletableFuture.completedFuture(new com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec.State(
                    status, entries.size(), List.of()));
        } catch (IOException | RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    public CompletableFuture<Integer> importLocalTranslationPhrases() {
        List<TranslationPhraseBook.Entry> entries = PaperTranslationDispatcher.loadPhraseEntries(logger);
        CompletableFuture<Integer> imported = CompletableFuture.completedFuture(0);
        for (TranslationPhraseBook.Entry entry : entries) {
            imported = imported.thenCompose(count -> translationPhraseRequest(
                    com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec.Request.add(entry))
                    .thenApply(state -> {
                        if (state == null || !"OK".equals(state.status())) {
                            throw new java.util.concurrent.CompletionException(
                                    new IOException("Velocity phrasebook import stopped: "
                                            + (state == null ? "no response" : state.status())));
                        }
                        return count + 1;
                    }));
        }
        return imported;
    }

    public void addTranslationPhrase(TranslationPhraseBook.Entry entry) throws IOException {
        List<TranslationPhraseBook.Entry> entries = new java.util.ArrayList<>(translationPhrases());
        entries.removeIf(existing -> existing.source().equals(entry.source())
                && existing.target().equals(entry.target()) && existing.text().equals(entry.text()));
        entries.add(entry);
        PaperTranslationDispatcher.savePhraseEntries(logger, entries);
        PaperTranslationDispatcher currentTranslation = translation;
        if (currentTranslation != null) currentTranslation.reloadPhraseBook(logger);
    }

    public boolean removeTranslationPhrase(LanguageTag source, LanguageTag target, String text) throws IOException {
        TranslationPhraseBook.Entry key = new TranslationPhraseBook.Entry(source, text, target, "remove");
        List<TranslationPhraseBook.Entry> entries = new java.util.ArrayList<>(translationPhrases());
        boolean removed = entries.removeIf(existing -> existing.source().equals(key.source())
                && existing.target().equals(key.target()) && existing.text().equals(key.text()));
        if (!removed) return false;
        PaperTranslationDispatcher.savePhraseEntries(logger, entries);
        PaperTranslationDispatcher currentTranslation = translation;
        if (currentTranslation != null) currentTranslation.reloadPhraseBook(logger);
        return true;
    }
}
