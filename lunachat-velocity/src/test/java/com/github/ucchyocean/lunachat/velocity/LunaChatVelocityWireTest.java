package com.github.ucchyocean.lunachat.velocity;

import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.messages.ChannelMessageSink;
import com.velocitypowered.api.proxy.messages.ChannelMessageSource;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LunaChatVelocityWireTest {
    @Test
    void currentChannelIsWire18AndOlderWiresAreExplicitlyRejected() {
        assertEquals("lunachat:network_v18", LunaChatVelocity.CHANNEL.getId());
        var plugin = new LunaChatVelocity(null, LoggerFactory.getLogger(getClass()), null);
        ChannelMessageSource source = (ChannelMessageSource) java.lang.reflect.Proxy.newProxyInstance(
                ChannelMessageSource.class.getClassLoader(), new Class<?>[]{ChannelMessageSource.class},
                (proxy, method, args) -> null);
        ChannelMessageSink target = (ChannelMessageSink) java.lang.reflect.Proxy.newProxyInstance(
                ChannelMessageSink.class.getClassLoader(), new Class<?>[]{ChannelMessageSink.class},
                (proxy, method, args) -> null);
        for (int oldVersion : new int[]{10, 11, 12, 13, 14, 15, 16}) {
            var oldWire = new PluginMessageEvent(source, target,
                    MinecraftChannelIdentifier.create("lunachat", "network_v" + oldVersion), new byte[0]);
            plugin.onPluginMessage(oldWire);
            assertEquals(PluginMessageEvent.ForwardResult.handled(), oldWire.getResult());
        }
    }
}
