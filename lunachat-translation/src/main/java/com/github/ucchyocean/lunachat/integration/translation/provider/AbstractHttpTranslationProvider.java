package com.github.ucchyocean.lunachat.integration.translation.provider;

import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationProvider;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.github.ucchyocean.lunachat.core.translation.TranslationText;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.security.SecureRandom;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;
import java.util.regex.Matcher;

/** Common HTTP and protected-token handling for translation providers. */
abstract class AbstractHttpTranslationProvider implements TranslationProvider {
    private static final int MAX_DIAGNOSTIC_BODY_LENGTH = 16_384;
    private static final Set<String> SAFE_API_STATUSES = Set.of(
            "INVALID_ARGUMENT", "UNAUTHENTICATED", "PERMISSION_DENIED", "NOT_FOUND",
            "FAILED_PRECONDITION", "RESOURCE_EXHAUSTED", "INTERNAL", "UNAVAILABLE",
            "DEADLINE_EXCEEDED", "CANCELLED", "UNKNOWN", "ALREADY_EXISTS",
            "ABORTED", "OUT_OF_RANGE", "DATA_LOSS", "UNIMPLEMENTED");
    private static final Set<String> SAFE_API_REASONS = Set.of(
            "API_KEY_INVALID", "SERVICE_DISABLED", "API_DISABLED", "BILLING_DISABLED",
            "CONSUMER_INVALID", "ACCESS_TOKEN_SCOPE_INSUFFICIENT", "RATE_LIMIT_EXCEEDED",
            "QUOTA_EXCEEDED", "MODEL_NOT_FOUND", "MODEL_UNAVAILABLE", "RESOURCE_EXHAUSTED",
            "PERMISSION_DENIED", "INVALID_ARGUMENT", "FAILED_PRECONDITION", "UNKNOWN");
    private static final Set<String> SAFE_GEMINI_FIELD_LABELS = Set.of(
            "contents", "contents[0].role", "contents[0].parts", "contents[0].parts[0].text",
            "systemInstruction", "systemInstruction.parts", "systemInstruction.parts[0].text",
            "generationConfig", "generationConfig.maxOutputTokens", "generationConfig.responseMimeType",
            "generationConfig.thinkingConfig", "generationConfig.thinkingConfig.thinkingLevel");
    private static final Set<String> SAFE_API_DETAIL_TYPES = Set.of(
            "BadRequest", "ErrorInfo", "QuotaFailure", "RetryInfo", "Help", "LocalizedMessage");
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
                        // Only parse a small allowlist of structured fields; never retain provider text.
                        throw new CompletionException(ProviderHttpException.fromResponse(
                                response.statusCode(), response.body()));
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
            Matcher matcher = TranslationText.protectedPattern().matcher(original);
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
        private final String safeApiStatus;
        private final Set<String> safeDetails;

        ProviderHttpException(int statusCode, String safeApiStatus, Set<String> safeDetails) {
            super("Translation provider returned HTTP " + statusCode);
            this.statusCode = statusCode;
            this.safeApiStatus = safeApiStatus;
            this.safeDetails = Set.copyOf(safeDetails);
        }

        static ProviderHttpException fromResponse(int statusCode, String body) {
            String apiStatus = null;
            Set<String> details = new LinkedHashSet<>();
            if (body != null && body.length() <= MAX_DIAGNOSTIC_BODY_LENGTH) {
                try {
                    JsonObject root = new JsonParser().parse(body).getAsJsonObject();
                    JsonObject error = root.has("error") && root.get("error").isJsonObject()
                            ? root.getAsJsonObject("error") : null;
                    if (error != null && error.has("status") && error.get("status").isJsonPrimitive()) {
                        String candidate = error.get("status").getAsString();
                        if (SAFE_API_STATUSES.contains(candidate)) apiStatus = candidate;
                    }
                    if (error != null && error.has("message") && error.get("message").isJsonPrimitive()) {
                        String reason = safeMessageReason(error.get("message").getAsString());
                        if (reason != null) details.add("REASON_" + reason);
                    }
                    if (error != null && error.has("details") && error.get("details").isJsonArray()) {
                        for (var detail : error.getAsJsonArray("details")) {
                            if (detail == null || !detail.isJsonObject()) continue;
                            JsonObject detailObject = detail.getAsJsonObject();
                            if (detailObject.has("@type") && detailObject.get("@type").isJsonPrimitive()) {
                                String type = detailObject.get("@type").getAsString();
                                String prefix = "type.googleapis.com/google.rpc.";
                                if (type.startsWith(prefix)) {
                                    String suffix = type.substring(prefix.length());
                                    if (SAFE_API_DETAIL_TYPES.contains(suffix)) details.add(suffix);
                                }
                            }
                            if (detailObject.has("reason") && detailObject.get("reason").isJsonPrimitive()) {
                                String reason = detailObject.get("reason").getAsString();
                                if (SAFE_API_REASONS.contains(reason)) details.add("REASON_" + reason);
                            }
                            if (!detailObject.has("fieldViolations")
                                    || !detailObject.get("fieldViolations").isJsonArray()) continue;
                            for (var violation : detailObject.getAsJsonArray("fieldViolations")) {
                                if (violation == null || !violation.isJsonObject()) continue;
                                JsonObject violationObject = violation.getAsJsonObject();
                                if (!violationObject.has("field")
                                        || !violationObject.get("field").isJsonPrimitive()) continue;
                                String candidate = violationObject.get("field").getAsString();
                                if (SAFE_GEMINI_FIELD_LABELS.contains(candidate)) {
                                    details.add("FIELD_" + safeFieldLabel(candidate));
                                }
                            }
                        }
                    }
                } catch (RuntimeException ignored) {
                    // Malformed or non-Google error bodies provide only the HTTP status.
                }
            }
            return new ProviderHttpException(statusCode, apiStatus, details);
        }

        private static String safeMessageReason(String message) {
            String normalized = message.toLowerCase(java.util.Locale.ROOT);
            if (normalized.contains("api key not valid") || normalized.contains("api key is invalid")
                    || normalized.contains("api key expired")) return "API_KEY_INVALID";
            if (normalized.contains("model is not found") || normalized.contains("model not found")
                    || normalized.contains("not found for api version")) return "MODEL_NOT_FOUND";
            if (normalized.contains("thinking level") && normalized.contains("not supported")) {
                return "THINKING_LEVEL_UNSUPPORTED";
            }
            if (normalized.contains("responsemimetype") && normalized.contains("not supported")) {
                return "RESPONSE_MIME_TYPE_UNSUPPORTED";
            }
            if (normalized.contains("quota") || normalized.contains("rate limit")) return "QUOTA_EXCEEDED";
            if (normalized.contains("billing") && (normalized.contains("disabled")
                    || normalized.contains("not enabled"))) return "BILLING_DISABLED";
            return null;
        }

        private static String safeFieldLabel(String field) {
            return switch (field) {
                case "contents", "contents[0].parts[0].text" -> "CONTENTS";
                case "contents[0].role" -> "CONTENTS_ROLE";
                case "contents[0].parts" -> "CONTENTS_PARTS";
                case "systemInstruction", "systemInstruction.parts" -> "SYSTEM_INSTRUCTION";
                case "systemInstruction.parts[0].text" -> "SYSTEM_INSTRUCTION_TEXT";
                case "generationConfig" -> "GENERATION_CONFIG";
                case "generationConfig.maxOutputTokens" -> "MAX_OUTPUT_TOKENS";
                case "generationConfig.responseMimeType" -> "RESPONSE_MIME_TYPE";
                case "generationConfig.thinkingConfig" -> "THINKING_CONFIG";
                case "generationConfig.thinkingConfig.thinkingLevel" -> "THINKING_LEVEL";
                default -> null;
            };
        }

        int statusCode() {
            return statusCode;
        }

        String safeApiStatus() {
            return safeApiStatus;
        }

        Set<String> safeDetails() {
            return safeDetails;
        }
    }
}
