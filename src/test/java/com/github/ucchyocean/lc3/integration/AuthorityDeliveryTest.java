package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.*;
import com.github.ucchyocean.lc3.bukkit.BukkitEventSender;
import com.github.ucchyocean.lc3.channel.ChannelManager;
import com.github.ucchyocean.lunachat.api.*;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import com.github.ucchyocean.lunachat.core.network.AuthoritySnapshotCodec.*;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.junit.Test;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import net.md_5.bungee.api.chat.BaseComponent;
import static org.junit.Assert.*;

/** Executes the public publish API through real BukkitChannel and both event adapters. */
public class AuthorityDeliveryTest {
    @Test public void externalDeliveryFollowsLocalPlayerAcrossReplicasWithoutBroadcast() throws Exception {
        Map<Field, Object> restore = new LinkedHashMap<>();
        List<PaperIntegrationService> services = new ArrayList<>();
        try {
            for (String field : List.of("instance", "mode", "esender")) remember(restore, LunaChat.class, field);
            for (String field : List.of("resources", "_messageFolder", "_jar")) remember(restore, Messages.class, field);
            Messages.initialize(new java.io.File("target/classes"), null, "ja");
            remember(restore, Bukkit.class, "server");
            remember(restore, PaperIntegrationService.class, "current");
            var plugin = new LunaChatStandalone(Files.createTempDirectory("authority-delivery").toFile());
            plugin.onEnable();
            initializeMessages(plugin.getDataFolder().toPath());
            var role = LunaChatConfig.class.getDeclaredField("integrationRole"); role.setAccessible(true);
            role.set(plugin.getLunaChatConfig(), "network_edge");
            set(LunaChat.class, "mode", LunaChatMode.BUKKIT);
            set(LunaChat.class, "esender", new BukkitEventSender());
            UUID playerId = UUID.randomUUID();
            List<String> received = Collections.synchronizedList(new ArrayList<>());
            List<String> events = new ArrayList<>();
            Map<UUID, Player> local = new HashMap<>();
            CountDownLatch translationDelivered = new CountDownLatch(1);
            Player.Spigot spigot = new Player.Spigot() {
                @Override public void sendMessage(BaseComponent... message) {
                    String text = BaseComponent.toLegacyText(message);
                    received.add(text);
                    if (text.contains("こんにちは§7(hello)")) translationDelivered.countDown();
                }
            };
            Player player = proxy(Player.class, (method, args) -> switch (method.getName()) {
                case "getUniqueId" -> playerId;
                case "getName", "getDisplayName" -> "noa_berry";
                case "getLocale" -> "ja_jp";
                case "isOnline" -> true;
                case "spigot" -> spigot;
                case "sendMessage" -> {
                    String text = String.valueOf(args[0]);
                    received.add(text);
                    if (text.contains("こんにちは§7(hello)")) translationDelivered.countDown();
                    yield null;
                }
                default -> defaultValue(method.getReturnType());
            });
            PluginManager plugins = proxy(PluginManager.class, (method, args) -> {
                if (method.getName().equals("callEvent")) events.add(args[0].getClass().getSimpleName());
                return defaultValue(method.getReturnType());
            });
            BukkitScheduler scheduler = proxy(BukkitScheduler.class, (method, args) -> {
                if (method.getName().equals("runTask") && args[1] instanceof Runnable task) {
                    task.run();
                }
                return defaultValue(method.getReturnType());
            });
            set(Bukkit.class, "server", proxy(Server.class, (method, args) -> switch (method.getName()) {
                case "getPlayer", "getOfflinePlayer" -> local.get(args[0]);
                case "getOnlinePlayers" -> local.values();
                case "getPluginManager" -> plugins;
                case "getScheduler" -> scheduler;
                case "getLogger" -> Logger.getLogger("authority-delivery");
                case "isPrimaryThread" -> true;
                default -> defaultValue(method.getReturnType());
            }));
            var descriptor = new ChannelDescriptor(ChannelId.random(), "global", Set.of(), true);
            var key = new Key(descriptor.id(), playerId);
            var snapshot = new Snapshot(1, List.of(descriptor), List.of(new Member(key, true, 1)), Set.of(descriptor.id()));
            ChannelManager first = new ChannelManager(), second = new ChannelManager();
            first.applyAuthoritySnapshot(snapshot); second.applyAuthoritySnapshot(snapshot);
            var a = new PaperIntegrationService(first, Runnable::run, Logger.getLogger("delivery-a"));
            var b = new PaperIntegrationService(second, Runnable::run, Logger.getLogger("delivery-b"));
            services.add(a); services.add(b);
            AtomicInteger providerCalls = new AtomicInteger();
            AtomicReference<TranslationRequest> translatedRequest = new AtomicReference<>();
            CountDownLatch providerStarted = new CountDownLatch(1);
            CompletableFuture<String> providerResult = new CompletableFuture<>();
            TranslationService translationService = new TranslationService(request -> {
                providerCalls.incrementAndGet();
                translatedRequest.set(request);
                providerStarted.countDown();
                return providerResult;
            }, new TranslationService.Config(32, 128, Duration.ofMinutes(5), Duration.ofSeconds(2),
                    1, 8, 1, 30, 5, Duration.ofSeconds(1)));
            PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(plugin.getLunaChatConfig(),
                    translationService, new TranslationProfile("test", "model", "test"),
                    TranslationPhraseBook.empty());
            Field translationField = PaperIntegrationService.class.getDeclaredField("translation");
            translationField.setAccessible(true);
            translationField.set(a, dispatcher);
            local.put(playerId, player); set(PaperIntegrationService.class, "current", a);
            assertEquals(PublishStatus.ACCEPTED, publish(a, descriptor, "first"));
            assertEquals("one-argument publishers have no source locale and do not translate",
                    0, providerCalls.get());
            assertEquals(1, received.size());
            assertTrue(events.contains("LunaChatBukkitChannelMessageEvent"));
            assertTrue(events.contains("LunaChatChannelMessageEvent"));
            assertFalse(first.getChannel("global").isBroadcastChannel());
            assertEquals(PublishStatus.DUPLICATE, publish(a, descriptor, "first"));
            assertEquals(1, received.size());
            ExternalMessageRequest localizedRequest = new ExternalMessageRequest(descriptor.id(),
                    new ExternalMessageIdentity("test:discord", "localized"),
                    new MessageAuthor.External("test:discord", "user", "Discord User"), "hello",
                    Instant.now(), Duration.ofMinutes(1));
            ExternalPublishResult localized = a.api().messages().publishExternal(localizedRequest, "en")
                    .toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(PublishStatus.ACCEPTED, localized.status());
            assertTrue("source-language API overload must route into Paper translation",
                    providerStarted.await(1, TimeUnit.SECONDS));
            assertEquals(1, providerCalls.get());
            assertFalse("API acceptance must not wait for the remote translation result", providerResult.isDone());
            providerResult.complete("こんにちは");
            assertTrue("translated content should reach the Paper recipient", translationDelivered.await(2, TimeUnit.SECONDS));
            assertEquals("en", translatedRequest.get().sourceLanguage().value());
            assertEquals("ja", translatedRequest.get().targetLanguage().value());
            assertTrue(received.stream().anyMatch(text -> text.contains("こんにちは§7(hello)")));
            assertEquals(2, received.size());
            first.applyAuthoritySnapshot(snapshot);
            local.clear(); // The player moved away; this backend now has no local recipient.
            publish(a, descriptor, "empty-source");
            assertEquals(2, received.size());
            local.put(playerId, player); set(PaperIntegrationService.class, "current", b);
            publish(b, descriptor, "moved-target");
            assertEquals(3, received.size());
            second.applyAuthoritySnapshot(new Snapshot(2, List.of(descriptor), List.of(new Member(key, false, 2)), Set.of(descriptor.id())));
            publish(b, descriptor, "after-leave");
            assertEquals("left members must not receive external delivery", 3, received.size());
        } finally {
            services.forEach(PaperIntegrationService::stop);
            for (var entry : restore.entrySet()) entry.getKey().set(null, entry.getValue());
        }
    }

    private static PublishStatus publish(PaperIntegrationService service, ChannelDescriptor channel, String id) throws Exception {
        return service.api().messages().publishExternal(new ExternalMessageRequest(channel.id(),
                new ExternalMessageIdentity("test:discord", id), new MessageAuthor.External("test:discord", "user", "Discord User"),
                "hello", Instant.now(), Duration.ofMinutes(1))).toCompletableFuture().get(2, TimeUnit.SECONDS).status();
    }
    private static void initializeMessages(java.nio.file.Path dataFolder) throws Exception {
        var messagesFolder = Files.createDirectories(dataFolder.resolve("messages"));
        for (String language : List.of("en", "ja")) {
            try (var input = AuthorityDeliveryTest.class.getResourceAsStream("/messages_" + language + ".yml")) {
                assertNotNull(input);
                Files.copy(input, messagesFolder.resolve("messages_" + language + ".yml"));
            }
        }
        Messages.initialize(messagesFolder.toFile(), null, "en");
    }
    private static void remember(Map<Field, Object> state, Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name); field.setAccessible(true); state.put(field, field.get(null));
    }
    private static void set(Class<?> type, String name, Object value) throws Exception {
        Field field = type.getDeclaredField(name); field.setAccessible(true); field.set(null, value);
    }
    private interface Handler { Object call(Method method, Object[] args) throws Exception; }
    private static <T> T proxy(Class<T> type, Handler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (object, method, args) -> handler.call(method, args == null ? new Object[0] : args)));
    }
    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0d;
        if (type == float.class) return 0f;
        return null;
    }
}
