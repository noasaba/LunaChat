package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.integration.PaperIntegrationService;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.network.TranslationPhraseCodec;

import java.util.List;

/** In-game administration of exact translation phrase mappings. */
public final class TranslationCommand extends LunaChatSubCommand {
    @Override public String getCommandName() { return "translation"; }
    @Override public String getPermissionNode() { return "lunachat-admin.translation"; }
    @Override public CommandType getCommandType() { return CommandType.ADMIN; }

    @Override
    public void sendUsageMessage(ChannelMember sender, String label) {
        sendUsage(sender, label);
    }

    private static void sendUsage(ChannelMember sender, String label) {
        sender.sendMessage("§6/" + label + " translation phrase add <source> <target> <text...> -- <translation...>");
        sender.sendMessage("§6/" + label + " translation phrase remove <source> <target> <text...>");
        sender.sendMessage("§6/" + label + " translation phrase list [source] [target] [offset]");
        sender.sendMessage("§6/" + label + " translation phrase import");
    }

    @Override
    public boolean runCommand(ChannelMember sender, String label, String[] args) {
        if (args.length < 3 || !args[1].equalsIgnoreCase("phrase")) {
            sendUsageMessage(sender, label);
            return true;
        }
        PaperIntegrationService integration = PaperIntegrationService.current();
        if (integration == null) {
            sender.sendMessage("§cLunaChat translation phrase storage is unavailable.");
            return true;
        }

        try {
            switch (args[2].toLowerCase(java.util.Locale.ROOT)) {
                case "add" -> add(sender, label, args, integration);
                case "remove" -> remove(sender, label, args, integration);
                case "list", "view" -> list(sender, args, integration);
                case "import" -> importLocal(sender, integration);
                default -> sendUsageMessage(sender, label);
            }
        } catch (IllegalArgumentException failure) {
            sender.sendMessage("§c定型訳を保存できませんでした: " + failure.getMessage());
        }
        return true;
    }

    private static void importLocal(ChannelMember sender, PaperIntegrationService integration) {
        integration.importLocalTranslationPhrases().whenComplete((count, failure) -> {
            if (failure != null) sender.sendMessage("§c定型訳のインポートを完了できませんでした: "
                    + failure.getClass().getSimpleName());
            else sender.sendMessage("§aこのPaperのtranslation-phrases.ymlから " + count + " 件を共有保存先へ登録しました。");
        });
    }

    private static void add(ChannelMember sender, String label, String[] args,
            PaperIntegrationService integration) {
        if (args.length < 8) {
            sendUsage(sender, label);
            return;
        }
        LanguageTag source = language(args[3]);
        LanguageTag target = language(args[4]);
        int delimiter = delimiter(args, 5);
        if (delimiter < 6 || delimiter == args.length - 1) {
            sendUsage(sender, label);
            return;
        }
        String text = join(args, 5, delimiter);
        String translation = join(args, delimiter + 1, args.length);
        var request = TranslationPhraseCodec.Request.add(new TranslationPhraseBook.Entry(source, text, target, translation));
        integration.translationPhraseRequest(request).whenComplete((state, failure) -> {
            if (failure != null || state == null || !"OK".equals(state.status())) {
                sender.sendMessage("§c定型訳を保存できませんでした: "
                        + (failure == null ? state == null ? "UNAVAILABLE" : state.status() : failure.getClass().getSimpleName()));
            } else sender.sendMessage("§a定型訳を登録しました: " + source + " → " + target + " / " + text);
        });
    }

    private static void remove(ChannelMember sender, String label, String[] args,
            PaperIntegrationService integration) {
        if (args.length < 6) {
            sendUsage(sender, label);
            return;
        }
        LanguageTag source = language(args[3]);
        LanguageTag target = language(args[4]);
        String text = join(args, 5, args.length);
        integration.translationPhraseRequest(TranslationPhraseCodec.Request.remove(source, target, text))
                .whenComplete((state, failure) -> {
                    if (failure != null || state == null || "UNAVAILABLE".equals(state.status())) {
                        sender.sendMessage("§c定型訳の保存先が利用できません。");
                    } else if ("NOT_FOUND".equals(state.status())) {
                        sender.sendMessage("§e一致する定型訳がありません。");
                    } else if (!"OK".equals(state.status())) {
                        sender.sendMessage("§c定型訳を削除できませんでした: " + state.status());
                    } else sender.sendMessage("§a定型訳を削除しました: " + source + " → " + target + " / " + text);
                });
    }

    private static void list(ChannelMember sender, String[] args, PaperIntegrationService integration) {
        LanguageTag source = args.length >= 4 && !args[3].equals("-") ? language(args[3]) : null;
        LanguageTag target = args.length >= 5 && !args[4].equals("-") ? language(args[4]) : null;
        int offset = args.length >= 6 ? Integer.parseInt(args[5]) : 0;
        if (offset < 0 || offset > TranslationPhraseCodec.MAX_ENTRIES) throw new IllegalArgumentException("offsetが範囲外です。");
        integration.translationPhraseRequest(TranslationPhraseCodec.Request.list(offset)).whenComplete((state, failure) -> {
            if (failure != null || state == null || !"OK".equals(state.status())) {
                sender.sendMessage("§c定型訳の保存先が利用できません。");
                return;
            }
            int shown = 0;
            for (TranslationPhraseBook.Entry entry : state.entries()) {
                if (source != null && !source.equals(entry.source())) continue;
                if (target != null && !target.equals(entry.target())) continue;
                sender.sendMessage("§7" + entry.source() + " → " + entry.target() + " | "
                        + entry.text() + " → " + entry.translation());
                shown++;
            }
            if (shown == 0) sender.sendMessage("§eこのページに登録済みの定型訳はありません。");
            if (offset + TranslationPhraseCodec.PAGE_SIZE < state.total()) sender.sendMessage(
                    "§7続き: /lc translation phrase list "
                            + (source == null ? "-" : source.value()) + " "
                            + (target == null ? "-" : target.value()) + " "
                            + (offset + TranslationPhraseCodec.PAGE_SIZE));
        });
    }

    private static LanguageTag language(String value) {
        return LanguageTag.parse(value).orElseThrow(() -> new IllegalArgumentException(
                "言語コードはBCP-47形式で指定してください (例: en, ja, zh-Hant)。"));
    }

    private static int delimiter(String[] args, int start) {
        for (int index = start; index < args.length; index++) {
            if (args[index].equals("--")) return index;
        }
        return -1;
    }

    private static String join(String[] args, int start, int end) {
        return String.join(" ", java.util.Arrays.copyOfRange(args, start, end));
    }
}
