/*
 * @author     ucchy
 * @license    LGPLv3
 * @copyright  Copyright ucchy 2020
 */
package com.github.ucchyocean.lc3.util;

import java.io.File;

import com.github.ucchyocean.lc3.LunaChatStandalone;
import com.github.ucchyocean.lc3.Messages;
import com.github.ucchyocean.lc3.channel.Channel;
import com.github.ucchyocean.lc3.channel.StandaloneChannel;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberDummy;

import junit.framework.TestCase;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;

/**
 *
 * @author ucchy
 */
public class ClickableFormatTest extends TestCase {

    private static final String DATA_FOLDER = "target" + File.separator + "LunaChatTest";
    private static final String MESSAGES_FOLDER = "target" + File.separator + "classes";

    public void testChannelChatKeyword() {

        File dataFolder = new File(DATA_FOLDER);
        System.out.println("dataFolder : " + dataFolder.getAbsolutePath());
        if ( !dataFolder.exists() ) {
            dataFolder.mkdirs();
        }

        LunaChatStandalone lunachat = new LunaChatStandalone(dataFolder);
        lunachat.onEnable();

        Messages.initialize(new File(MESSAGES_FOLDER), null, "ja");

        //String format = "&f[%color%ch&f]%prefix%displayname%suffix&a:&f %msg";
        String format = "&7[%color%ch&7]%prefix%username: &f%msg";
        String jpFormat = "%japanize&7 $%msg";

        ChannelMember member = new ChannelMemberDummy();
        Channel channel = new StandaloneChannel("r");
        channel.setColorCode(ChatColor.AQUA.toString());

        ClickableFormat f = ClickableFormat.makeFormat(format, member, channel, true);
        f.replace("%msg", jpFormat);

        System.out.println("pre = " + f.toString() + ", legacy text = " + f.toLegacyText());

        BaseComponent[] comps = f.makeTextComponent();

        System.out.println("post : comps len = " + comps.length + ", legacy text = " + makeLegacyText(comps));
        for ( BaseComponent comp : comps ) {
            System.out.println(comp.toString());
        }

//        assertTrue(f.toLegacyText().equals(makeLegacyText(comps)));
    }

    public void testEventChatKeyword() {

        String format = "&f%prefix%displayname%suffix&a:&f %msg";
        ChannelMember member = new ChannelMemberDummy();

        Messages.initialize(new File(MESSAGES_FOLDER), null, "ja");

        ClickableFormat f = ClickableFormat.makeFormat(format, member);

        System.out.println("pre = " + f.toString() + ", legacy text = " + f.toLegacyText());

        BaseComponent[] comps = f.makeTextComponent();

        System.out.println("post : comps len = " + comps.length + ", legacy text = " + makeLegacyText(comps));
        for ( BaseComponent comp : comps ) {
            System.out.println(comp.toString());
        }

//        assertTrue(f.toLegacyText().equals(makeLegacyText(comps)));
    }

    public void testHttpAndHttpsUrlsAreClickableWithoutTrailingPunctuation() {
        ClickableFormat f = ClickableFormat.makeChannelClickableMessage(
                "See https://example.com/path?q=1, then http://example.org/test.", "global");
        BaseComponent[] comps = f.makeTextComponent();

        assertEquals("See https://example.com/path?q=1, then http://example.org/test.",
                Utility.stripColorCode(makeLegacyText(comps)));
        assertTrue(hasOpenUrl(comps, "https://example.com/path?q=1"));
        assertTrue(hasOpenUrl(comps, "http://example.org/test"));
    }

    public void testColorCodeLookingUrlParametersRemainClickableAndColorCodesStillWorkOutsideUrls() {
        String url = "https://example.invalid/image.png?x=1&amp;b=2&c=3";
        String rawMessage = "&aBefore " + url + " &cAfter";
        String colorizedMessage = Utility.replaceColorCodeOutsideUrls(rawMessage);

        assertEquals("\u00A7aBefore " + url + " \u00A7cAfter", colorizedMessage);

        ClickableFormat format = ClickableFormat.makeChannelClickableMessage(colorizedMessage, "global");
        BaseComponent[] components = format.makeTextComponent();

        assertEquals("Before " + url + " After", makePlainText(components));
        assertTrue(hasOpenUrlWithText(components, url));
    }

    public void testGrayOriginalKeepsEveryUrlClickableWithExactTarget() {
        String url = "https://example.org/?x=1&a=2&b=3#abc";
        String message = "こちら " + url + "\u00A77(Visit " + url + ")\u00A7r";
        ClickableFormat format = ClickableFormat.makeFormat("%msg", null);
        format.replace("%msg", message);

        BaseComponent[] components = format.makeTextComponent();

        assertEquals("こちら " + url + "(Visit " + url + ")", makePlainText(components));
        int clickableUrlCount = 0;
        for (BaseComponent component : components) {
            ClickEvent click = component.getClickEvent();
            if (click != null && click.getAction() == ClickEvent.Action.OPEN_URL) {
                assertEquals("formatting codes and adjacent source text must not enter a URL target",
                        url, click.getValue());
                clickableUrlCount++;
            }
        }
        assertEquals("translated and original URLs should each have exactly one link", 2, clickableUrlCount);
    }

    public void testBalancedParenthesesStayInsideUrlButSentencePunctuationDoesNot() {
        String url = "https://example.org/path_(group)";
        ClickableFormat format = ClickableFormat.makeChannelClickableMessage(
                "See " + url + ", and " + url + ").", "global");
        BaseComponent[] components = format.makeTextComponent();

        assertEquals("See " + url + ", and " + url + ").", makePlainText(components));
        int exactLinkCount = 0;
        for (BaseComponent component : components) {
            ClickEvent click = component.getClickEvent();
            if (click != null && click.getAction() == ClickEvent.Action.OPEN_URL) {
                assertEquals(url, click.getValue());
                exactLinkCount++;
            }
        }
        assertEquals("both balanced URL occurrences should link without surrounding punctuation", 2, exactLinkCount);
    }

    public void testSingleTrailingCharacterIsNotDropped() {
        ClickableFormat f = ClickableFormat.makeChannelClickableMessage("x", "global");
        assertEquals("x", Utility.stripColorCode(makeLegacyText(f.makeTextComponent())));
    }

    public void testChannelClickUsesPaperAliasNotVelocityAuthorityCommand() {
        ClickableFormat f = ClickableFormat.makeChannelClickableMessage("%channel%", "global");
        BaseComponent[] comps = f.makeTextComponent();
        assertTrue(hasRunCommand(comps, "/lc join global"));
        assertFalse(hasRunCommand(comps, "/lunachat join global"));
    }

    private static boolean hasOpenUrl(BaseComponent[] components, String url) {
        for (BaseComponent component : components) {
            ClickEvent click = component.getClickEvent();
            if (click != null && click.getAction() == ClickEvent.Action.OPEN_URL
                    && url.equals(click.getValue())) return true;
        }
        return false;
    }

    private static boolean hasOpenUrlWithText(BaseComponent[] components, String url) {
        for (BaseComponent component : components) {
            ClickEvent click = component.getClickEvent();
            if (click != null && click.getAction() == ClickEvent.Action.OPEN_URL
                    && url.equals(click.getValue()) && url.equals(component.toPlainText())) return true;
        }
        return false;
    }

    private static boolean hasRunCommand(BaseComponent[] components, String command) {
        for (BaseComponent component : components) {
            ClickEvent click = component.getClickEvent();
            if (click != null && click.getAction() == ClickEvent.Action.RUN_COMMAND
                    && command.equals(click.getValue())) return true;
        }
        return false;
    }

    private static String makeLegacyText(BaseComponent[] comps) {
        StringBuilder builder = new StringBuilder();
        for ( BaseComponent comp : comps ) {
            builder.append(comp.toLegacyText());
        }
        return builder.toString();
    }

    private static String makePlainText(BaseComponent[] comps) {
        StringBuilder builder = new StringBuilder();
        for ( BaseComponent comp : comps ) {
            builder.append(comp.toPlainText());
        }
        return builder.toString();
    }
}
