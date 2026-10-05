package com.github.ucchyocean.lunachat.integration.translation.provider;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import org.junit.Test;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** Explicitly opt-in test for the real Gemini API; skipped during normal builds. */
public class GeminiLiveApiIntegrationTest {
    private static final String API_KEY_ENV = "GEMINI_API_KEY";
    private static final String ENABLE_ENV = "LUNACHAT_GEMINI_LIVE_TEST";
    private static final String MODEL = System.getenv().getOrDefault("LUNACHAT_GEMINI_MODEL",
            "gemini-3.5-flash-lite");
    private static final String URL = "https://example.test/lunachat";

    @Test
    public void translatesShortTextAndPreservesUrlAgainstTheLiveApi() throws Exception {
        assumeTrue("Set " + ENABLE_ENV + "=1 to make a live Gemini API request",
                "1".equals(System.getenv(ENABLE_ENV)));

        String apiKey = System.getenv(API_KEY_ENV);
        assertNotNull(API_KEY_ENV + " must be set when the live test is enabled",
                apiKey == null || apiKey.isBlank() ? null : apiKey);

        String original = "Good morning. The server is open now. Keep the link " + URL + ".";
        TranslationRequest request = new TranslationRequest(original,
                LanguageTag.of("en"), LanguageTag.of("ja"),
                new TranslationProfile("gemini", MODEL, "live-api-test"));
        GeminiTranslationProvider provider = new GeminiTranslationProvider(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
                apiKey, MODEL, Duration.ofSeconds(30));

        String translated = provider.translate(request).toCompletableFuture().get(40, TimeUnit.SECONDS);

        assertNotNull("Gemini returned no translation", translated);
        assertFalse("Gemini returned the untranslated original", original.equals(translated.strip()));
        assertTrue("the protected URL must survive unchanged", translated.contains(URL));
        assertFalse("the structured wrapper must not escape into chat",
                translated.contains("translated_text"));
    }
}
