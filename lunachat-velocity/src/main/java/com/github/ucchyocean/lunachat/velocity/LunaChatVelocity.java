package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.api.LunaChatApiProvider;
import com.github.ucchyocean.lunachat.api.LunaChatIntegrationApi;
import com.github.ucchyocean.lunachat.core.network.SharedPassphrase;
import com.github.ucchyocean.lunachat.core.network.NetworkProtocol;
import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.scheduler.ScheduledTask;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

@Plugin(id = "lunachat", name = "LunaChat", version = "4.0.37-SNAPSHOT",
        dependencies = {@Dependency(id = "svsync", optional = true)},
        description = "LunaChat network authority for Velocity 4.1",
        url = "https://github.com/noasaba/LunaChat", authors = {"NoaSaba / NanoSize"})
public final class LunaChatVelocity implements LunaChatApiProvider {
    public static final MinecraftChannelIdentifier CHANNEL = MinecraftChannelIdentifier.create(
            "lunachat", "network_v" + NetworkProtocol.VERSION);
    private static final java.util.List<MinecraftChannelIdentifier> PREVIOUS_CHANNELS = java.util.List.of(
            MinecraftChannelIdentifier.create("lunachat", "network_v16"),
            MinecraftChannelIdentifier.create("lunachat", "network_v15"),
            MinecraftChannelIdentifier.create("lunachat", "network_v14"),
            MinecraftChannelIdentifier.create("lunachat", "network_v13"),
            MinecraftChannelIdentifier.create("lunachat", "network_v12"),
            MinecraftChannelIdentifier.create("lunachat", "network_v11"),
            MinecraftChannelIdentifier.create("lunachat", "network_v10"));
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;
    private volatile VelocityNetworkAuthority authority;
    private volatile VelocityTranslationRuntime translationRuntime;
    private volatile ScheduledTask networkTask;
    private volatile PresenceVisibilityProvider presenceVisibilityProvider;
    private volatile SVSyncVisibilityIntegration svsyncVisibility;
    private record QueuedVisibility(SVSyncVisibilityIntegration.Change change, long connectionGeneration) {}
    private final ArrayDeque<QueuedVisibility> visibilityChanges = new ArrayDeque<>();
    private final Object visibilityApplyLock = new Object();
    private final Map<UUID, Long> connectionGenerations = new HashMap<>();
    private final VisibilityChangeValidator visibilityChangeValidator = new VisibilityChangeValidator();
    private boolean visibilityDrainScheduled;
    private final java.util.concurrent.atomic.AtomicBoolean oldWireWarningLogged = new java.util.concurrent.atomic.AtomicBoolean();

    @Inject
    public LunaChatVelocity(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onInitialize(ProxyInitializeEvent event) {
        try {
            Properties config = loadConfig();
            byte[] secret = resolveSecret(config);
            translationRuntime = VelocityTranslationRuntime.load(dataDirectory, logger);
            int pending = VelocityNetworkConfig.bounded(config, "maxPending", 256);
            int receipts = VelocityNetworkConfig.bounded(config, "receiptCapacity", 4096);
            proxy.getChannelRegistrar().register(CHANNEL);
            PREVIOUS_CHANNELS.forEach(proxy.getChannelRegistrar()::register);
            AuthorityChannelStore store = new AuthorityChannelStore(dataDirectory);
            authority = new VelocityNetworkAuthority(proxy, logger, CHANNEL, store, secret, pending, receipts,
                    translationRuntime);
            svsyncVisibility = SVSyncVisibilityIntegration.connect(proxy, logger, this::queueVisibilityChange).orElse(null);
            if (svsyncVisibility != null) presenceVisibilityProvider = player -> svsyncVisibility.visibility(player.getUniqueId());
            authority.setPresenceVisibilityProvider(presenceVisibilityProvider);
            VelocityAuthorityCommand.register(proxy.getCommandManager(), authority);
            networkTask = proxy.getScheduler().buildTask(this, this::tick).repeat(Duration.ofSeconds(1)).schedule();
            logger.info("LunaChat network authority ready (API {}, wire {}; older peers are rejected)",
                    authority.runtime().apiVersion(), NetworkProtocol.VERSION);
        } catch (Exception failure) {
            logger.error("LunaChat authority failed closed during initialization", failure);
            VelocityNetworkAuthority partiallyStarted = authority;
            authority = null;
            if (partiallyStarted != null) partiallyStarted.close();
            VelocityTranslationRuntime translation = translationRuntime;
            translationRuntime = null;
            if (translation != null) translation.close();
        }
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (PREVIOUS_CHANNELS.contains(event.getIdentifier())) {
            event.setResult(PluginMessageEvent.ForwardResult.handled());
            if (oldWireWarningLogged.compareAndSet(false, true)) {
                logger.warn("Rejected older LunaChat backend wire; wire 17 is required. Upgrade Paper and Velocity together.");
            }
            return;
        }
        if (!CHANNEL.equals(event.getIdentifier())) return;
        VelocityNetworkAuthority current = authority;
        if (current == null) {
            event.setResult(PluginMessageEvent.ForwardResult.handled());
            return;
        }
        current.handle(event);
    }

    @Subscribe
    public void onServerConnected(ServerConnectedEvent event) {
        VelocityNetworkAuthority current = authority; if (current == null) return;
        drainVisibilityChanges();
        var previous = event.getPreviousServer();
        if (previous.isEmpty()) synchronized (visibilityChanges) {
            connectionGenerations.merge(event.getPlayer().getUniqueId(), 1L, Long::sum);
        }
        // Backend JOIN/QUIT notifications are rendered only by the affected
        // Paper server. Do not collapse this connection into a proxy MOVE.
        current.refreshPlayerDirectory(event.getPlayer(), event.getServer().getServerInfo().getName());
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        VelocityNetworkAuthority current = authority; if (current == null) return;
        drainVisibilityChanges();
        synchronized (visibilityChanges) {
            connectionGenerations.merge(event.getPlayer().getUniqueId(), 1L, Long::sum);
        }
        current.removePlayerFromDirectory(event.getPlayer().getUniqueId(), event.getPlayer().getUsername());
    }

    /** Called by an SVSync-compatible bridge; null restores the no-provider PUBLIC default. */
    public void setPresenceVisibilityProvider(PresenceVisibilityProvider provider) {
        presenceVisibilityProvider = provider;
        VelocityNetworkAuthority current = authority;
        if (current != null) current.setPresenceVisibilityProvider(provider);
    }

    private void tick() {
        VelocityNetworkAuthority current = authority;
        if (current != null) current.tick();
    }

    private void queueVisibilityChange(SVSyncVisibilityIntegration.Change change) {
        synchronized (visibilityChanges) {
            if (!visibilityChangeValidator.reserve(change.sequence())) {
                logger.warn("Discarded out-of-order SVSync visibility event: player={}, sequence={}",
                        change.player(), change.sequence());
                return;
            }
            long generation = connectionGenerations.getOrDefault(change.player(), 0L);
            visibilityChanges.addLast(new QueuedVisibility(change, generation));
            if (visibilityDrainScheduled) return;
            visibilityDrainScheduled = true;
        }
        proxy.getScheduler().buildTask(this, this::drainVisibilityChanges).schedule();
    }

    private void drainVisibilityChanges() {
        synchronized (visibilityApplyLock) {
            while (true) {
                QueuedVisibility queued;
                synchronized (visibilityChanges) {
                    queued = visibilityChanges.pollFirst();
                    if (queued == null) {
                        visibilityDrainScheduled = false;
                        return;
                    }
                }
                applyVisibilityChange(queued);
            }
        }
    }

    private void applyVisibilityChange(QueuedVisibility queued) {
        SVSyncVisibilityIntegration.Change change = queued.change();
        VelocityNetworkAuthority current = authority;
        if (current == null) return;
        var player = proxy.getPlayer(change.player()).orElse(null);
        if (player == null) return;
        long generation;
        synchronized (visibilityChanges) {
            generation = connectionGenerations.getOrDefault(change.player(), 0L);
        }
        String currentServer = player.getCurrentServer().map(server -> server.getServerInfo().getName()).orElse(null);
        if (!visibilityChangeValidator.validAtApply(change, queued.connectionGeneration(), generation,
                player.isActive(), currentServer)) {
            if (change.current() == com.github.ucchyocean.lunachat.core.network.PresenceCodec.Visibility.UNKNOWN) return;
            logger.debug("Discarded stale SVSync visibility event: player={}, sequence={}, eventServer={}, currentServer={}",
                    change.player(), change.sequence(), change.server(), currentServer);
            return;
        }
        SVSyncVisibilityIntegration visibility = svsyncVisibility;
        if (visibility != null) visibility.rememberConfirmed(change);
        current.refreshPlayerDirectory(player, currentServer);
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent event) {
        VelocityNetworkAuthority current = authority;
        authority = null;
        ScheduledTask task = networkTask;
        networkTask = null;
        if (task != null) task.cancel();
        if (current != null) current.close();
        VelocityTranslationRuntime translation = translationRuntime;
        translationRuntime = null;
        if (translation != null) translation.close();
        SVSyncVisibilityIntegration visibility = svsyncVisibility;
        svsyncVisibility = null;
        if (visibility != null) visibility.close();
        synchronized (visibilityChanges) {
            visibilityChanges.clear();
            connectionGenerations.clear();
            visibilityDrainScheduled = false;
        }
        VelocityAuthorityCommand.unregister(proxy.getCommandManager());
        proxy.getChannelRegistrar().unregister(CHANNEL);
        PREVIOUS_CHANNELS.forEach(proxy.getChannelRegistrar()::unregister);
    }

    @Override public Optional<LunaChatIntegrationApi> current() {
        VelocityNetworkAuthority current = authority;
        return current == null ? Optional.empty() : Optional.of(current.runtime());
    }

    private Properties loadConfig() throws IOException {
        boolean firstStart = !Files.exists(dataDirectory.resolve("network.properties"));
        Properties config = new VelocityNetworkConfig(dataDirectory).load();
        if (firstStart) logger.warn("Set sharePass in network.properties and use the same integration.sharePass on every Paper server.");
        return config;
    }

    private static byte[] resolveSecret(Properties config) {
        String sharePass = config.getProperty("sharePass", "").trim();
        if (!sharePass.isBlank()) return SharedPassphrase.derive(sharePass);
        byte[] legacy = Base64.getDecoder().decode(config.getProperty("sharedSecret", ""));
        if (legacy.length < 32) {
            throw new IllegalArgumentException("sharePass is required; legacy sharedSecret must decode to at least 32 bytes");
        }
        return legacy;
    }

}
