/*
 * @author     ucchy
 * @license    LGPLv3
 * @copyright  Copyright ucchy 2020
 */
package com.github.ucchyocean.lc3.command;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.logging.Level;

import com.github.ucchyocean.lc3.LunaChat;
import com.github.ucchyocean.lc3.LunaChatAPI;
import com.github.ucchyocean.lc3.Messages;
import com.github.ucchyocean.lc3.bukkit.event.LunaChatBukkitPlayerSpeechEvent;
import com.github.ucchyocean.lc3.channel.Channel;
import com.github.ucchyocean.lc3.channel.ChannelManager;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.util.PlayerNameValidator;
import com.github.ucchyocean.lc3.util.PlayerVisibility;
import com.github.ucchyocean.lc3.util.ClickableFormat;
import com.github.ucchyocean.lc3.member.ChannelMemberBukkit;
import com.github.ucchyocean.lc3.member.ChannelMemberOther;
import com.github.ucchyocean.lunachat.core.network.PrivateMessageCodec;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.SourceLanguageOverride;

import net.md_5.bungee.api.chat.BaseComponent;

/**
 * 1:1チャット送信コマンド
 * @author ucchy
 */
public class LunaChatMessageCommand {

    record PreparedPrivateMessage(String body, String explicitSourceLanguage) {
        String sourceLanguageOr(String fallbackSourceLanguage) {
            return SourceLanguageOverride.preferExplicitSource(explicitSourceLanguage, fallbackSourceLanguage);
        }
    }

    PreparedPrivateMessage preparePrivateMessage(String message) {
        return preparePrivateMessage(message, List.of(
                LanguageTag.of("en"), LanguageTag.of("ja"), LanguageTag.of("ko"),
                LanguageTag.of("zh-Hans"), LanguageTag.of("zh-Hant")));
    }

    PreparedPrivateMessage preparePrivateMessage(String message, Collection<LanguageTag> allowedLanguages) {
        String body = message == null ? "" : message.trim();
        return SourceLanguageOverride.parse(body, allowedLanguages)
                .map(parsed -> new PreparedPrivateMessage(parsed.text(), parsed.sourceLanguage().value()))
                .orElseGet(() -> new PreparedPrivateMessage(body, ""));
    }

    /**
     * コマンドを実行したときに呼び出されるメソッド
     * @param sender 実行者
     * @param label 実行されたコマンドのラベル
     * @param args 実行されたコマンドの引数
     * @return 実行したかどうか（falseを返した場合、サーバーがUsageを表示する）
     */
    public boolean execute(ChannelMember sender, String label, String[] args) {

        // senderからChannelMemberを作成する
        ChannelMember inviter = ChannelMember.getChannelMember(sender);

        // 引数が無ければ、usageを表示して終了する
        if (args.length == 0) {
            printUsage(sender, label);
            return true;
        }

        // 実行引数から1:1チャットの相手を取得する
        String invitedName = "";
        StringBuilder message = new StringBuilder();
        if (args.length >= 1) {
            invitedName = args[0];
            if ( args.length >= 2 ) {
                for ( int i=1; i<args.length; i++ ) {
                    message.append(args[i] + " ");
                }
            }
        } else {
            sender.sendMessage(Messages.errmsgCommand());
            printUsage(sender, label);
            return true;
        }

        // メッセージを送信する
        sendTellMessage(inviter, invitedName, message.toString().trim());
        return true;
    }

    /**
     * Tellコマンドの実行処理を行う
     * @param inviter
     * @param invitedName
     * @param message
     */
    protected void sendTellMessage(ChannelMember inviter, String invitedName, String message) {
        if (inviter == null) return;
        try {
            sendTellMessageInternal(inviter, invitedName, message);
        } catch (RuntimeException failure) {
            LunaChat.getPlugin().log(Level.WARNING,
                    "LunaChat /tell failed at personal-channel delivery: target=" + invitedName
                            + " error=" + failure);
            inviter.sendMessage("LunaChat could not send the private message (personal channel delivery failed).");
        }
    }

    private void sendTellMessageInternal(ChannelMember inviter, String invitedName, String message) {
        PreparedPrivateMessage prepared = preparePrivateMessage(message,
                LunaChat.getConfig().getTranslationAllowedLanguages());
        String body = prepared.body();

        if ("network_edge".equals(LunaChat.getConfig().getIntegrationRole()) && inviter instanceof ChannelMemberBukkit bukkit
                && bukkit.getPlayer() != null) {
            if (!body.isEmpty() && LunaChatBukkitPlayerSpeechEvent.isDenied(bukkit.getPlayer())) {
                return;
            }
            com.github.ucchyocean.lc3.LunaChatBukkit paper = (com.github.ucchyocean.lc3.LunaChatBukkit)LunaChat.getPlugin();
            String sourceLanguage = prepared.sourceLanguageOr(
                    paper.getIntegrationService().playerLanguage(bukkit.getPlayer()));
            sourceLanguage = com.github.ucchyocean.lc3.integration.SourceLanguageSelection.resolve(
                    prepared.explicitSourceLanguage(), body, sourceLanguage,
                    LunaChat.getConfig().getTranslationAllowedLanguages());
            paper.getIntegrationService().requestPrivate(bukkit.getPlayer().getUniqueId(),
                    inviter.getName(), invitedName, body, sourceLanguage).whenComplete((result, error) ->
                org.bukkit.Bukkit.getScheduler().runTask(paper, () -> {
                    paper.getLogger().fine("PM request completed: status=" + (error == null && result != null ? result.status() : "ERROR"));
                    if (error != null || result == null) {
                        inviter.sendMessage("LunaChat private message authority is unavailable.");
                        return;
                    }
                    if ("READY".equals(result.status())) {
                        if (result.target() == null || result.targetName() == null || result.targetName().isBlank()) {
                            inviter.sendMessage("LunaChat private message authority returned an invalid conversation target.");
                            return;
                        }
                        DataMaps.rememberPrivateReplyTarget(bukkit.getPlayer().getUniqueId(), result.target(), result.targetName());
                        return;
                    }
                    if (!"DELIVERED".equals(result.status())) {
                        sendNetworkTellFailure(inviter, invitedName, result.status());
                        return;
                    }
                    inviter.sendMessage(makeNetworkTellEcho(
                            inviter.getName(), result.targetName(), body));
                    DataMaps.rememberPrivate(bukkit.getPlayer().getUniqueId(), inviter.getName(), result.target(), result.targetName());
                }));
            return;
        }

        // 招待相手が存在するかどうかを確認する
        ChannelMember invited = PlayerNameValidator.isValidUuidReference(invitedName)
                ? null : ChannelMember.getChannelMember(invitedName);
        if ( invited == null || !invited.isOnline()
                || !PlayerVisibility.isVisibleTo(inviter, invited) ) {
            inviter.sendMessage(Messages.errmsgNotfoundPlayer(invitedName));
            return;
        }

        // 招待相手が自分自身でないか確認する
        if (inviter.getName().equals(invited.getName())) {
            inviter.sendMessage(Messages.errmsgCannotSendPMSelf());
            return;
        }

        // チャンネルが存在するかどうかをチェックする
        LunaChatAPI api = LunaChat.getAPI();
        String cname = inviter.getName() + ">" + invited.getName();
        Channel channel = api.getChannel(cname);
        if ( channel == null ) {
            // チャンネルを作成して、送信者、受信者をメンバーにする
            channel = api instanceof ChannelManager
                    ? ((ChannelManager) api).createPersonalChannel(cname, inviter)
                    : api.createChannel(cname, inviter);
            if (channel == null) {
                inviter.sendMessage("個人チャット用チャンネルを作成できないため、メッセージを送信できません。");
                return;
            }
            channel.setVisible(false);
            channel.addMember(inviter);
            channel.addMember(invited);
            channel.setPrivateMessageTo(invited);
        }

        if (!channel.getMembers().contains(inviter) || !channel.getMembers().contains(invited)) {
            inviter.sendMessage("LunaChat could not send the private message (personal channel membership was not applied).");
            return;
        }

        // メッセージがあるなら送信する
        if (!body.isEmpty()) {
            Channel targetChannel = channel;
            Runnable send = () -> targetChannel.chat(inviter, body);
            if (!prepared.explicitSourceLanguage().isBlank()) {
                com.github.ucchyocean.lc3.integration.PaperIntegrationService integration =
                        com.github.ucchyocean.lc3.integration.PaperIntegrationService.current();
                if (integration != null) {
                    integration.withSourceLocale(prepared.explicitSourceLanguage(), send);
                } else {
                    send.run();
                }
            } else {
                send.run();
            }
        }

        // 送信履歴を残す
        DataMaps.privateMessageMap.put(
                invited.getName(), inviter.getName());
        DataMaps.privateMessageMap.put(
                inviter.getName(), invited.getName());

        return;
    }

    static void sendNetworkTellFailure(ChannelMember sender, String targetName, String status) {
        switch (status) {
            case "NOT_FOUND" -> sender.sendMessage(Messages.errmsgNotfoundPlayer(targetName));
            case "SELF" -> sender.sendMessage(Messages.errmsgCannotSendPMSelf());
            case "TIMEOUT" -> sender.sendMessage("LunaChat private message delivery timed out; please try again.");
            case "BACKEND_UNAVAILABLE" -> sender.sendMessage("LunaChat could not reach the player's server; please try again.");
            case "RENDER_FAILED" -> sender.sendMessage("LunaChat could not render the private message on the player's server.");
            default -> sender.sendMessage("LunaChat private message authority returned an unknown result.");
        }
    }

    static BaseComponent[] makeNetworkTellEcho(String senderName, String targetName, String body) {
        ClickableFormat echo = ClickableFormat.makeFormat(
                "[" + senderName + " -> %player] %msg", new ChannelMemberOther(targetName));
        echo.replace("%msg", body);
        return echo.makeTextComponent();
    }

    /**
     * コマンドの使い方を senderに送る
     * @param sender
     * @param label
     */
    private void printUsage(ChannelMember sender, String label) {
        sender.sendMessage(Messages.usageMessage(label));
    }

    /**
     * TABキー補完が実行されたときに呼び出されるメソッド
     * @param sender TABキー補完の実行者
     * @param label 実行されたコマンドのラベル
     * @param args 実行されたコマンドの引数
     * @return 補完候補
     */
    public List<String> onTabComplete(ChannelMember sender, String label, String[] args) {
        if ( args.length == 1 ) {
            // プレイヤー名で補完する
            String arg = args[0].toLowerCase();
            return getListPlayerNames(sender, arg);

        }
        return new ArrayList<>();
    }

    /**
     * 送信者以外のオンラインプレイヤーのうち、プレイヤー名が指定された文字列と前方一致するものをリストにして返す
     * @param pre 検索キー
     * @return プレイヤー名リスト
     */
    private List<String> getListPlayerNames(ChannelMember sender, String pre) {
        String prefix = pre.toLowerCase(java.util.Locale.ROOT);
        List<String> candidates;
        if ("network_edge".equals(LunaChat.getConfig().getIntegrationRole())) {
            com.github.ucchyocean.lc3.integration.PaperIntegrationService integration =
                    com.github.ucchyocean.lc3.integration.PaperIntegrationService.current();
            candidates = integration == null
                    ? java.util.List.of() : integration.visibleNetworkPlayerNames(sender, prefix);
        } else {
            candidates = PlayerVisibility.getVisibleOnlinePlayerNames(sender);
        }
        return filterPlayerNameCandidates(sender.getName(), prefix, candidates);
    }

    static List<String> filterPlayerNameCandidates(String senderName, String prefix, List<String> candidates) {
        String needle = prefix == null ? "" : prefix.toLowerCase(java.util.Locale.ROOT);
        return candidates.stream()
                .filter(name -> name != null && (senderName == null || !name.equalsIgnoreCase(senderName)))
                .filter(name -> name.toLowerCase(java.util.Locale.ROOT).startsWith(needle))
                .toList();
    }
}
