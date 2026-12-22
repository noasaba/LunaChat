package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.integration.PaperIntegrationService;
import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberBukkit;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import org.bukkit.Bukkit;

import java.util.List;
import java.util.UUID;

/** Lets each player choose default source/target languages or return to the client locale. */
public final class LocaleCommand extends LunaChatSubCommand {
    @Override public String getCommandName() { return "locale"; }
    @Override public String getPermissionNode() { return "lunachat.locale"; }
    @Override public CommandType getCommandType() { return CommandType.USER; }

    @Override
    public void sendUsageMessage(ChannelMember sender, String label) {
        sender.sendMessage("§6/" + label + " locale [<language>|reset]");
        sender.sendMessage("§7例: /" + label + " locale en / /" + label + " locale reset");
    }

    @Override
    public boolean runCommand(ChannelMember sender, String label, String[] args) {
        if (!(sender instanceof ChannelMemberBukkit bukkit) || bukkit.getPlayer() == null) {
            sender.sendMessage("§cこのコマンドはプレイヤーのみ実行できます。");
            return true;
        }
        UUID playerId = bukkit.getPlayer().getUniqueId();
        PaperIntegrationService integration = PaperIntegrationService.current();
        if (integration == null) {
            sender.sendMessage("§cLunaChatの翻訳設定を利用できません。");
            return true;
        }
        if (args.length == 1) {
            String clientLocale = bukkit.getPlayer().getLocale();
            integration.playerTranslationPreferences(playerId).whenComplete((state, failure) ->
                    Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                        if (failure != null || state == null || !"OK".equals(state.status())) {
                            String status = failure != null ? "FETCH_ERROR"
                                    : state == null ? "NO_RESPONSE" : state.status();
                            preferenceFetchFailureMessages(clientLocale, status)
                                    .forEach(sender::sendMessage);
                            return;
                        }
                        LanguageTag selected = LanguageTag.parse(state.preferences().translationLanguage()).orElse(null);
                        if (selected != null) {
                            sender.sendMessage("§7既定の発言/受信翻訳言語: §f" + selected.value() + " §7(個人設定)");
                        } else {
                            sender.sendMessage("§7既定の発言/受信翻訳言語: §fMinecraftクライアント設定 §7("
                                    + clientLocale + ")");
                        }
                        sender.sendMessage("§7許可された英語/日本語は文面から優先判定し、未対応・曖昧・許可外の場合はこの既定値を使います。");
                        sender.sendMessage("§7選択できる言語: §f" + availableLanguages(integration));
                        sender.sendMessage("§7許可された言語以外は自動翻訳されません。");
                        sender.sendMessage("§7設定: §f/" + label
                                + " locale <language> §7| §f/" + label + " locale reset");
                    }));
            return true;
        }
        if (args.length != 2) {
            sendUsageMessage(sender, label);
            return true;
        }
        if (args[1].equalsIgnoreCase("reset") || args[1].equalsIgnoreCase("auto")) {
            integration.resetPlayerTranslationLanguageAsync(playerId).whenComplete((state, failure) ->
                    Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                        if (failure != null || state == null || !"OK".equals(state.status())) {
                            sender.sendMessage("§c翻訳先言語を保存できませんでした。ネットワーク同期を確認してください。");
                            return;
                        }
                        sender.sendMessage("§a既定の発言/受信翻訳言語をMinecraftクライアント設定に戻しました。");
                    }));
            return true;
        }

        LanguageTag language = LanguageTag.parse(args[1]).orElse(null);
        if (language == null) {
            sender.sendMessage("§c言語コードはBCP-47形式で指定してください (例: en, ja, zh-Hans)。");
            return true;
        }
        LanguageTag allowedLanguage = integration.matchTranslationLanguage(language).orElse(null);
        if (allowedLanguage == null) {
            sender.sendMessage("§cその言語は許可されていません。選択可能: §f" + availableLanguages(integration));
            return true;
        }
        integration.updatePlayerTranslationLanguage(playerId, allowedLanguage).whenComplete((state, failure) ->
                Bukkit.getScheduler().runTask(LunaChatBukkit.getInstance(), () -> {
                    if (failure != null || state == null || !"OK".equals(state.status())) {
                        sender.sendMessage("§c翻訳先言語を保存できませんでした。ネットワーク同期を確認してください。");
                        return;
                    }
                    sender.sendMessage("§a翻訳先言語を " + allowedLanguage.value() + " に設定しました。");
                }));
        return true;
    }

    private static String availableLanguages(PaperIntegrationService integration) {
        return integration.translationAllowedLanguages().stream()
                .map(LanguageTag::value)
                .collect(java.util.stream.Collectors.joining(", "));
    }

    static List<String> preferenceFetchFailureMessages(String paperClientLocale, String status) {
        String observedLocale = paperClientLocale == null || paperClientLocale.isBlank()
                ? "不明" : paperClientLocale;
        String fetchStatus = status != null && status.matches("[A-Z0-9_]{1,32}") ? status : "UNKNOWN";
        return List.of(
                "§cVelocityに保存された翻訳言語を取得できませんでした (status=" + fetchStatus
                        + ")。ネットワーク同期を確認してください。",
                "§7このPaperサーバーで観測したMinecraftクライアントlocale: §f" + observedLocale,
                "§8これはPaper側の観測値であり、Velocityのeffective localeや保存済み設定を示すものではありません。");
    }
}
