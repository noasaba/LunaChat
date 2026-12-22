package com.github.ucchyocean.lunachat.integration.translation.provider;

import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/** Google Cloud Translation Basic v2 REST adapter using an API key. */
public final class GoogleCloudTranslationProvider extends AbstractHttpTranslationProvider {
    private final URI endpoint;
    private final String apiKey;

    public GoogleCloudTranslationProvider(HttpClient client, String apiKey, Duration timeout) {
        this(client, URI.create("https://translation.googleapis.com/language/translate/v2"), apiKey, timeout);
    }

    /** Allows a compatible endpoint for proxies and deterministic local tests. */
    public GoogleCloudTranslationProvider(HttpClient client, URI endpoint, String apiKey, Duration timeout) {
        super(client, timeout);
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("apiKey must not be blank");
        this.apiKey = apiKey.strip();
    }

    @Override
    public CompletionStage<String> translate(TranslationRequest request) {
        Objects.requireNonNull(request, "request");
        if (request.targetLanguage() == null) {
            throw new IllegalArgumentException("Google Translation requires a target language");
        }
        ProtectedText protectedText = protect(request.text());
        JsonObject payload = new JsonObject();
        JsonArray query = new JsonArray();
        query.add(protectedText.value());
        payload.add("q", query);
        payload.addProperty("target", request.targetLanguage().value());
        payload.addProperty("format", "text");
        if (request.sourceLanguage() != null) {
            payload.addProperty("source", request.sourceLanguage().value());
        }
        return post(endpoint, payload, "x-goog-api-key", apiKey).thenApply(response -> {
            try {
                JsonObject translation = response.getAsJsonObject("data").getAsJsonArray("translations")
                        .get(0).getAsJsonObject();
                String translated = requiredText(translation, "translatedText");
                return protectedText.restore(decodeBasicEntities(translated.strip()));
            } catch (RuntimeException malformed) {
                if (malformed instanceof IllegalStateException state
                        && "Translation provider changed a protected token".equals(state.getMessage())) {
                    throw state;
                }
                throw new IllegalStateException("Translation provider response omitted translated text");
            }
        });
    }

    private static String decodeBasicEntities(String text) {
        return text.replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&#x27;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }
}
