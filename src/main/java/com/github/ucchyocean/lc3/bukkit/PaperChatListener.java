package com.github.ucchyocean.lc3.bukkit;

import com.github.ucchyocean.lc3.LunaChatBukkit;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.PluginManager;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/** Runs LunaChat routing after Paper's early chat moderation listeners. */
final class PaperChatListener {
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();

    private PaperChatListener() {}

    static void register(PluginManager manager, LunaChatBukkit plugin, BukkitEventListener listener) {
        for (EventPriority priority : BukkitEventListener.CHAT_PRIORITIES) {
            if (priority == EventPriority.LOWEST || priority == EventPriority.LOW) continue;
            manager.registerEvent(AsyncChatEvent.class, listener, priority, (ignored, event) -> {
                if (dispatchPriority(BukkitEventListener.configuredChatPriority()) == priority) {
                    dispatch((AsyncChatEvent) event, listener::processChatEvent);
                }
            }, plugin, true);
        }
    }

    static EventPriority dispatchPriority(EventPriority configured) {
        // SignedVelocity handles the proxy decision at LOWEST and AdvancedBan Neo at LOW.
        return switch (configured) {
            case LOWEST, LOW -> EventPriority.NORMAL;
            default -> configured;
        };
    }

    static void dispatch(AsyncChatEvent event, Consumer<AsyncPlayerChatEvent> route) {
        if (event.isCancelled()) return;

        String incoming = LEGACY.serialize(event.message());
        Set<Player> recipients = new LinkedHashSet<>();
        for (Audience viewer : event.viewers()) {
            if (viewer instanceof Player player) recipients.add(player);
        }
        // Adapt the data for the shared router without firing a second Bukkit event.
        AsyncPlayerChatEvent chat = new AsyncPlayerChatEvent(
                event.isAsynchronous(), event.getPlayer(), incoming, recipients);
        String defaultFormat = chat.getFormat();
        route.accept(chat);

        if (chat.isCancelled()) {
            event.setCancelled(true);
            return;
        }
        event.viewers().removeIf(viewer -> viewer instanceof Player player && !recipients.contains(player));
        if (!chat.getMessage().equals(incoming)) {
            event.message(LEGACY.deserialize(chat.getMessage()));
        }
        String format = chat.getFormat();
        if (!format.equals(defaultFormat)) {
            event.renderer(ChatRenderer.viewerUnaware((player, displayName, message) ->
                    render(format, displayName, message)));
        }
    }

    private static Component render(String format, Component displayName, Component message) {
        return LEGACY.deserialize(String.format(Locale.ROOT, format,
                LEGACY.serialize(displayName), LEGACY.serialize(message)));
    }
}
