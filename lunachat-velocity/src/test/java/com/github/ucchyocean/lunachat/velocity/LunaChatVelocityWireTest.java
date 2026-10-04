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
    void currentChannelIsWire11AndWire10IsExplicitlyRejected() {
        assertEquals("lunachat:network_v11", LunaChatVelocity.CHANNEL.getId());
        var plugin = new LunaChatVelocity(null, LoggerFactory.getLogger(getClass()), null);
        ChannelMessageSource source = (ChannelMessageSource) java.lang.reflect.Proxy.newProxyInstance(
                ChannelMessageSource.class.getClassLoader(), new Class<?>[]{ChannelMessageSource.class},
                (proxy, method, args) -> null);
        ChannelMessageSink target = (ChannelMessageSink) java.lang.reflect.Proxy.newProxyInstance(
                ChannelMessageSink.class.getClassLoader(), new Class<?>[]{ChannelMessageSink.class},
                (proxy, method, args) -> null);
        var oldWire = new PluginMessageEvent(source, target,
                MinecraftChannelIdentifier.create("lunachat", "network_v10"), new byte[0]);

        plugin.onPluginMessage(oldWire);

        assertEquals(PluginMessageEvent.ForwardResult.handled(), oldWire.getResult());
    }
}
