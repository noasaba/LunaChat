package com.github.ucchyocean.lc3.bukkit.event;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired before a local player can publish speech through LunaChat.
 * Cancel this event to deny delivery before routing, translation or logging.
 */
public final class LunaChatBukkitPlayerSpeechEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Player player;
    private boolean cancelled;

    private LunaChatBukkitPlayerSpeechEvent(Player player) {
        super(!Bukkit.isPrimaryThread());
        this.player = player;
    }

    public static boolean isDenied(Player player) {
        if (player == null || HANDLERS.getRegisteredListeners().length == 0) {
            return false;
        }
        LunaChatBukkitPlayerSpeechEvent event = new LunaChatBukkitPlayerSpeechEvent(player);
        Bukkit.getPluginManager().callEvent(event);
        return event.isCancelled();
    }

    public Player getPlayer() {
        return player;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
