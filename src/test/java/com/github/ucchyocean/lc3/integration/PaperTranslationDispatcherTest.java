package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class PaperTranslationDispatcherTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void doesNotCallProviderWhenThereAreNoRecipients() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  maximum-message-length: 512\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        AtomicInteger providerCalls = new AtomicInteger();
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        });
                PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                        new TranslationProfile("test", "model", "test"), TranslationPhraseBook.empty())) {
            assertTrue(dispatcher.dispatchNormal("ja", "hello", List.of(), null,
                    "Alice", false, null, null));
        }
        assertEquals("an empty recipient set must never spend provider tokens", 0, providerCalls.get());
    }

    @Test
    public void doesNotCallProviderForAConfiguredCommonPhrase() throws Exception {
        Files.writeString(temporary.getRoot().toPath().resolve("config.yml"),
                "translation:\n  maximum-message-length: 512\nngword: []\n");
        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), null);
        AtomicInteger providerCalls = new AtomicInteger();
        TranslationPhraseBook phrases = TranslationPhraseBook.of(List.of(new TranslationPhraseBook.Entry(
                LanguageTag.of("en"), "hi", LanguageTag.of("ja"), "こんにちは")));
        try (TranslationService service = new TranslationService(request -> {
            providerCalls.incrementAndGet();
            return CompletableFuture.completedFuture("translated");
        });
                PaperTranslationDispatcher dispatcher = new PaperTranslationDispatcher(config, service,
                        new TranslationProfile("test", "model", "test"), phrases)) {
            assertEquals("こんにちは", dispatcher.translate("hi", LanguageTag.of("en"), LanguageTag.of("ja"))
                    .join().text());
            assertEquals(0, providerCalls.get());
        }
    }
}
