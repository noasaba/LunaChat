package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.integration.PaperIntegrationService;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberBukkit;
import org.bukkit.Bukkit;

import java.util.UUID;

/** Admin-only network-wide translation controls. */
final class AdminTranslateCommand {
    static final String PERMISSION_NODE = "lunachat-admin.translation";

    private AdminTranslateCommand() {}

    static boolean run(ChannelMember sender, String label, String[] args) {
        if (args.length < 2 || !args[0].equalsIgnoreCase("admin")
                || !args[1].equalsIgnoreCase("translate")) return false;
        if (!sender.hasPermission(PERMISSION_NODE)) {
            sender.sendMessage("§cこの操作には権限 " + PERMISSION_NODE + " が必要です。");
            return true;
        }
        if (args.length == 3 && args[2].equalsIgnoreCase("status")) {
            PaperIntegrationService integration = PaperIntegrationService.current();
            if (integration == null) {
                sender.sendMessage("§cLunaChatの翻訳設定を利用できません。");
                return true;
            }
            sender.sendMessage(integration.translationProviderStatus());
            return true;
        }
        if (args.length != 4 || !args[2].equalsIgnoreCase("all")
                || !args[3].equalsIgnoreCase("on")) {
            sendUsage(sender, label);
            return true;
        }
        if (!(sender instanceof ChannelMemberBukkit bukkit) || bukkit.getPlayer() == null) {
            sender.sendMessage("§cこのコマンドはPaperサーバー上のプレイヤーのみ実行できます。");
            return true;
        }
        PaperIntegrationService integration = PaperIntegrationService.current();
        if (integration == null) {
            sender.sendMessage("§cLunaChatのネットワーク翻訳設定を利用できません。");
            return true;
        }
        UUID actor = bukkit.getPlayer().getUniqueId();
        integration.enableAllPlayerTranslations(actor).whenComplete((state, failure) ->
                Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                    if (failure == null && state != null && "PARTIAL".equals(state.status())) {
                        sender.sendMessage("§e設定はVelocityに保存しましたが、一部Paperで反映を確認できませんでした。"
                                + "対象者の再接続後に最新設定が読み込まれます。");
                        return;
                    }
                    if (failure != null || state == null || !"OK".equals(state.status())) {
                        String status = state == null ? "UNAVAILABLE" : state.status();
                        sender.sendMessage("§c全プレイヤーの翻訳設定を有効化できませんでした（" + status
                                + "）。Velocityとの接続・同期状態を確認してください。");
                        return;
                    }
                    sender.sendMessage("§a全バックエンドの保存済み設定とオンラインプレイヤーで翻訳を有効にしました。");
                }));
        return true;
    }

    static void sendUsage(ChannelMember sender, String label) {
        sender.sendMessage("§6/" + label + " admin translate status");
        sender.sendMessage("§6/" + label + " admin translate all on");
    }
}
