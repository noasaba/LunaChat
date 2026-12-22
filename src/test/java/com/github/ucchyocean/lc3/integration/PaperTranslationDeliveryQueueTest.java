package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PaperTranslationDeliveryQueueTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void overloadQueueBoundsFallbacksAndUsesImmediateOriginalText() throws Exception {
        Field serverField = field(Bukkit.class, "server");
        Field pluginField = field(LunaChatBukkit.class, "instance");
        Object previousServer = serverField.get(null);
        Object previousPlugin = pluginField.get(null);
        AtomicInteger pendingDeliveries = (AtomicInteger) field(PaperTranslationDispatcher.class,
                "PENDING_DELIVERIES").get(null);
        int previousPending = pendingDeliveries.get();
        long overflowFallbacksBefore = PaperTranslationDispatcher.overflowFallbackCount();

        try {
            UUID playerId = UUID.randomUUID();
            List<String> received = new CopyOnWriteArrayList<>();
            List<Runnable> scheduledTasks = new CopyOnWriteArrayList<>();
            AtomicInteger schedulerCalls = new AtomicInteger();
            Player recipient = proxy(Player.class, (method, args) -> switch (method.getName()) {
                case "getUniqueId" -> playerId;
                case "getLocale" -> "ja_jp";
                case "getName", "getDisplayName" -> "Receiver";
                case "isOnline" -> true;
                case "sendMessage" -> {
                    received.add(String.valueOf(args[0]));
                    yield null;
                }
                default -> defaultValue(method.getReturnType());
            });
            PluginManager pluginManager = proxy(PluginManager.class,
                    (method, args) -> defaultValue(method.getReturnType()));
            BukkitScheduler scheduler = proxy(BukkitScheduler.class, (method, args) -> {
                if (method.getName().equals("runTask") && args[1] instanceof Runnable task) {
                    schedulerCalls.incrementAndGet();
                    scheduledTasks.add(task);
                    return null;
                }
                return defaultValue(method.getReturnType());
            });
            Server server = proxy(Server.class, (method, args) -> switch (method.getName()) {
                case "getScheduler" -> scheduler;
                case "getPluginManager" -> pluginManager;
                case "getPlayer" -> args[0] instanceof UUID ? recipient : null;
                case "getOnlinePlayers" -> List.of(recipient);
                default -> defaultValue(method.getReturnType());
            });
            serverField.set(null, server);
            pluginField.set(null, null);

            Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                    "translation:\n  maximum-message-length: 512\nngword: []\n");
            LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
            CompletableFuture<String> delayedFirstTranslation = new CompletableFuture<>();
            CountDownLatch firstProviderStarted = new CountDownLatch(1);
            AtomicInteger providerCalls = new AtomicInteger();
            TranslationService.Config serviceConfig = new TranslationService.Config(0, 512,
                    Duration.ofMinutes(1), Duration.ofSeconds(10), 8, 256, 128,
                    0, 10, Duration.ofSeconds(1));
            try (TranslationService service = new TranslationService(request -> {
                providerCalls.incrementAndGet();
                if (request.text().equals("message-1")) {
                    firstProviderStarted.countDown();
                    return delayedFirstTranslation;
                }
                return CompletableFuture.completedFuture("translated " + request.text());
            }, serviceConfig);
                    PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                            new TranslationProfile("test", "test-model", "test"), TranslationPhraseBook.empty())) {
                for (int i = 1; i <= 128; i++) {
                    String sourceLocale = i == 1 ? "en" : "ja";
                    assertTrue(dispatcher.dispatchNormal(sourceLocale, "message-" + i, List.of(recipient), null,
                            "Sender", false, null, null));
                }
                assertTrue("first translation should be held open", firstProviderStarted.await(5, TimeUnit.SECONDS));
                assertEquals("queued original fallbacks count against the same recipient bound", 1,
                        providerCalls.get());

                assertTrue(dispatcher.dispatchNormal("en", "message-129", List.of(recipient), null,
                        "Sender", false, null, null));
                assertEquals("overflow original is sent immediately without another retained slot",
                        List.of("message-129"), received);
                assertEquals("the entire ordered queue, including fallback actions, is capped",
                        128, PaperTranslationDispatcher.pendingDeliveryCount());
                assertEquals(overflowFallbacksBefore + 1, PaperTranslationDispatcher.overflowFallbackCount());
                assertEquals("the overflow fallback must not create an unbounded scheduler task", 0,
                        scheduledTasks.size());

                delayedFirstTranslation.complete("translated message-1");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (received.size() < 129 && System.nanoTime() < deadline) {
                    Runnable task = scheduledTasks.isEmpty() ? null : scheduledTasks.remove(0);
                    if (task != null) task.run();
                    else Thread.sleep(5);
                }

                assertEquals("all chat messages must eventually be delivered", 129, received.size());
                assertEquals("translated message-1§7(message-1)§r", received.get(1));
                for (int i = 2; i <= 128; i++) assertEquals("message-" + i, received.get(i));
                assertEquals("overload fallback is delivered immediately and can overtake queued translations",
                        "message-129", received.get(0));
                assertEquals(0, PaperTranslationDispatcher.pendingDeliveryCount());
                assertTrue("overflow deliveries should be drained in bounded scheduler batches",
                        schedulerCalls.get() <= 3);
            } finally {
                delayedFirstTranslation.complete("translated message-1");
                PaperTranslationDispatcher.disconnected(playerId);
            }
        } finally {
            pendingDeliveries.set(previousPending);
            serverField.set(null, previousServer);
            pluginField.set(null, previousPlugin);
        }
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private interface ProxyCall {
        Object invoke(Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, ProxyCall call) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, args) -> call.invoke(method, args == null ? new Object[0] : args)));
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
