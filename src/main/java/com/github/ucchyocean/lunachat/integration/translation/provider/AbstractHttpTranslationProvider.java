package com.github.ucchyocean.lunachat.integration.translation.provider;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationProvider;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.security.SecureRandom;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Common HTTP and protected-token handling for translation providers. */
abstract class AbstractHttpTranslationProvider implements TranslationProvider {
    private final HttpClient client;
    private final Duration timeout;

    AbstractHttpTranslationProvider(HttpClient client, Duration timeout) {
        this.client = Objects.requireNonNull(client, "client");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
    }

    protected final CompletionStage<JsonObject> post(URI uri, JsonObject payload, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));
        for (int i = 0; i + 1 < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(response -> {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        // Deliberately omit the response body: providers may echo secrets or user text.
                        throw new CompletionException(new ProviderHttpException(response.statusCode()));
                    }
                    try {
                        return new JsonParser().parse(response.body()).getAsJsonObject();
                    } catch (RuntimeException malformed) {
                        throw new CompletionException(new IllegalStateException("Translation provider returned invalid JSON"));
                    }
                });
    }

    protected final ProtectedText protect(String text) {
        return ProtectedText.create(text);
    }

    protected static String promptData(TranslationRequest request, String protectedText) {
        JsonObject data = new JsonObject();
        data.addProperty("source_language", language(request.sourceLanguage()));
        data.addProperty("target_language", language(request.targetLanguage()));
        data.addProperty("text", protectedText);
        return data.toString();
    }

    private static String language(LanguageTag language) {
        return language == null ? "auto" : language.value();
    }

    protected static String requiredText(JsonObject value, String key) {
        if (!value.has(key) || value.get(key).isJsonNull() || !value.get(key).isJsonPrimitive()) {
            throw new IllegalStateException("Translation provider response omitted translated text");
        }
        String result = value.get(key).getAsString();
        if (result.isBlank()) {
            throw new IllegalStateException("Translation provider returned empty text");
        }
        return result;
    }

    protected static final class ProtectedText {
        private static final SecureRandom RANDOM = new SecureRandom();
        private static final Pattern PROTECTED = Pattern.compile(
                "(?i)(?:§x(?:§[0-9a-f]){6}|&x(?:&[0-9a-f]){6}|§[0-9a-fk-or]|&[0-9a-fk-or]"
                        + "|&#[0-9a-f]{6}|#[0-9a-f]{3}(?:[0-9a-f]{3})?|(?:https?://|ftp://|www\\.)[^\\s<>]+)"
                        + "|(?m)(?<!\\S)/[A-Za-z][A-Za-z0-9_-]*(?:[ \\t]+[A-Za-z0-9_.:-]+)*"
                        + "|(?<![\\w])(?:[A-Za-z0-9_.-]+:)+[A-Za-z0-9_./-]+(?![\\w])");
        private final String value;
        private final java.util.List<String> tokens;
        private final String nonce;

        private ProtectedText(String value, java.util.List<String> tokens, String nonce) {
            this.value = value;
            this.tokens = tokens;
            this.nonce = nonce;
        }

        static ProtectedText create(String original) {
            Objects.requireNonNull(original, "original");
            byte[] nonceBytes = new byte[8];
            RANDOM.nextBytes(nonceBytes);
            String nonce = HexFormat.of().withUpperCase().formatHex(nonceBytes);
            ArrayList<String> tokens = new ArrayList<>();
            Matcher matcher = PROTECTED.matcher(original);
            StringBuffer protectedValue = new StringBuffer();
            while (matcher.find()) {
                int index = tokens.size();
                tokens.add(matcher.group());
                matcher.appendReplacement(protectedValue,
                        Matcher.quoteReplacement(marker(nonce, index)));
            }
            matcher.appendTail(protectedValue);
            return new ProtectedText(protectedValue.toString(), List.copyOf(tokens), nonce);
        }

        String value() {
            return value;
        }

        String restore(String translated) {
            String result = Objects.requireNonNull(translated, "translated");
            for (int i = 0; i < tokens.size(); i++) {
                String marker = marker(nonce, i);
                if (occurrences(result, marker) != 1) {
                    throw new IllegalStateException("Translation provider changed a protected token");
                }
                result = result.replace(marker, tokens.get(i));
            }
            return result;
        }

        private static String marker(String nonce, int index) {
            return "LUNACHAT_KEEP_" + nonce + "_" + index;
        }

        private static int occurrences(String value, String needle) {
            int count = 0;
            int from = 0;
            while ((from = value.indexOf(needle, from)) >= 0) {
                count++;
                from += needle.length();
            }
            return count;
        }
    }

    static final class ProviderHttpException extends RuntimeException {
        private final int statusCode;

        ProviderHttpException(int statusCode) {
            super("Translation provider returned HTTP " + statusCode);
            this.statusCode = statusCode;
        }

        int statusCode() {
            return statusCode;
        }
    }
}
