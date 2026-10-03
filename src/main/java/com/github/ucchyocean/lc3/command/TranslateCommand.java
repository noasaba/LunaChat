package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.integration.PaperIntegrationService;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberBukkit;

import java.io.IOException;
import java.util.UUID;

/** Persistent per-player switch for receiving automatic translations. */
public final class TranslateCommand extends LunaChatSubCommand {
    @Override public String getCommandName() { return "translate"; }
    @Override public String getPermissionNode() { return "lunachat.translate"; }
    @Override public CommandType getCommandType() { return CommandType.USER; }

    @Override
    public void sendUsageMessage(ChannelMember sender, String label) {
        sender.sendMessage("§6/" + label + " translate <on|off|status>");
    }

    @Override
    public boolean runCommand(ChannelMember sender, String label, String[] args) {
        if (!(sender instanceof ChannelMemberBukkit bukkit) || bukkit.getPlayer() == null) {
            sender.sendMessage("§cこのコマンドはプレイヤーのみ実行できます。");
            return true;
        }
        PaperIntegrationService integration = PaperIntegrationService.current();
        if (integration == null) {
            sender.sendMessage("§cLunaChatの翻訳設定を利用できません。");
            return true;
        }
        UUID playerId = bukkit.getPlayer().getUniqueId();
        if (args.length != 2) {
            sendUsageMessage(sender, label);
            return true;
        }
        String action = args[1].toLowerCase(java.util.Locale.ROOT);
        if (action.equals("status")) {
            sender.sendMessage("§7受信翻訳: "
                    + (integration.isPlayerTranslationEnabled(playerId) ? "§aON" : "§cOFF"));
            return true;
        }
        if (!action.equals("on") && !action.equals("off")) {
            sendUsageMessage(sender, label);
            return true;
        }
        boolean enabled = action.equals("on");
        try {
            integration.setPlayerTranslationEnabled(playerId, enabled);
            sender.sendMessage(enabled ? "§a受信翻訳をONにしました。" : "§e受信翻訳をOFFにしました。");
        } catch (IOException failure) {
            sender.sendMessage("§c翻訳設定を保存できませんでした: " + failure.getMessage());
        }
        return true;
    }
}
