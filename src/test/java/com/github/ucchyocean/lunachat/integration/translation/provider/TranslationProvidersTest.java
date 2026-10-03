package com.github.ucchyocean.lunachat.integration.translation.provider;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class TranslationProvidersTest {
    private static final Pattern MARKER = Pattern.compile("LUNACHAT_KEEP_[0-9A-F]+_\\d+");
    private HttpServer server;
    private URI endpoint;
    private final AtomicReference<Function<String, String>> response = new AtomicReference<>();
    private final AtomicReference<String> lastRequest = new AtomicReference<>();
    private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
    private final AtomicReference<String> lastGoogleKey = new AtomicReference<>();

    @Before
    public void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastRequest.set(body);
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastGoogleKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            String json = response.get().apply(body);
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @After
    public void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    public void allAdaptersRestoreUrlsCommandsAndNamespaces() {
        HttpClient client = HttpClient.newHttpClient();
        TranslationRequest request = new TranslationRequest(
                "See https://example.test/path and run /home spawn minecraft:stone",
                LanguageTag.of("ja"), LanguageTag.of("en"),
                new TranslationProfile("mock", "mock-model", "test"));

        response.set(body -> openAiResponse("Translated " + markers(body)));
        String openAi = new OpenAiCompatibleTranslationProvider(client, endpoint, "local-secret", "mock-model",
                Map.of(), Duration.ofSeconds(2)).translate(request).toCompletableFuture().join();
        assertEquals("Translated https://example.test/path /home spawn minecraft:stone", openAi);
        assertEquals("Bearer local-secret", lastAuthorization.get());

        response.set(body -> geminiResponse("Translated " + markers(body)));
        String gemini = new GeminiTranslationProvider(client, endpoint, "local-secret", Duration.ofSeconds(2))
                .translate(request).toCompletableFuture().join();
        assertEquals("Translated https://example.test/path /home spawn minecraft:stone", gemini);
        assertEquals("local-secret", lastGoogleKey.get());

        response.set(body -> deepLResponse("Translated " + markers(body)));
        String deepL = new DeepLTranslationProvider(client, endpoint, "local-secret", Duration.ofSeconds(2))
                .translate(request).toCompletableFuture().join();
        assertEquals("Translated https://example.test/path /home spawn minecraft:stone", deepL);
        assertEquals("DeepL-Auth-Key local-secret", lastAuthorization.get());

        response.set(body -> googleResponse("Translated " + markers(body)));
        String google = new GoogleCloudTranslationProvider(client, endpoint, "local-secret", Duration.ofSeconds(2))
                .translate(request).toCompletableFuture().join();
        assertEquals("Translated https://example.test/path /home spawn minecraft:stone", google);
        assertEquals("local-secret", lastGoogleKey.get());
    }

    @Test
    public void adapterRejectsAProviderThatChangesProtectedTokens() {
        response.set(body -> openAiResponse("translated text with no preserved marker"));
        try {
            new OpenAiCompatibleTranslationProvider(HttpClient.newHttpClient(), endpoint, "", "mock-model",
                    Map.of(), Duration.ofSeconds(2)).translate(request()).toCompletableFuture().join();
            fail("expected provider result validation failure");
        } catch (CompletionException expected) {
            assertTrue(expected.getCause().getMessage().contains("protected token"));
        }
    }

    @Test
    public void adapterPreservesUrlsAndLegacyAndHexColorCodesExactly() {
        String original = "§aGreen https://example.test/a?b=1&c=2 and example.test/path. §r &#12ABEFhex";
        response.set(body -> {
            JsonParser parser = new JsonParser();
            JsonObject requestBody = parser.parse(body).getAsJsonObject();
            String prompt = requestBody.getAsJsonArray("messages").get(1).getAsJsonObject()
                    .get("content").getAsString();
            String userContent = parser.parse(prompt).getAsJsonObject().get("text").getAsString();
            return openAiResponse(userContent);
        });
        String translated = new OpenAiCompatibleTranslationProvider(HttpClient.newHttpClient(), endpoint, "",
                "mock-model", Map.of(), Duration.ofSeconds(2)).translate(new TranslationRequest(original,
                        LanguageTag.of("en"), LanguageTag.of("ja"),
                        new TranslationProfile("mock", "mock", "test"))).toCompletableFuture().join();

        assertEquals(original, translated);
    }

    @Test
    public void adapterDoesNotPutSecretsInRequestBody() {
        response.set(body -> openAiResponse("ok"));
        TranslationRequest plain = new TranslationRequest("hello", LanguageTag.of("ja"), LanguageTag.of("en"),
                new TranslationProfile("mock", "mock", "test"));
        new OpenAiCompatibleTranslationProvider(HttpClient.newHttpClient(), endpoint, "secret-do-not-copy",
                "mock-model", Map.of(), Duration.ofSeconds(2)).translate(plain).toCompletableFuture().join();
        assertTrue(!lastRequest.get().contains("secret-do-not-copy"));
    }

    private static TranslationRequest request() {
        return new TranslationRequest("open https://example.test", LanguageTag.of("ja"), LanguageTag.of("en"),
                new TranslationProfile("mock", "mock", "test"));
    }

    private static String markers(String body) {
        Matcher matcher = MARKER.matcher(body);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String marker = matcher.group();
            if (result.indexOf(marker) < 0) {
                if (!result.isEmpty()) result.append(' ');
                result.append(marker);
            }
        }
        return result.toString();
    }

    private static String openAiResponse(String text) {
        JsonObject root = new JsonObject();
        JsonArray choices = new JsonArray();
        JsonObject choice = new JsonObject();
        JsonObject message = new JsonObject();
        message.addProperty("content", text);
        choice.add("message", message);
        choices.add(choice);
        root.add("choices", choices);
        return root.toString();
    }

    private static String geminiResponse(String text) {
        JsonObject root = new JsonObject();
        JsonArray candidates = new JsonArray();
        JsonObject candidate = new JsonObject();
        JsonObject content = new JsonObject();
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("text", text);
        parts.add(part);
        content.add("parts", parts);
        candidate.add("content", content);
        candidates.add(candidate);
        root.add("candidates", candidates);
        return root.toString();
    }

    private static String deepLResponse(String text) {
        JsonObject root = new JsonObject();
        JsonArray translations = new JsonArray();
        JsonObject translation = new JsonObject();
        translation.addProperty("text", text);
        translations.add(translation);
        root.add("translations", translations);
        return root.toString();
    }

    private static String googleResponse(String text) {
        JsonObject root = new JsonObject();
        JsonObject data = new JsonObject();
        JsonArray translations = new JsonArray();
        JsonObject translation = new JsonObject();
        translation.addProperty("translatedText", text);
        translations.add(translation);
        data.add("translations", translations);
        root.add("data", data);
        return root.toString();
    }
}
