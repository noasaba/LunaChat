package com.github.ucchyocean.lc3.bukkit;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PaperChatListenerTest {
    @Test
    public void skipsRoutingWhenEarlierPaperModerationCancelsChat() {
        Player sender = player();
        AsyncChatEvent event = chat(sender, Set.of(sender));
        event.setCancelled(true);

        PaperChatListener.dispatch(event, ignored -> fail("Cancelled chat must not reach LunaChat routing"));

        assertTrue(event.isCancelled());
        assertEquals(Component.text("hello"), event.message());
    }

    @Test
    public void paperRoutingRunsAfterSignedVelocityAndAdvancedBanEvenWithEarlyConfiguration() {
        assertEquals(EventPriority.NORMAL, PaperChatListener.dispatchPriority(EventPriority.LOWEST));
        assertEquals(EventPriority.NORMAL, PaperChatListener.dispatchPriority(EventPriority.LOW));
        assertEquals(EventPriority.HIGH, PaperChatListener.dispatchPriority(EventPriority.HIGH));
        assertEquals(EventPriority.HIGHEST, PaperChatListener.dispatchPriority(EventPriority.HIGHEST));
    }

    @Test
    public void nativeDeliveryKeepsLunaChatBodyFormatAndRecipientChanges() {
        Player sender = player();
        Player ignored = player();
        Audience console = Audience.empty();
        AsyncChatEvent event = chat(sender, Set.of(sender, ignored, console));
        event.message(Component.text("modified by an earlier listener"));

        PaperChatListener.dispatch(event, chat -> {
            assertEquals("modified by an earlier listener", chat.getMessage());
            chat.getRecipients().remove(ignored);
            chat.setMessage("allowed");
            chat.setFormat("[%1$s] %2$s");
        });

        assertEquals(Set.of(sender, console), event.viewers());
        assertEquals(Component.text("allowed"), event.message());
        Component rendered = event.renderer().render(sender, Component.text("Player"), event.message(), sender);
        assertEquals("[Player] allowed", PlainTextComponentSerializer.plainText().serialize(rendered));
    }

    @Test
    public void customChannelDeliverySuppressesPaperBroadcast() {
        Player sender = player();
        AsyncChatEvent event = chat(sender, Set.of(sender));

        PaperChatListener.dispatch(event, chat -> chat.setCancelled(true));

        assertTrue(event.isCancelled());
    }

    private static AsyncChatEvent chat(Player sender, Set<Audience> viewers) {
        Component hello = Component.text("hello");
        return new AsyncChatEvent(true, sender, new LinkedHashSet<>(viewers),
                ChatRenderer.defaultRenderer(), hello, hello, null);
    }

    private static Player player() {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "TestPlayer";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
