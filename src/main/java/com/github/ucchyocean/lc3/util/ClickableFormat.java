/*
 * @author     ucchy
 * @license    LGPLv3
 * @copyright  Copyright ucchy 2020
 */
package com.github.ucchyocean.lc3.util;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

import com.github.ucchyocean.lc3.LunaChat;
import com.github.ucchyocean.lc3.LunaChatAPI;
import com.github.ucchyocean.lc3.Messages;
import com.github.ucchyocean.lc3.channel.Channel;
import com.github.ucchyocean.lc3.member.ChannelMember;

import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;

/**
 * チャットのフォーマットを作成するユーティリティクラス
 * @author ucchy
 */
public class ClickableFormat {

    // Velocity owns /lunachat for authority administration. The Paper-only
    // alias avoids the proxy consuming player channel-switch clicks.
    private static final String JOIN_COMMAND_TEMPLATE = "/lc join %s";
    private static final String TELL_COMMAND_TEMPLATE = "/tell %s ";

    private static final String PLACEHOLDER_RUN_COMMAND =
            "＜type=RUN_COMMAND text=\"%s\" hover=\"%s\" command=\"%s\"＞";
    private static final String PLACEHOLDER_SUGGEST_COMMAND =
            "＜type=SUGGEST_COMMAND text=\"%s\" hover=\"%s\" command=\"%s\"＞";
    private static final String PLACEHOLDER_PATTERN =
            "＜type=(SUGGEST_COMMAND|RUN_COMMAND) text=\"([^\"]*)\" hover=\"([^\"]*)\" command=\"([^\"]*)\"＞";
    private static final Pattern URL_PATTERN = Utility.URL_PATTERN;
    private static final String URL_TRAILING_PUNCTUATION = ".,!?;:";
    private record UrlToken(String marker, String url) {}

    private KeywordReplacer message;

    private ClickableFormat(KeywordReplacer message) {
        this.message = message;
    }

    /**
     * チャットフォーマット内のキーワードを置き換えする
     * @param format チャットフォーマット
     * @param member 発言者
     * @return 置き換え結果
     */
    public static ClickableFormat makeFormat(String format, @Nullable ChannelMember member) {
        return makeFormat(format, member, null, true);
    }

    /**
     * チャットフォーマット内のキーワードを置き換えする
     * @param format チャットフォーマット
     * @param member 発言者
     * @param channel チャンネル
     * @param withPlayerLink プレイヤー名の箇所にクリック可能なプレースホルダーを挿入するか
     * @return 置き換え結果
     */
    public static ClickableFormat makeFormat(String format,
            @Nullable ChannelMember member, @Nullable Channel channel, boolean withPlayerLink) {

        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy/MM/dd");
        SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss");

        KeywordReplacer msg = new KeywordReplacer(format);

        //msg.replace("%msg", message);

        if ( channel != null ) {

            LunaChatAPI api = LunaChat.getAPI();

            // テンプレートのキーワードを、まず最初に置き換える
            for ( int i=0; i<=9; i++ ) {
                String key = "%" + i;
                if ( msg.contains(key) ) {
                    if ( api.getTemplate("" + i) != null ) {
                        msg.replace(key, api.getTemplate("" + i));
                        break;
                    }
                }
            }

            // チャンネル関連のキーワード置き換え
            msg.replace("%ch", String.format(
                    PLACEHOLDER_RUN_COMMAND,
                    channel.getName(),
                    Messages.hoverChannelName(channel.getName()),
                    String.format(JOIN_COMMAND_TEMPLATE, channel.getName())));
            msg.replace("%color", channel.getColorCode());
            if ( channel.getPrivateMessageTo() != null ) {
                msg.replace("%to", String.format(
                        PLACEHOLDER_SUGGEST_COMMAND,
                        channel.getPrivateMessageTo().getDisplayName(),
                        Messages.hoverPlayerName(channel.getPrivateMessageTo().getName()),
                        String.format(TELL_COMMAND_TEMPLATE, channel.getPrivateMessageTo().getName())));
                msg.replace("%recieverserver", channel.getPrivateMessageTo().getServerName());
            }
        }

        if ( msg.contains("%date") ) {
            msg.replace("%date", dateFormat.format(new Date()));
        }
        if ( msg.contains("%time") ) {
            msg.replace("%time", timeFormat.format(new Date()));
        }

        if ( member != null ) {

            // ChannelMember関連のキーワード置き換え
            if ( withPlayerLink ) {
                String playerPMPlaceHolder = String.format(
                        PLACEHOLDER_SUGGEST_COMMAND,
                        member.getDisplayName(),
                        Messages.hoverPlayerName(member.getName()),
                        String.format(TELL_COMMAND_TEMPLATE, member.getName()));
                msg.replace("%displayname", playerPMPlaceHolder);
                msg.replace("%username", playerPMPlaceHolder);
                msg.replace("%player", String.format(
                        PLACEHOLDER_SUGGEST_COMMAND,
                        member.getName(),
                        Messages.hoverPlayerName(member.getName()),
                        String.format(TELL_COMMAND_TEMPLATE, member.getName())));
            } else {
                msg.replace("%displayname", member.getDisplayName());
                msg.replace("%username", member.getDisplayName());
                msg.replace("%player", member.getName());
            }

            if ( msg.contains("%prefix") || msg.contains("%suffix") ) {
                msg.replace("%prefix", member.getPrefix());
                msg.replace("%suffix", member.getSuffix());
            }

            msg.replace("%world", member.getWorldName());
            msg.replace("%server", member.getServerName());
        }

        return new ClickableFormat(msg);
    }

    /**
     * チャンネルチャットのメッセージ用のフォーマットを置き換えする
     * @param format フォーマット
     * @param channelName チャンネル名
     * @return 置き換え結果
     */
    public static ClickableFormat makeChannelClickableMessage(String format, String channelName) {

        KeywordReplacer msg = new KeywordReplacer(format);
        String stripped = Utility.stripColorCode(channelName);
        msg.replace("%channel%", String.format(
                PLACEHOLDER_RUN_COMMAND,
                channelName,
                Messages.hoverChannelName(stripped),
                String.format(JOIN_COMMAND_TEMPLATE, stripped)));

        return new ClickableFormat(msg);
    }

    /**
     * チャットフォーマット内のキーワードをBukkitの通常チャットイベント用に置き換えする
     * @param format 置き換え元のチャットフォーマット
     * @param member 発言者
     * @return 置き換え結果
     */
    public static String replaceForNormalChatFormat(String format, ChannelMember member) {
        format = format.replace("%displayName", "%1$s");
        format = format.replace("%username", "%1$s");
        format = format.replace("%msg", "%2$s");
        return makeFormat(format, member, null, false).toLegacyText();
    }

    public BaseComponent[] makeTextComponent() {

        message.translateColorCode();

        List<BaseComponent> components = new ArrayList<>();
        Matcher matcher = Pattern.compile(PLACEHOLDER_PATTERN).matcher(message.getStringBuilder());
        int lastIndex = 0;

        while ( matcher.find() ) {

            // マッチする箇所までの文字列を取得する
            if ( lastIndex < matcher.start() ) {
                addLegacyTextWithClickableUrls(components, message.substring(lastIndex, matcher.start()));
            }

            // マッチした箇所の文字列を解析して追加する
            String type = matcher.group(1);
            String text = matcher.group(2);
            String hover = matcher.group(3);
            String command = matcher.group(4);
            TextComponent tc = new TextComponent(TextComponent.fromLegacyText(text));
            if ( !hover.isEmpty() ) {
                @SuppressWarnings("deprecation")
                HoverEvent event = new HoverEvent(
                        HoverEvent.Action.SHOW_TEXT, new ComponentBuilder(hover).create());
                // bungeecord-chat v1.16-R0.3 style.
//                HoverEvent event = new HoverEvent(
//                        HoverEvent.Action.SHOW_TEXT, new Text(hover));
                tc.setHoverEvent(event);
            }
            if ( type.equals("RUN_COMMAND") ) {
                tc.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command));
            } else { // type.equals("SUGGEST_COMMAND")
                tc.setClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, command));
            }

            // componentsの最後の要素のカラーコードを、TextComponentにも反映させる。 see issue #202
            if ( components.size() > 0 ) {
                BaseComponent last = components.get(components.size() - 1);
                tc.setColor(last.getColor());
            }

            components.add(tc);

            lastIndex = matcher.end();
        }

        if ( lastIndex < message.length() ) {
            // 残りの部分の文字列を取得する
            addLegacyTextWithClickableUrls(components, message.substring(lastIndex));
        }

        BaseComponent[] result = new BaseComponent[components.size()];
        components.toArray(result);
        return result;
    }

    private static void addLegacyTextWithClickableUrls(List<BaseComponent> output, String legacyText) {
        List<UrlToken> urls = new ArrayList<>();
        String parseText = replaceUrlsWithTokens(legacyText, urls);
        for (BaseComponent component : TextComponent.fromLegacyText(parseText)) {
            if (!(component instanceof TextComponent)) {
                output.add(component);
                continue;
            }
            appendTextWithUrlTokens(output, (TextComponent) component, urls);
        }
    }

    /** Prevents Bungee's broader legacy URL matcher from consuming formatting codes or punctuation. */
    private static String replaceUrlsWithTokens(String legacyText, List<UrlToken> urls) {
        Matcher matcher = URL_PATTERN.matcher(legacyText);
        String markerPrefix = "\uE000LUNACHAT_URL_";
        while (legacyText.contains(markerPrefix)) markerPrefix += "\uE000";
        StringBuilder protectedText = new StringBuilder(legacyText.length());
        int last = 0;
        while (matcher.find()) {
            String matched = matcher.group();
            int urlLength = trimUrlLength(matched);
            if (urlLength == 0) continue;

            protectedText.append(legacyText, last, matcher.start());
            String url = matched.substring(0, urlLength);
            String marker = markerPrefix + urls.size() + "\uE001";
            urls.add(new UrlToken(marker, url));
            protectedText.append(marker).append(matched.substring(urlLength));
            last = matcher.end();
        }
        return protectedText.append(legacyText, last, legacyText.length()).toString();
    }

    private static int trimUrlLength(String matched) {
        int urlLength = matched.length();
        while (urlLength > 0) {
            char last = matched.charAt(urlLength - 1);
            if (URL_TRAILING_PUNCTUATION.indexOf(last) >= 0) {
                urlLength--;
                continue;
            }
            if ((last == ')' && hasUnmatchedClosingDelimiter(matched, urlLength, '(', ')'))
                    || (last == ']' && hasUnmatchedClosingDelimiter(matched, urlLength, '[', ']'))
                    || (last == '}' && hasUnmatchedClosingDelimiter(matched, urlLength, '{', '}'))) {
                urlLength--;
                continue;
            }
            break;
        }
        return urlLength;
    }

    private static boolean hasUnmatchedClosingDelimiter(String text, int end, char opening, char closing) {
        int depth = 0;
        for (int i = 0; i < end; i++) {
            char current = text.charAt(i);
            if (current == opening) depth++;
            else if (current == closing) depth--;
        }
        return depth < 0;
    }

    private static void appendTextWithUrlTokens(List<BaseComponent> output, TextComponent source,
            List<UrlToken> urls) {
        String text = source.getText();
        int last = 0;
        while (last < text.length()) {
            UrlToken next = null;
            int nextStart = Integer.MAX_VALUE;
            for (UrlToken candidate : urls) {
                int found = text.indexOf(candidate.marker(), last);
                if (found >= 0 && found < nextStart) {
                    next = candidate;
                    nextStart = found;
                }
            }
            if (next == null) break;
            if (last < nextStart) output.add(copyWithText(source, text.substring(last, nextStart)));
            TextComponent link = copyWithText(source, next.url());
            link.setClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, next.url()));
            output.add(link);
            last = nextStart + next.marker().length();
        }
        if (last < text.length()) output.add(copyWithText(source, text.substring(last)));
        else if (last == 0) output.add(source);
    }

    private static TextComponent copyWithText(TextComponent source, String text) {
        TextComponent copy = new TextComponent(source);
        copy.setText(text);
        return copy;
    }

    public String toLegacyText() {

        StringBuilder msg = new StringBuilder(message.toString());
        Matcher matcher = Pattern.compile(PLACEHOLDER_PATTERN).matcher(msg);

        while ( matcher.find(0) ) {
            String text = matcher.group(2);
            msg.replace(matcher.start(), matcher.end(), text);
        }

        return msg.toString();
    }

    @Override
    public String toString() {
        return message.toString();
    }

    public void replace(String keyword, String value) {
        message.replace(keyword, value);
    }
}
