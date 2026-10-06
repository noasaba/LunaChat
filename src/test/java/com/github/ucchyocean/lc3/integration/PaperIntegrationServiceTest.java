package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.ChannelId;
import com.github.ucchyocean.lunachat.api.MessageAuthor;
import com.github.ucchyocean.lunachat.api.MessageOrigin;
import com.github.ucchyocean.lunachat.api.OriginKind;
import com.github.ucchyocean.lunachat.api.RuntimeRole;
import com.github.ucchyocean.lunachat.core.ExternalDeliverySink;
import com.github.ucchyocean.lunachat.core.InMemoryChannelDirectory;
import com.github.ucchyocean.lunachat.core.IntegrationRuntime;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import com.github.ucchyocean.lunachat.api.ChannelDescriptor;
import com.github.ucchyocean.lc3.LunaChatConfig;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class PaperIntegrationServiceTest {
    private static final Instant CREATED = Instant.parse("2026-08-25T00:00:00Z");
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void externalNamespaceIsNotAChatDisplaySuffix() {
        AcceptedMessage external = new AcceptedMessage(UUID.randomUUID(), ChannelId.random(), "global",
                new MessageOrigin(OriginKind.EXTERNAL, "lunabridge:discord", "discord-1"),
                new MessageAuthor.External("lunabridge:discord", "user-1", "Noa"),
                "backend", "aaaa", CREATED, CREATED.plusSeconds(300));
        assertNull(PaperIntegrationService.displaySourceFor(external));
    }

    @Test public void minecraftPlayerNamespaceIsNotAChatDisplaySuffix() {
        AcceptedMessage player = new AcceptedMessage(UUID.randomUUID(), ChannelId.random(), "global",
                new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", "minecraft-1"),
                new MessageAuthor.Player(UUID.randomUUID(), "player", "Player"),
                "backend", "hello", CREATED, CREATED.plusSeconds(300));
        AcceptedMessage system = new AcceptedMessage(UUID.randomUUID(), ChannelId.random(), "global",
                new MessageOrigin(OriginKind.SYSTEM, "lunachat.system", "system-1"),
                new MessageAuthor.System("LunaChat"), "backend", "notice", CREATED, CREATED.plusSeconds(300));
        assertNull(PaperIntegrationService.displaySourceFor(player));
        assertEquals("lunachat.system", PaperIntegrationService.displaySourceFor(system));
    }

    @Test public void networkExternalMessagesAreFinalizedByPaperExactlyOnce() {
        assertEquals(false, PaperIntegrationService.preservesCanonicalContent(
                com.github.ucchyocean.lunachat.api.RuntimeRole.NETWORK_EDGE, OriginKind.EXTERNAL));
        assertEquals(true, PaperIntegrationService.preservesCanonicalContent(
                com.github.ucchyocean.lunachat.api.RuntimeRole.NETWORK_EDGE, OriginKind.MINECRAFT));
        assertEquals(true, PaperIntegrationService.preservesCanonicalContent(
                com.github.ucchyocean.lunachat.api.RuntimeRole.NETWORK_EDGE, OriginKind.SYSTEM));
        assertEquals(false, PaperIntegrationService.preservesCanonicalContent(
                com.github.ucchyocean.lunachat.api.RuntimeRole.STANDALONE_AUTHORITY, OriginKind.EXTERNAL));
    }

    @Test public void carrierDiagnosticDistinguishesNoPlayerFromAuthorityConnecting() {
        assertEquals("AWAITING_PLAYER_CARRIER", PaperIntegrationService.carrierDiagnostic(false));
        assertEquals("AUTHORITY_CONNECTING", PaperIntegrationService.carrierDiagnostic(true));
    }

    @Test public void outboundTranslationWaitNeverOutlivesMessageTtlOrTranslationRpcCap() {
        Instant now = Instant.parse("2026-10-05T00:00:00Z");
        assertEquals(35_000L, PaperIntegrationService.outboundTranslationWaitMillis(now.plusSeconds(60), now));
        assertEquals(250L, PaperIntegrationService.outboundTranslationWaitMillis(now.plusMillis(250), now));
        assertEquals(0L, PaperIntegrationService.outboundTranslationWaitMillis(now.minusSeconds(1), now));
    }

    @Test public void tellAliasesAreDeclaredOnThePaperCommandSurface() throws Exception {
        String plugin = new String(PaperIntegrationServiceTest.class.getResourceAsStream("/plugin.yml").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(plugin.contains("tell:"));
        assertTrue(plugin.contains("aliases: [msg, message, m, t]"));
        assertTrue(plugin.contains("reply:"));
        assertTrue(plugin.contains("aliases: [r]"));
    }

    @Test public void externalTranslationRequiresAChannelDemandAndSharesConcurrentDemand() throws Exception {
        ChannelDescriptor firstChannel = new ChannelDescriptor(ChannelId.random(), "global", Set.of(), true);
        ChannelDescriptor secondChannel = new ChannelDescriptor(ChannelId.random(), "english", Set.of(), true);
        InMemoryChannelDirectory directory = new InMemoryChannelDirectory();
        directory.replace(java.util.List.of(firstChannel, secondChannel));
        IntegrationRuntime runtime = IntegrationRuntime.authority(RuntimeRole.STANDALONE_AUTHORITY, directory,
                new ExternalDeliverySink() {
                    @Override public java.util.concurrent.CompletionStage<AcceptedMessage> commit(AcceptedMessage message) {
                        return CompletableFuture.completedFuture(message);
                    }
                }, Clock.systemUTC(), "test", 16, 32);
        File dataFolder = temporary.newFolder();
        Files.writeString(dataFolder.toPath().resolve("config.yml"), """
                translation:
                  enabled: true
                  allowed-languages: [en, ja]
                  maximum-message-length: 512
                ngword: []
                """);
        LunaChatConfig config = new LunaChatConfig(dataFolder, new File(dataFolder, "missing.jar"));
        AtomicInteger providerCalls = new AtomicInteger();
        CountDownLatch providerStarted = new CountDownLatch(1);
        CompletableFuture<String> providerResult = new CompletableFuture<>();
        TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            providerStarted.countDown();
            return providerResult;
        }, new TranslationService.Config(16, 128, Duration.ofMinutes(5), Duration.ofSeconds(3),
                2, 8, 2, 30, 5, Duration.ofSeconds(1)));
        PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                new TranslationProfile("mock", "model", "test"), TranslationPhraseBook.empty());

        try {
            AcceptedMessage first = minecraftMessage(firstChannel.id());
            var noDemand = PaperIntegrationService.externalTranslation(runtime, dispatcher, true,
                    LanguageTag.of("ja"), first, "en").get(1, TimeUnit.SECONDS);
            assertTrue(noDemand.isEmpty());
            assertEquals(0, providerCalls.get());

            runtime.updateExternalTranslationDemand("lunabridge.discord", Map.of(
                    firstChannel.id().value(), Set.of("ja"),
                    secondChannel.id().value(), Set.of("ja")));
            var firstResult = PaperIntegrationService.externalTranslation(runtime, dispatcher, true,
                    LanguageTag.of("ja"), first, "en");
            assertTrue(providerStarted.await(1, TimeUnit.SECONDS));
            var secondResult = PaperIntegrationService.externalTranslation(runtime, dispatcher, true,
                    LanguageTag.of("ja"), minecraftMessage(secondChannel.id()), "en");
            providerResult.complete("こんにちは");

            assertEquals(Map.of("ja", "こんにちは"), firstResult.get(2, TimeUnit.SECONDS));
            assertEquals(Map.of("ja", "こんにちは"), secondResult.get(2, TimeUnit.SECONDS));
            assertEquals("same text and target demand share the in-flight provider call", 1, providerCalls.get());

            runtime.updateExternalTranslationDemand("lunabridge.discord", Map.of());
            assertTrue(PaperIntegrationService.externalTranslation(runtime, dispatcher, true,
                    LanguageTag.of("ja"), minecraftMessage(firstChannel.id()), "en")
                    .get(1, TimeUnit.SECONDS).isEmpty());
            assertEquals(1, providerCalls.get());
        } finally {
            dispatcher.close();
            runtime.close();
        }
    }

    private static AcceptedMessage minecraftMessage(ChannelId channel) {
        return new AcceptedMessage(UUID.randomUUID(), channel, "global",
                new MessageOrigin(OriginKind.MINECRAFT, "lunachat.minecraft", "paper-1"),
                new MessageAuthor.Player(UUID.randomUUID(), "player", "Player"), "paper-1", "hello",
                CREATED, CREATED.plusSeconds(120));
    }
}
