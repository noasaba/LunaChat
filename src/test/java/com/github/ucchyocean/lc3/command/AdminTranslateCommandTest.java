package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.member.ChannelMemberDummy;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AdminTranslateCommandTest {
    @Test
    public void translationAdminTabCompletionOffersStatusAndAllOn() {
        ChannelMemberDummy permittedSender = new ChannelMemberDummy();

        assertEquals(List.of("all", "status"), AdminIgnoreCommand.tabComplete(permittedSender,
                new String[] { "admin", "translate", "" }));
        assertEquals(List.of("status"), AdminIgnoreCommand.tabComplete(permittedSender,
                new String[] { "admin", "translate", "s" }));
    }

    @Test
    public void adminRouterRecognizesTranslationStatusCommand() {
        RecordingMember sender = new RecordingMember();

        assertTrue(AdminIgnoreCommand.run(sender, "lc", new String[] { "admin", "translate", "status" }));
        assertEquals(1, sender.messages.size());
        assertEquals("§cLunaChatの翻訳設定を利用できません。", sender.messages.get(0));
    }

    private static final class RecordingMember extends ChannelMemberDummy {
        private final List<String> messages = new ArrayList<>();

        @Override
        public void sendMessage(String message) {
            messages.add(message);
        }
    }
}
