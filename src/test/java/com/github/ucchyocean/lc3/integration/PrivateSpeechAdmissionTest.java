package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.bukkit.event.LunaChatBukkitPlayerSpeechEvent;
import com.github.ucchyocean.lc3.bridge.McMMOBridge;
import com.github.ucchyocean.lunachat.core.network.PrivateMessageCodec;
import com.gmail.nossr50.chat.author.PlayerAuthor;
import com.gmail.nossr50.chat.message.AdminChatMessage;
import com.gmail.nossr50.chat.message.PartyChatMessage;
import com.gmail.nossr50.datatypes.party.Party;
import com.gmail.nossr50.events.chat.McMMOPartyChatEvent;
import com.gmail.nossr50.events.chat.McMMOAdminChatEvent;
import com.gmail.nossr50.mcmmo.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredListener;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class PrivateSpeechAdmissionTest {
    @Test
    public void privateMessageChecksTheActualPlayerBeforeSendingToVelocity() throws Exception {
        UUID id = UUID.randomUUID();
        Player player = proxy(Player.class, method -> switch (method.getName()) {
            case "getUniqueId" -> id;
            case "getDisplayName" -> "Party display name";
            default -> throw new AssertionError("Unexpected player call: " + method.getName());
        });
        var muted = new AtomicBoolean(true);
        var forwarded = new AtomicInteger();
        var check = new RegisteredListener(new Listener() {}, (listener, event) -> {
            var speech = (LunaChatBukkitPlayerSpeechEvent) event;
            assertSame(player, speech.getPlayer());
            speech.setCancelled(muted.get());
        }, EventPriority.NORMAL, null, true);
        PluginManager manager = (PluginManager) Proxy.newProxyInstance(PluginManager.class.getClassLoader(),
                new Class<?>[]{PluginManager.class}, (proxy, method, args) -> {
                    check.callEvent((LunaChatBukkitPlayerSpeechEvent) args[0]);
                    return null;
                });
        Server server = proxy(Server.class, method -> switch (method.getName()) {
            case "isPrimaryThread" -> true;
            case "getPluginManager" -> manager;
            case "getPlayer" -> player;
            default -> throw new AssertionError("Unexpected server call: " + method.getName());
        });
        var field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        Object original = field.get(null);
        var handlers = LunaChatBukkitPlayerSpeechEvent.getHandlerList();
        field.set(null, server);
        handlers.register(check);
        try {
            Function<Player, CompletableFuture<PrivateMessageCodec.Result>> send = sender -> {
                assertSame(player, sender);
                forwarded.incrementAndGet();
                return CompletableFuture.completedFuture(new PrivateMessageCodec.Result("TEST_SENT", null, "", null));
            };
            assertEquals("MUTED", PaperIntegrationService.requestPrivateFromPlayer(player, "hello", send).join().status());
            assertEquals("NOT_FOUND", PaperIntegrationService.requestPrivateFromPlayer(null, "hello", send).join().status());
            assertEquals(0, forwarded.get());
            var party = new Party("Test party");
            var partyMessage = new PartyChatMessage(null, new PlayerAuthor(player), null,
                    "hello", Component.text("hello"), party);
            var partyEvent = new McMMOPartyChatEvent(null, partyMessage, party, false);
            var bridge = new McMMOBridge();
            bridge.onMcMMOPartyChatEvent(partyEvent);
            assertTrue("mcMMO must receive the cancellation before formatting or delivery", partyEvent.isCancelled());
            var adminMessage = new AdminChatMessage(null, new PlayerAuthor(player), null, "hello", Component.text("hello"));
            var adminEvent = new McMMOAdminChatEvent(null, adminMessage, false);
            bridge.onMcMMOAdminChatEvent(adminEvent);
            assertTrue("mcMMO admin speech is also subject to the mute", adminEvent.isCancelled());
            assertEquals("TEST_SENT", PaperIntegrationService.requestPrivateFromPlayer(player, "", send).join().status());
            muted.set(false);
            assertEquals("TEST_SENT", PaperIntegrationService.requestPrivateFromPlayer(player, "hello", send).join().status());
            assertEquals(2, forwarded.get());
        } finally {
            handlers.unregister(check);
            field.set(null, original);
        }
    }

    private static <T> T proxy(Class<T> type, Function<java.lang.reflect.Method, Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (object, method, args) -> answer.apply(method)));
    }
}
