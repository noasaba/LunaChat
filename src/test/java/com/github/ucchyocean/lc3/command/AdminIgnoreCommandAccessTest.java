package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.member.ChannelMemberDummy;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AdminIgnoreCommandAccessTest {
    @Test public void adminIgnoreRejectsSendersWithoutItsDedicatedPermission() throws Exception {
        RecordingMember sender = new RecordingMember();

        assertTrue(AdminIgnoreCommand.run(sender, "lunachat",
                new String[] { "admin", "ignore", "player1", "player2" }));

        assertEquals(List.of("§cこの操作には権限 " + AdminIgnoreCommand.PERMISSION_NODE + " が必要です。"),
                sender.messages);
    }

    @Test public void adminIgnorePermissionIsOperatorOnlyByDefault() throws Exception {
        String metadata;
        try (var stream = AdminIgnoreCommandAccessTest.class.getResourceAsStream("/plugin.yml")) {
            metadata = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }

        String expectedHeader = "  " + AdminIgnoreCommand.PERMISSION_NODE + ":";
        StringBuilder block = new StringBuilder();
        boolean found = false;
        for (String line : metadata.lines().toList()) {
            if (!found) {
                if (line.equals(expectedHeader)) {
                    found = true;
                    block.append(line).append('\n');
                }
                continue;
            }
            if (line.startsWith("  ") && line.length() > 2 && !Character.isWhitespace(line.charAt(2))) break;
            block.append(line).append('\n');
        }
        assertTrue("admin ignore permission must be explicitly declared", found);
        assertTrue("admin ignore must default to OP", block.toString().contains("default: op"));
    }

    private static final class RecordingMember extends ChannelMemberDummy {
        private final List<String> messages = new ArrayList<>();

        @Override public boolean hasPermission(String node) { return false; }
        @Override public void sendMessage(String message) { messages.add(message); }
    }
}
