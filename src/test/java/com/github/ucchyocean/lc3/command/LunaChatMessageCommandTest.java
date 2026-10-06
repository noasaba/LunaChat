package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.Messages;
import com.github.ucchyocean.lc3.member.ChannelMemberDummy;
import com.github.ucchyocean.lc3.util.Utility;
import net.md_5.bungee.api.chat.BaseComponent;
import net.md_5.bungee.api.chat.ClickEvent;
import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class LunaChatMessageCommandTest {
    @Test
    public void privateMessageOverrideStripsPrefixAndKeepsExplicitSource() {
        LunaChatMessageCommand.PreparedPrivateMessage prepared =
                new LunaChatMessageCommand().preparePrivateMessage("!en test message");

        assertEquals("test message", prepared.body());
        assertEquals("en", prepared.explicitSourceLanguage());
        assertEquals("en", prepared.sourceLanguageOr("ja"));
    }

    @Test
    public void replyCommandUsesSharedPrivateMessageOverrideParser() {
        LunaChatReplyCommand reply = new LunaChatReplyCommand();
        LunaChatMessageCommand.PreparedPrivateMessage prepared =
                reply.preparePrivateMessage("!en reply body");

        assertEquals("reply body", prepared.body());
        assertEquals("en", prepared.explicitSourceLanguage());
    }

    @Test
    public void privateMessageWithoutOverrideKeepsBodyAndUsesDefaultSource() {
        LunaChatMessageCommand.PreparedPrivateMessage prepared =
                new LunaChatMessageCommand().preparePrivateMessage(" hello there ");

        assertEquals("hello there", prepared.body());
        assertTrue(prepared.explicitSourceLanguage().isEmpty());
        assertEquals("ja", prepared.sourceLanguageOr("ja"));
    }

    @Test
    public void unsupportedPrivateMessagePrefixIsPreserved() {
        LunaChatMessageCommand.PreparedPrivateMessage prepared =
                new LunaChatMessageCommand().preparePrivateMessage("!fr bonjour");

        assertEquals("!fr bonjour", prepared.body());
        assertTrue(prepared.explicitSourceLanguage().isEmpty());
    }

    @Test
    public void backendOutageIsNotReportedAsMissingPlayer() {
        RecordingMember sender = new RecordingMember();

        LunaChatMessageCommand.sendNetworkTellFailure(sender, "target", "BACKEND_UNAVAILABLE");

        assertEquals(List.of("LunaChat could not reach the player's server; please try again."), sender.messages);
    }

    @Test
    public void networkTellEchoMakesTargetClickable() {
        Messages.initialize(new File("target/classes"), null, "ja");

        BaseComponent[] echo = LunaChatMessageCommand.makeNetworkTellEcho(
                "sender", "target", "hello");

        assertEquals("[sender -> target] hello", Utility.stripColorCode(legacyText(echo)));
        assertTrue(hasSuggestedCommand(echo, "/tell target "));
    }

    @Test
    public void tellCandidatesExcludeSenderCaseInsensitively() {
        assertEquals(List.of("LunaE2EB"), LunaChatMessageCommand.filterPlayerNameCandidates(
                "lunae2ea", "LunaE2E", List.of("LunaE2EA", "LunaE2EB", "Other")));
    }

    @Test
    public void tellCandidatesUseLocaleIndependentPrefixMatching() {
        assertEquals(List.of("Invitee"), LunaChatMessageCommand.filterPlayerNameCandidates(
                "Sender", "inv", List.of("Invitee", "Other")));
    }

    @Test
    public void openingRemoteTellOnlySetsCallersReplyTarget() {
        UUID sender = UUID.randomUUID();
        UUID target = UUID.randomUUID();

        DataMaps.rememberPrivateReplyTarget(sender, target, "RemotePlayer");

        assertEquals(target, DataMaps.privateReplyMap.get(sender));
        assertEquals("RemotePlayer", DataMaps.privateReplyNames.get(sender));
        assertTrue("opening /tell without a body must not make it look like the target received a message",
                DataMaps.privateReplyMap.get(target) == null);
    }

    @Test
    public void logoutClearsSessionReplyStateForBothParticipants() {
        UUID sender = UUID.randomUUID();
        UUID target = UUID.randomUUID();

        DataMaps.rememberPrivate(sender, "Sender", target, "Target");
        DataMaps.clearPrivateReply(target);

        assertTrue(DataMaps.privateReplyMap.get(sender) == null);
        assertTrue(DataMaps.privateReplyNames.get(sender) == null);
        assertTrue(DataMaps.privateReplyMap.get(target) == null);
        assertTrue(DataMaps.privateReplyNames.get(target) == null);
    }

    private static boolean hasSuggestedCommand(BaseComponent[] components, String command) {
        for (BaseComponent component : components) {
            ClickEvent click = component.getClickEvent();
            if (click != null && click.getAction() == ClickEvent.Action.SUGGEST_COMMAND
                    && command.equals(click.getValue())) return true;
        }
        return false;
    }

    private static String legacyText(BaseComponent[] components) {
        StringBuilder result = new StringBuilder();
        for (BaseComponent component : components) result.append(component.toLegacyText());
        return result.toString();
    }

    private static final class RecordingMember extends ChannelMemberDummy {
        private final List<String> messages = new ArrayList<>();

        @Override
        public void sendMessage(String message) {
            messages.add(message);
        }
    }
}
