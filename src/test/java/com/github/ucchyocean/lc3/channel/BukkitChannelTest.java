package com.github.ucchyocean.lc3.channel;

import com.github.ucchyocean.lc3.util.ClickableFormat;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class BukkitChannelTest {

    @Test
    public void consoleFormatContainsBodyWhenTranslationDispatchHandledDelivery() {
        ClickableFormat format = ClickableFormat.makeFormat("[global] %msg", null);

        assertEquals("[global] hello", BukkitChannel.formatConsoleMessage(format, "hello"));
    }

    @Test
    public void consoleFormatWithoutTemplateFallsBackToBody() {
        assertEquals("hello", BukkitChannel.formatConsoleMessage(null, "hello"));
    }
}
