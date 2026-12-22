package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lc3.integration.MySqlTranslationCache;
import com.github.ucchyocean.lc3.integration.SqliteTranslationCache;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationCache;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationProvider;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import com.github.ucchyocean.lunachat.integration.translation.provider.DeepLTranslationProvider;
import com.github.ucchyocean.lunachat.integration.translation.provider.GeminiTranslationProvider;
import com.github.ucchyocean.lunachat.integration.translation.provider.GoogleCloudTranslationProvider;
import com.github.ucchyocean.lunachat.integration.translation.provider.OpenAiCompatibleTranslationProvider;
import com.github.ucchyocean.lunachat.integration.translation.provider.TranslationProviderDiagnostics;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import org.slf4j.Logger;

/** Velocity-owned provider, admission-control, and persistent-cache lifecycle. */
final class VelocityTranslationRuntime implements AutoCloseable {
    private final Config config;
    private final TranslationProfile profile;
    private final TranslationService service;
    private final String status;
    private final ConcurrentHashMap<TranslationResult.Status, LongAdder> observedOutcomes =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TranslationResult.Status, AtomicLong> lastFallbackWarnings =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TranslationResult.Status, LongAdder> suppressedFallbackWarnings =
            new ConcurrentHashMap<>();
    private final ProviderFailureCounts providerFailures;

    private static final class ProviderFailureCounts {
        private final ConcurrentHashMap<String, LongAdder> counts = new ConcurrentHashMap<>();

        void record(Throwable failure) {
            String code = TranslationProviderDiagnostics.safeFailureCode(failure);
            counts.computeIfAbsent(code, ignored -> new LongAdder()).increment();
        }

        String summary() {
            return counts.entrySet().stream().filter(entry -> entry.getValue().sum() > 0)
                    .sorted(Map.Entry.comparingByKey())
                    .map(entry -> entry.getKey() + ":" + entry.getValue().sum()).toList().toString();
        }
    }

    private record Config(boolean enabled, String provider, String model, String apiKey,
            String baseUrl, String compatibleApiKey, String outputTokenParameter,
            List<LanguageTag> allowedLanguages, String storage, Path sqlitePath,
            String jdbcUrl, String username, String passwordEnvironment, String tableName,
            int poolSize, int timeoutMillis, int cacheTextLimit, int cacheDays,
            int threads, int queueCapacity, int maximumConcurrent, int requestsPerMinute,
            int maximumOutputTokens, int maximumMessageLength) {}

    private VelocityTranslationRuntime(Config config, TranslationProfile profile,
            TranslationService service, String status) {
        this(config, profile, service, status, new ProviderFailureCounts());
    }

    private VelocityTranslationRuntime(Config config, TranslationProfile profile,
            TranslationService service, String status, ProviderFailureCounts providerFailures) {
        this.config = config;
        this.profile = profile;
        this.service = service;
        this.status = status;
        this.providerFailures = providerFailures;
    }

    static VelocityTranslationRuntime load(Path directory, Logger logger) {
        Properties values;
        try {
            values = VelocityTranslationConfig.load(directory);
        } catch (IOException failure) {
            logger.warn("LunaChat translation config unavailable; network translation is disabled: "
                    + failure.getMessage());
            return unavailable("config unavailable");
        }

        Config config;
        try {
            config = parse(values, directory);
        } catch (IllegalArgumentException invalid) {
            logger.warn("LunaChat translation config is invalid; network translation is disabled: "
                    + invalid.getMessage());
            return unavailable("invalid config");
        }
        if (!config.enabled()) {
            logger.info("LunaChat Velocity translation is disabled (enabled=false in translation.properties); "
                    + "messages will remain in their original language.");
            return new VelocityTranslationRuntime(config, null, null, "disabled");
        }

        TranslationProvider provider;
        TranslationCache cache = null;
        String model = config.model();
        try {
            String key = config.apiKey();
            String compatibleKey = config.compatibleApiKey();
            if (requiresCredential(config.provider()) && key.isBlank()) {
                logger.warn("LunaChat Velocity translation is enabled but the API key for provider {} "
                        + "is empty; messages will remain in their original language.", config.provider());
                return new VelocityTranslationRuntime(config, null, null,
                        "enabled; credential missing (providers." + config.provider() + ".api-key)");
            }
            Duration timeout = Duration.ofMillis(config.timeoutMillis());
            HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
            provider = switch (config.provider()) {
                case "deepl" -> {
                    boolean free = key.endsWith(":fx");
                    model = free ? "deepl-free" : "deepl-pro";
                    yield new DeepLTranslationProvider(client, key, free, timeout);
                }
                case "google", "google-cloud" -> {
                    model = "cloud-translation-v2";
                    yield new GoogleCloudTranslationProvider(client, key, timeout);
                }
                case "openai" -> OpenAiCompatibleTranslationProvider.openAi(client, key,
                        config.model(), timeout, config.maximumOutputTokens());
                case "gemini" -> new GeminiTranslationProvider(client, key, config.model(), timeout);
                case "deepseek" -> OpenAiCompatibleTranslationProvider.deepSeek(client, key,
                        config.model(), timeout, config.maximumOutputTokens());
                case "ollama" -> OpenAiCompatibleTranslationProvider.ollama(client,
                        config.baseUrl(), config.model(), timeout, config.maximumOutputTokens());
                case "openai-compatible" -> new OpenAiCompatibleTranslationProvider(client,
                        URI.create(config.baseUrl()), compatibleKey, config.model(), Map.of(), timeout,
                        config.maximumOutputTokens(), config.outputTokenParameter());
                default -> throw new IllegalArgumentException("unsupported provider");
            };
            TranslationProvider selectedProvider = provider;
            ProviderFailureCounts failureCounts = new ProviderFailureCounts();
            provider = request -> {
                CompletionStage<String> response;
                try {
                    response = selectedProvider.translate(request);
                    if (response == null) throw new IllegalStateException("provider returned null stage");
                } catch (Throwable failure) {
                    failureCounts.record(failure);
                    return CompletableFuture.failedFuture(failure);
                }
                return response.thenApply(translated -> {
                    if (translated == null || translated.codePointCount(0, translated.length()) > 4096) {
                        throw new IllegalStateException("translation provider returned text outside the wire limit");
                    }
                    return translated;
                }).whenComplete((translated, failure) -> {
                    if (failure != null) failureCounts.record(failure);
                });
            };

            cache = switch (config.storage()) {
                case "sqlite" -> new SqliteTranslationCache(config.sqlitePath().toFile(), 0,
                        config.timeoutMillis());
                case "mysql", "mariadb" -> {
                    String password = env(config.passwordEnvironment());
                    if (password.isBlank()) throw new IllegalArgumentException(
                            "database credential missing (" + config.passwordEnvironment() + ")");
                    yield new MySqlTranslationCache(config.jdbcUrl(), config.username(), password,
                            config.tableName(), 0, config.poolSize(), config.timeoutMillis());
                }
                default -> throw new IllegalArgumentException("unsupported translation cache storage");
            };
            int cacheTtlDays = config.cacheDays();
            Duration cacheTtl = cacheTtlDays == -1 ? Duration.ZERO : Duration.ofDays(cacheTtlDays);
            TranslationService.Config serviceConfig = new TranslationService.Config(0,
                    config.cacheTextLimit(), cacheTtl, timeout, config.threads(), config.queueCapacity(),
                    config.maximumConcurrent(), config.requestsPerMinute(), 5, Duration.ofSeconds(30));
            TranslationService service = new TranslationService(provider, serviceConfig, cache, true);
            String promptVersion = "gemini".equals(config.provider())
                    ? "lunachat-gemini-translation-v2" : "lunachat-translation-v1";
            String namespace = ("ollama".equals(config.provider()) || "openai-compatible".equals(config.provider()))
                    ? endpointCacheNamespace(config.baseUrl()) : "";
            TranslationProfile profile = new TranslationProfile(config.provider(), model, promptVersion, namespace);
            logger.info("LunaChat Velocity translation ready: provider=" + config.provider()
                    + ", model=" + model + ", cache=" + config.storage()
                    + ", cacheTtlDays=" + config.cacheDays() + ", allowedLanguages="
                    + config.allowedLanguages().stream().map(LanguageTag::value).toList()
                    + ", requestsPerMinute=" + config.requestsPerMinute());
            return new VelocityTranslationRuntime(config, profile, service,
                    "ready; provider=" + config.provider() + ", model=" + model + ", cache=" + config.storage(),
                    failureCounts);
        } catch (Exception failure) {
            if (cache != null) try { cache.close(); } catch (RuntimeException ignored) {}
            String reason = failure instanceof IllegalArgumentException ? failure.getMessage()
                    : failure.getClass().getSimpleName();
            logger.warn("LunaChat Velocity translation failed closed: " + reason
                    + "; translation requests will return original text.");
            return new VelocityTranslationRuntime(config, null, null, "unavailable; " + reason);
        }
    }

    static VelocityTranslationRuntime disabled() { return unavailable("disabled"); }

    private static VelocityTranslationRuntime unavailable(String status) {
        Config config = new Config(false, "disabled", "", "", "", "", "max_tokens",
                List.of(), "sqlite", null, "", "", "", "translation_cache", 1,
                2_000, 128, 30, 2, 128, 4, 30, 512, 512);
        return new VelocityTranslationRuntime(config, null, null, status);
    }

    private static Config parse(Properties p, Path directory) {
        boolean enabled = bool(p, "enabled", false);
        String provider = text(p, "provider", "gemini").toLowerCase(Locale.ROOT);
        if (!List.of("deepl", "google", "google-cloud", "openai", "gemini", "deepseek",
                "ollama", "openai-compatible").contains(provider)) {
            throw new IllegalArgumentException("unsupported provider " + provider);
        }
        String defaultModel = switch (provider) {
            case "openai" -> "gpt-4o-mini";
            case "gemini" -> "gemini-3.5-flash-lite";
            case "deepseek" -> "deepseek-chat";
            default -> "";
        };
        String providerModel = text(p, "providers." + provider + ".model", "");
        String configuredModel = providerModel.isBlank() ? text(p, "model", defaultModel) : providerModel;
        List<LanguageTag> allowed = java.util.Arrays.stream(text(p, "allowed-languages", "en,ja").split(","))
                .map(String::strip).filter(value -> !value.isEmpty())
                .map(value -> LanguageTag.parse(value).orElseThrow(() ->
                        new IllegalArgumentException("invalid allowed language " + value))).distinct().toList();
        if (enabled && allowed.isEmpty()) throw new IllegalArgumentException("allowed-languages is empty");
        int cacheDays = integer(p, "cache.expire-after-days", -1, -1, 36500);
        if (cacheDays == 0) throw new IllegalArgumentException("cache.expire-after-days must be -1 or between 1 and 36500");
        Path sqliteFile = Path.of(text(p, "cache.sqlite.file", "translation-cache.db"));
        if (sqliteFile.isAbsolute() || sqliteFile.normalize().startsWith("..")) {
            throw new IllegalArgumentException("cache.sqlite.file must stay inside the Velocity data directory");
        }
        return new Config(enabled, provider, configuredModel,
                credential(p, "providers." + provider + ".api-key",
                        "providers." + provider + ".key-env", switch (provider) {
                    case "deepl" -> "LUNACHAT_TRANSLATION_DEEPL_API_KEY";
                    case "google", "google-cloud" -> "LUNACHAT_TRANSLATION_GOOGLE_API_KEY";
                    case "openai" -> "LUNACHAT_TRANSLATION_OPENAI_API_KEY";
                    case "gemini" -> "LUNACHAT_TRANSLATION_GEMINI_API_KEY";
                    case "deepseek" -> "LUNACHAT_TRANSLATION_DEEPSEEK_API_KEY";
                    default -> "";
                }), text(p, "providers." + provider + ".base-url", ""),
                credential(p, "providers.openai-compatible.api-key",
                        "providers.openai-compatible.key-env", "LUNACHAT_TRANSLATION_COMPATIBLE_API_KEY"),
                text(p, "providers.openai-compatible.output-token-parameter", "max_tokens"),
                allowed, text(p, "cache.storage", "sqlite").toLowerCase(Locale.ROOT),
                directory.resolve(text(p, "cache.sqlite.file", "translation-cache.db")),
                text(p, "cache.mysql.jdbc-url", ""), text(p, "cache.mysql.username", ""),
                text(p, "cache.mysql.password-env", "LUNACHAT_TRANSLATION_DB_PASSWORD"),
                text(p, "cache.mysql.table", "translation_cache"),
                integer(p, "cache.mysql.pool-size", 4, 1, 64),
                integer(p, "timeout-ms", 4000, 100, 30000),
                integer(p, "cache.maximum-text-length", 128, 1, 4096), cacheDays,
                integer(p, "executor.threads", 2, 1, 32),
                integer(p, "executor.queue-capacity", 128, 1, 10000),
                integer(p, "executor.maximum-concurrent", 4, 1, 64),
                integer(p, "limits.requests-per-minute", 30, 0, 100000),
                integer(p, "maximum-output-tokens", 512, 1, 8192),
                integer(p, "maximum-message-length", 512, 1, 4096));
    }

    private static boolean requiresCredential(String provider) {
        return List.of("deepl", "google", "google-cloud", "openai", "gemini", "deepseek").contains(provider);
    }

    private static String env(String name) {
        if (name == null || name.isBlank()) return "";
        return System.getenv(name.strip()) == null ? "" : System.getenv(name.strip()).strip();
    }

    private static String credential(Properties values, String directKey, String legacyEnvironmentKey,
            String defaultEnvironment) {
        String configuredKey = text(values, directKey, "");
        if (!configuredKey.isBlank()) return configuredKey;
        return env(text(values, legacyEnvironmentKey, defaultEnvironment));
    }

    private static String text(Properties values, String key, String fallback) {
        return values.getProperty(key, fallback).strip();
    }

    private static boolean bool(Properties values, String key, boolean fallback) {
        String value = values.getProperty(key);
        if (value == null) return fallback;
        if ("true".equalsIgnoreCase(value.strip())) return true;
        if ("false".equalsIgnoreCase(value.strip())) return false;
        throw new IllegalArgumentException("invalid boolean for " + key);
    }

    private static int integer(Properties values, String key, int fallback, int minimum, int maximum) {
        int parsed;
        try { parsed = Integer.parseInt(values.getProperty(key, Integer.toString(fallback)).strip()); }
        catch (RuntimeException invalid) { throw new IllegalArgumentException("invalid integer for " + key, invalid); }
        if (parsed < minimum || parsed > maximum) throw new IllegalArgumentException(key + " is outside bounds");
        return parsed;
    }

    private static String endpointCacheNamespace(String endpoint) {
        try {
            URI uri = URI.create(endpoint.strip()).normalize();
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            if (("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80)) port = -1;
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            List<String> safeQuery = new java.util.ArrayList<>();
            String query = uri.getRawQuery();
            if (query != null) for (String parameter : query.split("&")) {
                String[] pair = parameter.split("=", 2);
                String name = java.net.URLDecoder.decode(pair[0], StandardCharsets.UTF_8)
                        .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
                if (name.contains("key") || name.contains("token") || name.contains("secret")
                        || name.contains("password") || name.contains("credential")
                        || name.contains("signature") || name.contains("auth")) continue;
                safeQuery.add(parameter);
            }
            java.util.Collections.sort(safeQuery);
            String identity = scheme + "://" + host + (port < 0 ? "" : ":" + port) + path
                    + (safeQuery.isEmpty() ? "" : "?" + String.join("&", safeQuery));
            return "endpoint-sha256-" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException invalid) {
            return "endpoint-unavailable";
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }

    boolean enabled() { return config.enabled(); }
    boolean canActivateAfterReload() {
        return !status.startsWith("config unavailable")
                && !status.startsWith("invalid config")
                && (!config.enabled() || service != null);
    }
    int maximumMessageLength() { return config.maximumMessageLength(); }
    LanguageTag resolveAllowedLanguage(LanguageTag language) {
        if (language == null) return null;
        List<LanguageTag> allowedLanguages = config.allowedLanguages();
        return allowedLanguages.stream().filter(language::equals).findFirst()
                .orElseGet(() -> allowedLanguages.stream()
                        .filter(allowed -> sameLanguage(allowed, language)).findFirst().orElse(null));
    }
    TranslationResult.Status unavailableStatus() {
        return status.startsWith("unavailable") ? TranslationResult.Status.FALLBACK_CACHE_UNAVAILABLE
                : TranslationResult.Status.FALLBACK_CLOSED;
    }
    CompletableFuture<TranslationResult> translate(TranslationRequest request) {
        if (service == null) return CompletableFuture.completedFuture(
                TranslationResult.original(request.text(), unavailableStatus()));
        return service.translate(request);
    }
    CompletableFuture<TranslationResult> translate(String text, LanguageTag source, LanguageTag target) {
        if (profile == null || source == null || target == null) return CompletableFuture.completedFuture(
                TranslationResult.original(text, unavailableStatus()));
        return translate(new TranslationRequest(text, source, target, profile));
    }
    void inheritRateBudget(VelocityTranslationRuntime previous) {
        if (service != null && previous != null && previous.service != null) {
            service.inheritRateBudget(previous.service);
        }
    }
    void retire() { if (service != null) service.retire(); }
    void recordOutcome(TranslationResult result, Logger logger) {
        if (result == null) return;
        TranslationResult.Status outcome = result.status();
        observedOutcomes.computeIfAbsent(outcome, ignored -> new LongAdder()).increment();
        if (!outcome.name().startsWith("FALLBACK_") || outcome == TranslationResult.Status.FALLBACK_CLOSED) return;

        long now = System.nanoTime();
        AtomicLong lastWarning = lastFallbackWarnings.computeIfAbsent(outcome, ignored -> new AtomicLong());
        long previous = lastWarning.get();
        if (previous != 0L && now - previous < Duration.ofMinutes(1).toNanos()) {
            suppressedFallbackWarnings.computeIfAbsent(outcome, ignored -> new LongAdder()).increment();
            return;
        }
        if (!lastWarning.compareAndSet(previous, now)) {
            suppressedFallbackWarnings.computeIfAbsent(outcome, ignored -> new LongAdder()).increment();
            return;
        }
        long suppressed = suppressedFallbackWarnings.computeIfAbsent(outcome, ignored -> new LongAdder())
                .sumThenReset();
        logger.warn("LunaChat Velocity translation fallback: provider={}, model={}, status={}, "
                        + "occurrencesSinceLastWarning={}, providerFailureCodes={}. Original text was retained; "
                        + "check API key validity, "
                        + "model access, quota, network, and /lcv status. Message content and credentials "
                        + "are not logged.", config.provider(), profile == null ? "unknown" : profile.model(),
                outcome, suppressed + 1L, providerFailures.summary());
    }
    void recordProviderFailure(Throwable failure) { providerFailures.record(failure); }
    String status() {
        if (service != null && !service.isCacheAvailable()) {
            return "cache unavailable; cacheable requests blocked to protect provider quota; "
                    + "non-cacheable requests may continue, timeoutMs=" + config.timeoutMillis()
                    + ", providerFailureCodes=" + providerFailures.summary();
        }
        String languages = config.allowedLanguages().stream().map(LanguageTag::value).toList().toString();
        return status + ", allowedLanguages=" + languages + ", maximumMessageLength="
                + config.maximumMessageLength() + ", timeoutMs=" + config.timeoutMillis()
                + ", requestsPerMinute=" + config.requestsPerMinute()
                + ", providerFailureCodes=" + providerFailures.summary()
                + ", outcomes=" + observedOutcomes.entrySet().stream()
                        .filter(entry -> entry.getValue().sum() > 0)
                        .sorted(Map.Entry.comparingByKey())
                        .map(entry -> entry.getKey().name() + ":" + entry.getValue().sum())
                        .toList();
    }
    @Override public void close() { if (service != null) service.close(); }

    private static boolean sameLanguage(LanguageTag first, LanguageTag second) {
        Locale a = Locale.forLanguageTag(first.value());
        Locale b = Locale.forLanguageTag(second.value());
        return a.getLanguage().equalsIgnoreCase(b.getLanguage())
                && (a.getScript().isEmpty() || b.getScript().isEmpty()
                        || a.getScript().equalsIgnoreCase(b.getScript()));
    }
}
