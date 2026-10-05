package com.github.ucchyocean.lunachat.integration.translation.provider;

import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/** DeepL /v2/translate REST adapter. */
public final class DeepLTranslationProvider extends AbstractHttpTranslationProvider {
    private final URI endpoint;
    private final String authKey;

    public DeepLTranslationProvider(HttpClient client, String authKey, boolean freeApi, Duration timeout) {
        this(client, URI.create(freeApi
                ? "https://api-free.deepl.com/v2/translate"
                : "https://api.deepl.com/v2/translate"), authKey, timeout);
    }

    /** Allows a custom DeepL-compatible endpoint for private gateways and tests. */
    public DeepLTranslationProvider(HttpClient client, URI endpoint, String authKey, Duration timeout) {
        super(client, timeout);
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        if (authKey == null || authKey.isBlank()) throw new IllegalArgumentException("authKey must not be blank");
        this.authKey = authKey.strip();
    }

    @Override
    public CompletionStage<String> translate(TranslationRequest request) {
        Objects.requireNonNull(request, "request");
        if (request.targetLanguage() == null) {
            throw new IllegalArgumentException("DeepL translation requires a target language");
        }
        ProtectedText protectedText = protect(request.text());
        JsonObject payload = new JsonObject();
        JsonArray texts = new JsonArray();
        texts.add(protectedText.value());
        payload.add("text", texts);
        payload.addProperty("target_lang", deeplLanguage(request.targetLanguage().value()));
        if (request.sourceLanguage() != null) {
            payload.addProperty("source_lang", deeplLanguage(request.sourceLanguage().value()));
        }
        return post(endpoint, payload, "Authorization", "DeepL-Auth-Key " + authKey).thenApply(response -> {
            try {
                JsonObject translation = response.getAsJsonArray("translations").get(0).getAsJsonObject();
                String translated = requiredText(translation, "text");
                return protectedText.restore(translated.strip());
            } catch (RuntimeException malformed) {
                if (malformed instanceof IllegalStateException state
                        && "Translation provider changed a protected token".equals(state.getMessage())) {
                    throw state;
                }
                throw new IllegalStateException("Translation provider response omitted translated text");
            }
        });
    }

    private static String deeplLanguage(String value) {
        String language = value.replace('_', '-').toUpperCase(Locale.ROOT);
        if (language.equals("ZH-HANS") || language.equals("ZH-HANT")) return "ZH";
        if (language.equals("JA-JP")) return "JA";
        if (language.equals("KO-KR")) return "KO";
        if (language.equals("EN")) return "EN-US";
        return language;
    }
}
