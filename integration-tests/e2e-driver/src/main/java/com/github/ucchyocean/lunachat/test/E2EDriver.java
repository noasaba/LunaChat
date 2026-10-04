package com.github.ucchyocean.lunachat.test;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Test-only driver that makes real-player calls without bypassing LunaChat's Bukkit paths. */
public final class E2EDriver extends JavaPlugin {
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("lunachat.e2e")) {
            sender.sendMessage("E2E_DENIED");
            return true;
        }
        if (args.length < 3) {
            sender.sendMessage("Usage: /lce2e as|chat <online-player> <command-or-message>");
            return true;
        }
        Player player = Bukkit.getPlayerExact(args[1]);
        if (player == null) {
            sender.sendMessage("E2E_PLAYER_NOT_ONLINE " + args[1]);
            return true;
        }
        String input = String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length));
        try {
            if (args[0].equalsIgnoreCase("as")) {
                boolean handled = Bukkit.dispatchCommand(player, input);
                sender.sendMessage("E2E_DISPATCH_OK " + player.getName() + " " + handled);
            } else if (args[0].equalsIgnoreCase("chat")) {
                player.chat(input);
                sender.sendMessage("E2E_CHAT_OK " + player.getName());
            } else {
                sender.sendMessage("Usage: /lce2e as|chat <online-player> <command-or-message>");
            }
        } catch (RuntimeException failure) {
            sender.sendMessage("E2E_DRIVER_ERROR " + failure.getClass().getSimpleName());
        }
        return true;
    }
}
