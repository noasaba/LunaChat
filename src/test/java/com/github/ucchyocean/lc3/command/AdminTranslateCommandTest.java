package com.github.ucchyocean.lc3.command;

import com.github.ucchyocean.lc3.member.ChannelMemberDummy;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class AdminTranslateCommandTest {
    @Test
    public void translationAdminTabCompletionOffersStatusAndAllOn() {
        ChannelMemberDummy permittedSender = new ChannelMemberDummy();

        assertEquals(List.of("all", "status"), AdminIgnoreCommand.tabComplete(permittedSender,
                new String[] { "admin", "translate", "" }));
        assertEquals(List.of("status"), AdminIgnoreCommand.tabComplete(permittedSender,
                new String[] { "admin", "translate", "s" }));
    }
}
