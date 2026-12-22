package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.integration.PaperIntegrationService;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.util.PlayerVisibility;
import org.bukkit.Bukkit;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Admin-only management of another player's persistent chat-ignore list. */
public final class AdminIgnoreCommand extends LunaChatSubCommand {
    public static final String PERMISSION_NODE = "lunachat-admin.ignore";

    @Override public String getCommandName() { return "admin"; }
    @Override public String getPermissionNode() { return PERMISSION_NODE; }
    @Override public CommandType getCommandType() { return CommandType.ADMIN; }

    @Override
    public void sendUsageMessage(ChannelMember sender, String label) {
        sendUsage(sender, label);
    }

    @Override
    public boolean runCommand(ChannelMember sender, String label, String[] args) {
        return run(sender, label, args);
    }

    /**
     * Executes a full LunaChat argument array, e.g. {@code admin ignore Alice Bob}.
     * Returns false only when the arguments are not part of this command.
     */
    public static boolean run(ChannelMember sender, String label, String[] args) {
        if (args.length == 0 || !args[0].equalsIgnoreCase("admin")) return false;
        if (args.length >= 2 && args[1].equalsIgnoreCase("translate")) {
            return AdminTranslateCommand.run(sender, label, args);
        }
        if (args.length < 2 || !(args[1].equalsIgnoreCase("ignore")
                || args[1].equalsIgnoreCase("unignore"))) {
            sendUsage(sender, label);
            return true;
        }
        if (!sender.hasPermission(PERMISSION_NODE)) {
            sender.sendMessage("§cこの操作には権限 " + PERMISSION_NODE + " が必要です。");
            return true;
        }
        boolean ignoring = args[1].equalsIgnoreCase("ignore");
        if (args.length != 4) {
            sendUsage(sender, label);
            return true;
        }

        PaperIntegrationService integration = PaperIntegrationService.current();
        if (integration == null) {
            sender.sendMessage("§cLunaChatのプレイヤー設定を利用できません。");
            return true;
        }
        UUID owner = integration.playerIdForName(args[2]);
        if (owner == null) {
            sender.sendMessage("§c対象プレイヤーが見つかりません: " + args[2]);
            return true;
        }
        UUID target = integration.playerIdForName(args[3]);
        if (target == null) {
            sender.sendMessage("§c対象プレイヤーが見つかりません: " + args[3]);
            return true;
        }
        if (owner.equals(target)) {
            sender.sendMessage("§c同じプレイヤーを指定することはできません。");
            return true;
        }

        integration.updateAdminPlayerIgnore(owner, target, ignoring).whenComplete((state, failure) ->
                Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                    if (failure != null || state == null) {
                        sender.sendMessage("§c設定を保存できませんでした。ネットワーク接続を確認して再試行してください。");
                        return;
                    }
                    if (!"OK".equals(state.status())) {
                        if ("REJECTED".equals(state.status())) {
                            sender.sendMessage("§c" + args[2] + " はこのPaperサーバーに接続していないため変更できません。");
                        } else if ("PARTIAL".equals(state.status())) {
                            sender.sendMessage("§e設定はVelocityに保存しましたが、オンライン側への反映を確認できませんでした。"
                                    + "対象者の再接続後に最新設定が読み込まれます。");
                        } else {
                            sender.sendMessage("§c設定を保存できませんでした（" + state.status()
                                    + "）。Velocityとの接続・同期状態を確認して再試行してください。");
                        }
                        return;
                    }
                    if (ignoring) {
                        sender.sendMessage("§a" + args[2] + " の管理者設定により " + args[3] + " のチャットを非表示にしました。");
                    } else if (state.preferences().ignoredPlayers().contains(target)) {
                        sender.sendMessage("§a管理者設定を解除しました。ただし " + args[2]
                                + " 自身のignore設定が残っているため、まだチャットは非表示です。");
                    } else {
                        sender.sendMessage("§a管理者設定を解除し、" + args[2] + " に " + args[3] + " のチャットを表示します。");
                    }
                }));
        return true;
    }

    /** Returns online-player suggestions for the admin subcommand's current arguments. */
    public static List<String> tabComplete(ChannelMember sender, String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return (sender.hasPermission(PERMISSION_NODE)
                    || sender.hasPermission(AdminTranslateCommand.PERMISSION_NODE))
                    && "admin".startsWith(prefix) ? List.of("admin") : List.of();
        }
        if (args.length < 2 || args.length > 4 || !args[0].equalsIgnoreCase("admin")) {
            return List.of();
        }
        if (args.length == 2) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();
            if (sender.hasPermission(PERMISSION_NODE)) {
                for (String value : List.of("ignore", "unignore")) {
                    if (value.startsWith(prefix)) matches.add(value);
                }
            }
            if (sender.hasPermission(AdminTranslateCommand.PERMISSION_NODE)
                    && "translate".startsWith(prefix)) matches.add("translate");
            return matches;
        }
        if (args[1].equalsIgnoreCase("translate")) {
            if (!sender.hasPermission(AdminTranslateCommand.PERMISSION_NODE)) return List.of();
            if (args.length == 3) {
                String prefix = args[2].toLowerCase(Locale.ROOT);
                return List.of("all", "status").stream().filter(value -> value.startsWith(prefix)).toList();
            }
            return args[2].equalsIgnoreCase("all")
                    && "on".startsWith(args[3].toLowerCase(Locale.ROOT)) ? List.of("on") : List.of();
        }
        if (!sender.hasPermission(PERMISSION_NODE)) return List.of();
        if (!args[1].equalsIgnoreCase("ignore") && !args[1].equalsIgnoreCase("unignore")) {
            return List.of();
        }
        String prefix = args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String name : PlayerVisibility.getVisibleOnlinePlayerNames(sender)) {
            if (name.toLowerCase(Locale.ROOT).startsWith(prefix)
                    && (args.length != 4 || !name.equalsIgnoreCase(args[2]))) matches.add(name);
        }
        return matches;
    }

    private static void sendUsage(ChannelMember sender, String label) {
        sender.sendMessage("§6/" + label + " admin ignore <player1> <player2>");
        sender.sendMessage("§6/" + label + " admin unignore <player1> <player2>");
        sender.sendMessage("§7player1の無視設定を変更します。player2本人の発言は妨げません。");
        if (sender.hasPermission(AdminTranslateCommand.PERMISSION_NODE)) {
            AdminTranslateCommand.sendUsage(sender, label);
        }
    }
}
