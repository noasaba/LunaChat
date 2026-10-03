package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.integration.PaperIntegrationService;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberBukkit;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;

import java.io.IOException;
import java.util.UUID;

/** Lets each player override the translation target language or return to client auto-detection. */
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
            LanguageTag selected = integration.playerTranslationLanguage(playerId).orElse(null);
            if (selected != null) {
                sender.sendMessage("§7発言/受信翻訳言語: §f" + selected.value() + " §7(個人設定)");
            } else {
                sender.sendMessage("§7発言/受信翻訳言語: §fMinecraftクライアント設定 §7(" + bukkit.getPlayer().getLocale() + ")");
            }
            return true;
        }
        if (args.length != 2) {
            sendUsageMessage(sender, label);
            return true;
        }
        if (args[1].equalsIgnoreCase("reset") || args[1].equalsIgnoreCase("auto")) {
            try {
                boolean reset = integration.resetPlayerTranslationLanguage(playerId);
                sender.sendMessage(reset
                        ? "§a翻訳先言語をMinecraftクライアント設定に戻しました。"
                        : "§e翻訳先言語はすでにMinecraftクライアント設定です。");
            } catch (IOException failure) {
                sender.sendMessage("§c翻訳先言語を保存できませんでした: " + failure.getMessage());
            }
            return true;
        }

        LanguageTag language = LanguageTag.parse(args[1]).orElse(null);
        if (language == null) {
            sender.sendMessage("§c言語コードはBCP-47形式で指定してください (例: en, ja, zh-Hant)。");
            return true;
        }
        try {
            integration.setPlayerTranslationLanguage(playerId, language);
            sender.sendMessage("§a翻訳先言語を " + language.value() + " に設定しました。");
        } catch (IOException failure) {
            sender.sendMessage("§c翻訳先言語を保存できませんでした: " + failure.getMessage());
        }
        return true;
    }
}
