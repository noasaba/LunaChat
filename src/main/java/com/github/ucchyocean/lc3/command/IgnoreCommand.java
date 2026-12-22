package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.LunaChat;
import com.github.ucchyocean.lc3.integration.PaperIntegrationService;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberBukkit;
import com.github.ucchyocean.lc3.util.PlayerVisibility;
import com.github.ucchyocean.lunachat.core.network.PlayerPreferencesCodec;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.UUID;

/** Per-player ignore settings. Ignored players remain able to chat normally. */
public final class IgnoreCommand extends LunaChatSubCommand {
    private final boolean ignoring;

    public IgnoreCommand(boolean ignoring) { this.ignoring = ignoring; }

    @Override public String getCommandName() { return ignoring ? "ignore" : "unignore"; }
    @Override public String getPermissionNode() { return "lunachat.ignore"; }
    @Override public CommandType getCommandType() { return CommandType.USER; }

    @Override
    public void sendUsageMessage(ChannelMember sender, String label) {
        sender.sendMessage("§6/" + label + " " + getCommandName() + " <player>");
        if (ignoring) sender.sendMessage("§6/" + label + " ignore list");
    }

    @Override
    public boolean runCommand(ChannelMember sender, String label, String[] args) {
        if (!(sender instanceof ChannelMemberBukkit bukkit) || bukkit.getPlayer() == null) {
            sender.sendMessage("§cこのコマンドはプレイヤーのみ実行できます。");
            return true;
        }
        PaperIntegrationService integration = PaperIntegrationService.current();
        if (integration == null) {
            sender.sendMessage("§cLunaChatのプレイヤー設定を利用できません。");
            return true;
        }
        UUID owner = bukkit.getPlayer().getUniqueId();
        if (ignoring && args.length == 2 && args[1].equalsIgnoreCase("list")) {
            integration.playerIgnorePreferences(owner).whenComplete((state, failure) ->
                    Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                        if (failure != null || state == null || !"OK".equals(state.status())) {
                            sender.sendMessage("§c設定を取得できませんでした。ネットワーク接続を確認してください。");
                            return;
                        }
                        if (state.preferences().ignoredPlayers().isEmpty()) {
                            sender.sendMessage("§7非表示にしているプレイヤーはいません。");
                            return;
                        }
                        sender.sendMessage("§6非表示にしているプレイヤー:");
                        for (UUID playerId : state.preferences().ignoredPlayers()) {
                            String name = LunaChat.getUUIDCacheData().get(playerId.toString());
                            OfflinePlayer player = name == null ? Bukkit.getOfflinePlayer(playerId) : null;
                            if (name == null) name = player.getName();
                            sender.sendMessage("§7- " + (name == null ? playerId : name));
                        }
                    }));
            return true;
        }
        if (args.length != 2) {
            sendUsageMessage(sender, label);
            return true;
        }
        UUID target = integration.playerIdForName(args[1]);
        if (target == null) {
            sender.sendMessage("§cそのプレイヤーは見つかりません: " + args[1]);
            return true;
        }
        ChannelMember targetMember = ChannelMember.getChannelMember(args[1]);
        if (targetMember != null && targetMember.isOnline() && !PlayerVisibility.isVisibleTo(sender, targetMember)) {
            sender.sendMessage("§cそのプレイヤーは見つかりません: " + args[1]);
            return true;
        }
        if (owner.equals(target)) {
            sender.sendMessage("§c自分自身は対象にできません。");
            return true;
        }
        boolean already = integration.playerIgnoredPlayers(owner).contains(target);
        if (!integration.usesNetworkAuthority() && already == ignoring) {
            sender.sendMessage(ignoring ? "§eそのプレイヤーはすでに非表示です。" : "§eそのプレイヤーは非表示になっていません。");
            return true;
        }
        if (!ignoring) {
            integration.playerIgnorePreferences(owner).whenComplete((state, failure) ->
                    Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                        if (failure != null || state == null || !"OK".equals(state.status())) {
                            sender.sendMessage("§c設定を確認できませんでした。ネットワーク接続を確認してください。");
                            return;
                        }
                        if (state.preferences().adminIgnoredPlayers().contains(target)) {
                            sender.sendMessage("§cこのプレイヤーは管理者によって非表示に設定されています。通常のunignoreでは解除できません。");
                            return;
                        }
                        updatePreference(integration, sender, owner, target, false, args[1]);
                    }));
        } else {
            updatePreference(integration, sender, owner, target, true, args[1]);
        }
        return true;
    }

    private static void updatePreference(PaperIntegrationService integration, ChannelMember sender,
            UUID owner, UUID target, boolean ignoring, String targetName) {
        integration.updatePlayerIgnore(owner, target, ignoring).whenComplete((state, failure) ->
                Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                    if (failure != null || state == null || !"OK".equals(state.status())) {
                        sender.sendMessage("§c設定を保存できませんでした。ネットワーク接続を確認して再試行してください。");
                        return;
                    }
                    sender.sendMessage(ignoring
                            ? "§a" + targetName + " のチャットをあなたに表示しないようにしました。"
                            : "§a" + targetName + " のチャットを再び表示します。");
                }));
    }
}
