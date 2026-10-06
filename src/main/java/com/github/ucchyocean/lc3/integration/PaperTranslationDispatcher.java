package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lc3.LunaChat;
import com.github.ucchyocean.lc3.LunaChatBukkit;
import com.github.ucchyocean.lc3.channel.Channel;
import com.github.ucchyocean.lc3.member.ChannelMember;
import com.github.ucchyocean.lc3.member.ChannelMemberPlayer;
import com.github.ucchyocean.lc3.util.ChatColor;
import com.github.ucchyocean.lc3.util.ClickableFormat;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import com.github.ucchyocean.lunachat.core.translation.TranslationProfile;
import com.github.ucchyocean.lunachat.core.translation.TranslationPhraseBook;
import com.github.ucchyocean.lunachat.core.translation.TranslationRequest;
import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import com.github.ucchyocean.lunachat.core.translation.TranslationCache;
import com.github.ucchyocean.lunachat.core.translation.TranslationService;
import com.github.ucchyocean.lunachat.integration.translation.provider.DeepLTranslationProvider;
import com.github.ucchyocean.lunachat.integration.translation.provider.GeminiTranslationProvider;
import com.github.ucchyocean.lunachat.integration.translation.provider.GoogleCloudTranslationProvider;
import com.github.ucchyocean.lunachat.integration.translation.provider.OpenAiCompatibleTranslationProvider;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Collection;
import java.util.Optional;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.logging.Logger;

/** Paper-local player language preferences and translated delivery. */
final class PaperTranslationDispatcher implements AutoCloseable {
    @FunctionalInterface
    interface RemoteTranslator {
        java.util.concurrent.CompletableFuture<TranslationResult> translate(java.util.UUID recipient,
                String channelId, String sourceLanguage, LanguageTag target, String text);
    }
    private static final int MAX_PENDING_DELIVERIES = 128;
    private static final int MAX_DELIVERIES_PER_TICK = 64;
    private static final AtomicInteger PENDING_DELIVERIES = new AtomicInteger();
    private static final AtomicLong OVERFLOW_FALLBACKS = new AtomicLong();
    private static final AtomicLong LAST_QUEUE_WARNING_NANOS = new AtomicLong();
    private static final ConcurrentHashMap<java.util.UUID, DeliveryQueue> DELIVERY_QUEUES = new ConcurrentHashMap<>();

    record TranslationCacheCapacities(int inMemoryMaximumSize, int persistentMaximumSize) {}
    record TranslationRuntimeStatus(boolean enabled, boolean knownProvider, String provider, String model,
            String credentialStatus, String reason) {
        boolean ready() { return enabled && knownProvider && reason == null; }

        String toAdminMessage() {
            if (!enabled) return "§7このPaperサーバーでは翻訳が無効です（translation.enabled=false）。";
            String identity = "provider=" + provider + (model.isBlank() ? "" : ", model=" + model);
            if (!knownProvider) return "§c翻訳プロバイダーが未対応です（" + identity + "）。";
            if (!ready()) return "§c翻訳APIは利用不可です（" + identity + "): " + reason
                    + "。API翻訳リクエストは送信されません。";
            return "§a翻訳プロバイダー設定あり（" + identity + ", credentials=" + credentialStatus
                    + "）。キーの有効性はまだ検証されていません。";
        }
    }

    private final LunaChatConfig config;
    private final TranslationService service;
    private final TranslationProfile profile;
    private final PlayerTranslationPreferences preferences;
    private final Logger logger;
    private final RemoteTranslator remoteTranslator;
    private final EnumMap<TranslationResult.Status, Long> lastFallbackWarningNanos =
            new EnumMap<>(TranslationResult.Status.class);
    private final EnumMap<TranslationResult.Status, Long> suppressedFallbackCounts =
            new EnumMap<>(TranslationResult.Status.class);
    private final ConcurrentHashMap<String, LongAdder> observedOutcomes = new ConcurrentHashMap<>();
    private volatile TranslationPhraseBook phraseBook;

    private record DeliveryAction(Runnable action) {}

    private static final class DeliveryQueue {
        private long issued;
        private long next;
        private int outstanding;
        private boolean abandoned;
        private final TreeMap<Long, DeliveryAction> ready = new TreeMap<>();
        private final Deque<DeliveryAction> pending = new ArrayDeque<>();
        private boolean drainScheduled;
    }

    private static final class DeliverySlot {
        private final Player recipient;
        private final DeliveryQueue queue;
        private final long sequence;
        private boolean completed;

        private DeliverySlot(Player recipient, DeliveryQueue queue, long sequence) {
            this.recipient = recipient;
            this.queue = queue;
            this.sequence = sequence;
        }

        void complete(Runnable action) {
            boolean shouldSchedule = false;
            synchronized (queue) {
                if (completed || queue.abandoned) return;
                completed = true;
                queue.ready.put(sequence, new DeliveryAction(action));
                while (queue.ready.containsKey(queue.next)) {
                    queue.pending.addLast(queue.ready.remove(queue.next++));
                }
                if (!queue.pending.isEmpty() && !queue.drainScheduled) {
                    queue.drainScheduled = true;
                    shouldSchedule = true;
                }
            }
            if (shouldSchedule) scheduleBatch(recipient, queue);
        }
    }

    /** Channel eligibility captured after the normal recipient/event selection. */
    private record ChannelDeliveryGuard(com.github.ucchyocean.lunachat.api.ChannelId channelId,
            boolean membershipBased, boolean memberAtRequest, boolean listenPermissionAtRequest) {}

    PaperTranslationDispatcher(LunaChatConfig config, TranslationService service, TranslationProfile profile,
            TranslationPhraseBook phraseBook) {
        this(config, service, profile, phraseBook, PlayerTranslationPreferences.inMemory(), null);
    }

    PaperTranslationDispatcher(LunaChatConfig config, TranslationService service, TranslationProfile profile,
            TranslationPhraseBook phraseBook, PlayerTranslationPreferences preferences) {
        this(config, service, profile, phraseBook, preferences, null);
    }

    PaperTranslationDispatcher(LunaChatConfig config, TranslationService service, TranslationProfile profile,
            TranslationPhraseBook phraseBook, PlayerTranslationPreferences preferences, Logger logger) {
        this(config, service, profile, phraseBook, preferences, logger, null);
    }

    private PaperTranslationDispatcher(LunaChatConfig config, TranslationService service, TranslationProfile profile,
            TranslationPhraseBook phraseBook, PlayerTranslationPreferences preferences, Logger logger,
            RemoteTranslator remoteTranslator) {
        this.config = config;
        this.service = service;
        this.profile = profile;
        this.phraseBook = phraseBook;
        this.preferences = preferences;
        this.logger = logger;
        this.remoteTranslator = remoteTranslator;
    }

    static PaperTranslationDispatcher networkClient(LunaChatConfig config, Logger logger,
            PlayerTranslationPreferences preferences, RemoteTranslator remoteTranslator) {
        return new PaperTranslationDispatcher(config, null, null, TranslationPhraseBook.empty(),
                preferences, logger, remoteTranslator);
    }

    static PaperTranslationDispatcher create(LunaChatConfig config, Logger logger,
            PlayerTranslationPreferences preferences) {
        return create(config, logger, preferences, System::getenv);
    }

    static PaperTranslationDispatcher create(LunaChatConfig config, Logger logger,
            PlayerTranslationPreferences preferences, Function<String, String> environmentLookup) {
        TranslationPhraseBook phraseBook = loadPhraseBook(logger);
        TranslationRuntimeStatus runtimeStatus = translationRuntimeStatus(config, environmentLookup);
        if (!runtimeStatus.enabled()) return null;
        String providerId = config.getTranslationProvider();
        if (!runtimeStatus.knownProvider()) {
            logger.warning("LunaChat translation is enabled but provider is unknown; messages remain untranslated.");
            return phraseBook.isEmpty() ? null : phrasesOnly(config, phraseBook, preferences, logger);
        }
        if (!runtimeStatus.ready()) {
            return unavailable(logger, providerId, runtimeStatus.reason(), config, phraseBook, preferences);
        }
        Duration timeout = Duration.ofMillis(config.getTranslationTimeoutMillis());
        HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
        String model;
        com.github.ucchyocean.lunachat.core.translation.TranslationProvider provider;
        try {
            switch (providerId) {
                case "deepl" -> {
                    String key = environment(config.getTranslationDeepLKeyEnv(), environmentLookup);
                    boolean free = key.endsWith(":fx");
                    provider = new DeepLTranslationProvider(client, key, free, timeout);
                    model = runtimeStatus.model();
                }
                case "google", "google-cloud" -> {
                    String key = environment(config.getTranslationGoogleKeyEnv(), environmentLookup);
                    provider = new GoogleCloudTranslationProvider(client, key, timeout);
                    model = runtimeStatus.model();
                }
                case "openai" -> {
                    String key = environment(config.getTranslationOpenAiKeyEnv(), environmentLookup);
                    model = runtimeStatus.model();
                    provider = OpenAiCompatibleTranslationProvider.openAi(client, key, model, timeout,
                            config.getTranslationMaximumOutputTokens());
                }
                case "gemini" -> {
                    String key = environment(config.getTranslationGeminiKeyEnv(), environmentLookup);
                    model = runtimeStatus.model();
                    provider = new GeminiTranslationProvider(client, key, model, timeout);
                }
                case "deepseek" -> {
                    String key = environment(config.getTranslationDeepSeekKeyEnv(), environmentLookup);
                    model = runtimeStatus.model();
                    provider = OpenAiCompatibleTranslationProvider.deepSeek(client, key, model, timeout,
                            config.getTranslationMaximumOutputTokens());
                }
                case "ollama" -> {
                    model = runtimeStatus.model();
                    provider = OpenAiCompatibleTranslationProvider.ollama(client,
                            config.getTranslationOllamaBaseUrl(), model, timeout,
                            config.getTranslationMaximumOutputTokens());
                }
                case "openai-compatible" -> {
                    model = runtimeStatus.model();
                    String key = environment(config.getTranslationCompatibleKeyEnv(), environmentLookup);
                    provider = new OpenAiCompatibleTranslationProvider(client,
                            URI.create(config.getTranslationCompatibleBaseUrl()),
                            key, model, Map.of(), timeout, config.getTranslationMaximumOutputTokens(),
                            config.getTranslationCompatibleOutputTokenParameter());
                }
                default -> {
                    logger.warning("LunaChat translation is enabled but provider is unknown; messages remain untranslated.");
                    return phraseBook.isEmpty() ? null : phrasesOnly(config, phraseBook, preferences, logger);
                }
            }
            TranslationCacheCapacities cacheCapacities = translationCacheCapacities(config);
            TranslationService.Config serviceConfig = new TranslationService.Config(
                    cacheCapacities.inMemoryMaximumSize(),
                    config.getTranslationCacheMaximumTextLength(),
                    Duration.ofMillis(config.getTranslationCacheExpireMillis()), timeout,
                    config.getTranslationThreads(), config.getTranslationQueueCapacity(),
                    config.getTranslationMaximumConcurrentRequests(), config.getTranslationRequestsPerMinute(),
                    5, Duration.ofSeconds(30));
            TranslationService service;
            LunaChatBukkit plugin = pluginInstance();
            if (config.isTranslationCacheEnabled() && plugin != null) {
                try {
                    TranslationCache cache = createTranslationCache(config, plugin.getDataFolder(),
                            cacheCapacities, environmentLookup);
                    logger.info("LunaChat persistent translation cache initialized (backend="
                            + config.getTranslationCacheStorage() + ").");
                    service = new TranslationService(provider, serviceConfig,
                            new LoggingTranslationCache(cache, logger));
                } catch (java.sql.SQLException databaseUnavailable) {
                    logger.warning("LunaChat persistent translation cache is unavailable or misconfigured; "
                            + "using memory cache for this session.");
                    service = new TranslationService(provider, serviceConfig);
                } catch (IllegalArgumentException invalidCacheConfiguration) {
                    logger.warning("LunaChat persistent translation cache configuration is invalid ("
                            + invalidCacheConfiguration.getMessage() + "); using memory cache for this session.");
                    service = new TranslationService(provider, serviceConfig);
                }
            } else {
                service = new TranslationService(provider, serviceConfig);
            }
            logger.info("LunaChat translation enabled: provider=" + providerId + ", model=" + model
                    + " (credentials " + runtimeStatus.credentialStatus() + ")");
            return new PaperTranslationDispatcher(config, service,
                    new TranslationProfile(providerId, model, translationPromptVersion(providerId),
                            translationCacheNamespace(providerId, config)),
                    phraseBook, preferences, logger);
        } catch (RuntimeException invalid) {
            logger.warning("LunaChat translation could not initialize; messages remain untranslated ("
                    + invalid.getClass().getSimpleName() + ").");
            return phraseBook.isEmpty() ? null : phrasesOnly(config, phraseBook, preferences, logger);
        }
    }

    static TranslationRuntimeStatus translationRuntimeStatus(LunaChatConfig config) {
        return translationRuntimeStatus(config, System::getenv);
    }

    static TranslationRuntimeStatus translationRuntimeStatus(LunaChatConfig config,
            Function<String, String> environmentLookup) {
        String provider = config.getTranslationProvider();
        if (!config.isTranslationEnabled()) {
            return new TranslationRuntimeStatus(false, true, provider, "", "not initialized",
                    "translation.enabled is false");
        }

        String model;
        String keyEnvironment = null;
        boolean credentialRequired = false;
        switch (provider) {
            case "deepl" -> {
                keyEnvironment = config.getTranslationDeepLKeyEnv();
                credentialRequired = true;
                String key = environment(keyEnvironment, environmentLookup);
                model = key.endsWith(":fx") ? "deepl-free" : "deepl-pro";
            }
            case "google", "google-cloud" -> {
                keyEnvironment = config.getTranslationGoogleKeyEnv();
                credentialRequired = true;
                model = "cloud-translation-v2";
            }
            case "openai" -> {
                keyEnvironment = config.getTranslationOpenAiKeyEnv();
                credentialRequired = true;
                model = config.getTranslationOpenAiModel();
            }
            case "gemini" -> {
                keyEnvironment = config.getTranslationGeminiKeyEnv();
                credentialRequired = true;
                model = config.getTranslationGeminiModel();
            }
            case "deepseek" -> {
                keyEnvironment = config.getTranslationDeepSeekKeyEnv();
                credentialRequired = true;
                model = config.getTranslationDeepSeekModel();
            }
            case "ollama" -> model = config.getTranslationOllamaModel();
            case "openai-compatible" -> model = config.getTranslationCompatibleModel();
            default -> {
                return new TranslationRuntimeStatus(true, false, provider, "", "unknown",
                        "unknown provider identifier");
            }
        }

        List<String> problems = new ArrayList<>();
        if (config.getTranslationAllowedLanguages().isEmpty()) {
            problems.add("translation.allowed-languages contains no valid language tags");
        }
        String credentialStatus;
        if (credentialRequired) {
            if (environment(keyEnvironment, environmentLookup).isBlank()) {
                problems.add(missingEnvironmentVariable(keyEnvironment));
                credentialStatus = "missing";
            } else {
                credentialStatus = "present (not validated)";
            }
        } else if ("ollama".equals(provider)) {
            credentialStatus = "not required";
        } else {
            credentialStatus = environment(config.getTranslationCompatibleKeyEnv(), environmentLookup).isBlank()
                    ? "optional, not configured" : "optional, configured";
        }

        if ("openai".equals(provider) && model.isBlank()) {
            problems.add("translation.providers.openai.model is blank");
        } else if ("deepseek".equals(provider) && model.isBlank()) {
            problems.add("translation.providers.deepseek.model is blank");
        }
        if ("ollama".equals(provider) || "openai-compatible".equals(provider)) {
            String settingsProblem = missingSettings(provider, config);
            if (settingsProblem != null) problems.add(settingsProblem);
        }

        return new TranslationRuntimeStatus(true, true, provider, model, credentialStatus,
                problems.isEmpty() ? null : String.join("; ", problems));
    }

    private static String missingSettings(String provider, LunaChatConfig config) {
        if ("ollama".equals(provider)) {
            List<String> missingSettings = new ArrayList<>();
            if (config.getTranslationOllamaBaseUrl().isBlank()) {
                missingSettings.add("translation.providers.ollama.base-url");
            } else if (invalidHttpBaseUrl(config.getTranslationOllamaBaseUrl())) {
                missingSettings.add("translation.providers.ollama.base-url must be an absolute HTTP(S) URI with a host");
            }
            if (config.getTranslationOllamaModel().isBlank()) {
                missingSettings.add("translation.providers.ollama.model");
            }
            return missingSettings.isEmpty() ? null
                    : "invalid or missing setting(s): " + String.join(", ", missingSettings);
        }
        if ("openai-compatible".equals(provider)) {
            List<String> missingSettings = new ArrayList<>();
            if (config.getTranslationCompatibleBaseUrl().isBlank()) {
                missingSettings.add("translation.providers.openai-compatible.base-url");
            } else if (invalidHttpBaseUrl(config.getTranslationCompatibleBaseUrl())) {
                missingSettings.add("translation.providers.openai-compatible.base-url must be an absolute HTTP(S) URI with a host");
            }
            if (config.getTranslationCompatibleModel().isBlank()) {
                missingSettings.add("translation.providers.openai-compatible.model");
            }
            return missingSettings.isEmpty() ? null
                    : "invalid or missing setting(s): " + String.join(", ", missingSettings);
        }
        return null;
    }

    private static boolean invalidHttpBaseUrl(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl.strip());
            String scheme = uri.getScheme();
            return uri.getHost() == null || !("http".equalsIgnoreCase(scheme)
                    || "https".equalsIgnoreCase(scheme));
        } catch (IllegalArgumentException invalidUri) {
            return true;
        }
    }

    private static String missingEnvironmentVariable(String name) {
        if (name == null || name.isBlank()) return "API-key environment-variable name is blank";
        return "environment variable " + name.strip() + " is not set or is empty";
    }

    static String translationPromptVersion(String provider) {
        return "gemini".equals(provider) ? "lunachat-gemini-translation-v2" : "lunachat-translation-v1";
    }

    static String translationCacheNamespace(String provider, LunaChatConfig config) {
        String endpoint = switch (provider) {
            case "ollama" -> config.getTranslationOllamaBaseUrl();
            case "openai-compatible" -> config.getTranslationCompatibleBaseUrl();
            default -> "";
        };
        if (endpoint.isBlank()) return "";
        return endpointCacheNamespace(endpoint);
    }

    static String endpointCacheNamespace(String endpoint) {
        try {
            URI uri = URI.create(endpoint.strip()).normalize();
            String scheme = uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            int port = uri.getPort();
            if (("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80)) port = -1;
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            String safeQuery = safeEndpointQuery(uri.getRawQuery());
            String identity = scheme + "://" + host + (port < 0 ? "" : ":" + port) + path
                    + (safeQuery.isEmpty() ? "" : "?" + safeQuery);
            return "endpoint-sha256-" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException invalidEndpoint) {
            return "endpoint-unavailable";
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }

    private static String safeEndpointQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return "";
        java.util.ArrayList<String> safeParameters = new java.util.ArrayList<>();
        for (String parameter : rawQuery.split("&")) {
            String[] pair = parameter.split("=", 2);
            String decodedName;
            try {
                decodedName = java.net.URLDecoder.decode(pair[0], StandardCharsets.UTF_8)
                        .toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
            } catch (IllegalArgumentException malformedName) {
                continue;
            }
            if (decodedName.contains("key") || decodedName.contains("token") || decodedName.contains("secret")
                    || decodedName.contains("password") || decodedName.contains("credential")
                    || decodedName.contains("signature") || decodedName.contains("auth")) continue;
            safeParameters.add(parameter);
        }
        java.util.Collections.sort(safeParameters);
        return String.join("&", safeParameters);
    }

    static TranslationCacheCapacities translationCacheCapacities(LunaChatConfig config) {
        if (!config.isTranslationCacheEnabled()) return new TranslationCacheCapacities(0, 0);
        if (config.getTranslationCacheExpireMillis() == 0L) {
            return new TranslationCacheCapacities(Integer.MAX_VALUE, 0);
        }
        int maximumSize = config.getTranslationCacheMaximumSize();
        return new TranslationCacheCapacities(maximumSize, maximumSize);
    }

    static TranslationCache createTranslationCache(LunaChatConfig config, File dataFolder,
            TranslationCacheCapacities capacities, Function<String, String> environmentLookup) throws java.sql.SQLException {
        String storage = config.getTranslationCacheStorage();
        if ("sqlite".equals(storage)) {
            return new SqliteTranslationCache(new File(dataFolder, "translation-cache.db"),
                    capacities.persistentMaximumSize(), config.getTranslationTimeoutMillis());
        }
        if ("mysql".equals(storage) || "mariadb".equals(storage)) {
            String passwordEnvironment = config.getTranslationCacheMysqlPasswordEnv();
            String password = passwordEnvironment == null || passwordEnvironment.isBlank()
                    ? "" : environmentLookup.apply(passwordEnvironment.strip());
            if (password == null || password.isEmpty()) {
                String environmentName = passwordEnvironment == null || passwordEnvironment.isBlank()
                        ? "<unset>" : passwordEnvironment.strip();
                throw new IllegalArgumentException("database password environment variable is empty: "
                        + environmentName);
            }
            return new MySqlTranslationCache(config.getTranslationCacheMysqlJdbcUrl(),
                    config.getTranslationCacheMysqlUsername(), password,
                    config.getTranslationCacheMysqlTableName(), capacities.persistentMaximumSize(),
                    config.getTranslationCacheMysqlPoolSize(), config.getTranslationTimeoutMillis());
        }
        throw new IllegalArgumentException("translation.cache.storage must be sqlite, mysql, or mariadb");
    }

    private static PaperTranslationDispatcher unavailable(Logger logger, String provider, String reason,
            LunaChatConfig config, TranslationPhraseBook phraseBook, PlayerTranslationPreferences preferences) {
        logger.warning("LunaChat translation provider " + provider + " is unavailable: " + reason + "; "
                + (phraseBook.isEmpty() ? "messages remain untranslated." : "only custom phrase mappings are active."));
        return phraseBook.isEmpty() ? null : phrasesOnly(config, phraseBook, preferences, logger);
    }

    private static PaperTranslationDispatcher phrasesOnly(LunaChatConfig config, TranslationPhraseBook phraseBook,
            PlayerTranslationPreferences preferences, Logger logger) {
        return new PaperTranslationDispatcher(config, null, null, phraseBook,
                preferences == null ? PlayerTranslationPreferences.inMemory() : preferences, logger);
    }

    private static TranslationPhraseBook loadPhraseBook(Logger logger) {
        return TranslationPhraseBook.of(loadPhraseEntries(logger));
    }

    static List<TranslationPhraseBook.Entry> loadPhraseEntries(Logger logger) {
        LunaChatBukkit plugin = pluginInstance();
        if (plugin == null) return List.of();
        File file = new File(plugin.getDataFolder(), "translation-phrases.yml");
        if (!file.isFile()) {
            try {
                plugin.saveResource("translation-phrases.yml", false);
            } catch (RuntimeException missingResource) {
                logger.warning("LunaChat could not create translation-phrases.yml; custom phrase mappings are disabled.");
                return List.of();
            }
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ArrayList<TranslationPhraseBook.Entry> entries = new ArrayList<>();
        int invalid = 0;
        for (Map<?, ?> row : yaml.getMapList("phrases")) {
            try {
                LanguageTag source = LanguageTag.parse(String.valueOf(row.get("source"))).orElseThrow();
                LanguageTag target = LanguageTag.parse(String.valueOf(row.get("target"))).orElseThrow();
                entries.add(new TranslationPhraseBook.Entry(source, String.valueOf(row.get("text")), target,
                        String.valueOf(row.get("translation"))));
            } catch (RuntimeException invalidRow) {
                invalid++;
            }
        }
        if (invalid > 0) logger.warning("LunaChat ignored " + invalid + " invalid translation phrase mapping(s).");
        return List.copyOf(entries);
    }

    static void savePhraseEntries(Logger logger, Collection<TranslationPhraseBook.Entry> entries) throws IOException {
        LunaChatBukkit plugin = LunaChatBukkit.getInstance();
        if (plugin == null) throw new IOException("LunaChat is not initialized");
        File file = new File(plugin.getDataFolder(), "translation-phrases.yml");
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Could not create LunaChat data directory");
        }
        YamlConfiguration yaml = new YamlConfiguration();
        ArrayList<Map<String, String>> rows = new ArrayList<>();
        for (TranslationPhraseBook.Entry entry : entries) {
            rows.add(Map.of("source", entry.source().value(), "text", entry.text(),
                    "target", entry.target().value(), "translation", entry.translation()));
        }
        yaml.set("phrases", rows);
        File temporary = File.createTempFile("translation-phrases-", ".yml", parent);
        try {
            yaml.save(temporary);
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    void reloadPhraseBook(Logger logger) {
        phraseBook = TranslationPhraseBook.of(loadPhraseEntries(logger));
    }

    private static String environment(String name, Function<String, String> environmentLookup) {
        if (name == null || name.isBlank()) return "";
        String value = environmentLookup.apply(name.strip());
        return value == null ? "" : value.strip();
    }

    private static LunaChatBukkit pluginInstance() {
        return Bukkit.getServer() == null ? null : LunaChatBukkit.getInstance();
    }

    /**
     * Delivers a translated body per recipient. Returns false only when the
     * optional feature is inactive, allowing the legacy loop to run untouched.
     */
    boolean dispatch(String sourceLocale, String body, List<ChannelMember> recipients, String format) {
        return dispatch(sourceLocale, body, recipients, format, null);
    }

    boolean dispatch(String sourceLocale, String body, List<ChannelMember> recipients, String format,
            java.util.UUID senderId) {
        return dispatch(sourceLocale, body, recipients, format, senderId, null);
    }

    boolean dispatch(String sourceLocale, String body, List<ChannelMember> recipients, String format,
            java.util.UUID senderId, Channel channel) {
        if (service == null && phraseBook.isEmpty() && remoteTranslator == null) return false;
        LanguageTag source = remoteTranslator == null ? configuredSourceLanguage(sourceLocale)
                : sourceLanguage(sourceLocale);
        if (body.codePointCount(0, body.length()) > (remoteTranslator == null
                ? config.getTranslationMaximumMessageLength() : 4096)) {
            recordOutcome("MESSAGE_TOO_LONG");
            return false;
        }
        for (ChannelMember member : recipients) {
            if (!(member instanceof com.github.ucchyocean.lc3.member.ChannelMemberBukkit bukkit)
                    || bukkit.getPlayer() == null) continue;
            Player recipient = bukkit.getPlayer();
            ChannelDeliveryGuard channelGuard = channel == null ? null
                    : channelDeliveryGuard(channel, recipient);
            DeliverySlot slot = reserve(recipient);
            if (slot == null) {
                recordOutcome("DELIVERY_QUEUE_SATURATED");
                sendIfChannelEligible(recipient, senderId, channelGuard,
                        () -> send(recipient, body, format));
                continue;
            }
            if (!preferences.isTranslationEnabled(recipient.getUniqueId())) {
                recordOutcome("TRANSLATION_DISABLED");
                slot.complete(() -> sendIfChannelEligible(recipient, senderId, channelGuard,
                        () -> send(recipient, body, format)));
                continue;
            }
            LanguageTag target = targetLanguage(recipient.getUniqueId(), recipient.getLocale());
            if (source == null && remoteTranslator == null) {
                recordOutcome("SOURCE_LANGUAGE_UNKNOWN");
                slot.complete(() -> sendIfChannelEligible(recipient, senderId, channelGuard,
                        () -> send(recipient, body, format)));
                continue;
            }
            if (target == null) {
                recordOutcome("TARGET_LANGUAGE_UNAVAILABLE");
                slot.complete(() -> sendIfChannelEligible(recipient, senderId, channelGuard,
                        () -> send(recipient, body, format)));
                continue;
            }
            if (source != null && sameLanguage(source, target)) {
                recordOutcome("SAME_LANGUAGE");
                slot.complete(() -> sendIfChannelEligible(recipient, senderId, channelGuard,
                        () -> send(recipient, body, format)));
                continue;
            }
            try {
                translate(body, source, target, recipient.getUniqueId(), "", sourceLocale).whenComplete((translation, failure) -> {
                    String translated = failure == null ? translatedDisplay(translation, body) : body;
                    slot.complete(() -> sendIfChannelEligible(recipient, senderId, channelGuard,
                            () -> send(recipient, translated, format)));
                });
            } catch (RuntimeException failed) {
                slot.complete(() -> sendIfChannelEligible(recipient, senderId, channelGuard,
                        () -> send(recipient, body, format)));
            }
        }
        return true;
    }

    boolean dispatchNormal(String sourceLocale, String body, Collection<Player> recipients,
            String format, String displayName, boolean clickable, String japanizeTemplate, String japanizeText) {
        return dispatchNormal(sourceLocale, body, recipients, format, displayName, clickable,
                japanizeTemplate, japanizeText, null);
    }

    boolean dispatchNormal(String sourceLocale, String body, Collection<Player> recipients,
            String format, String displayName, boolean clickable, String japanizeTemplate, String japanizeText,
            java.util.UUID senderId) {
        if (service == null && phraseBook.isEmpty() && remoteTranslator == null) return false;
        LanguageTag source = remoteTranslator == null ? configuredSourceLanguage(sourceLocale)
                : sourceLanguage(sourceLocale);
        if (body.codePointCount(0, body.length()) > (remoteTranslator == null
                ? config.getTranslationMaximumMessageLength() : 4096)) {
            recordOutcome("MESSAGE_TOO_LONG");
            return false;
        }
        for (Player recipient : recipients) {
            DeliverySlot slot = reserve(recipient);
            if (slot == null) {
                recordOutcome("DELIVERY_QUEUE_SATURATED");
                String original = compose(body, japanizeTemplate, japanizeText);
                sendIfConnected(recipient, senderId,
                        () -> sendNormal(recipient, original, format, displayName, clickable));
                continue;
            }
            if (!preferences.isTranslationEnabled(recipient.getUniqueId())) {
                recordOutcome("TRANSLATION_DISABLED");
                String original = compose(body, japanizeTemplate, japanizeText);
                slot.complete(() -> sendIfConnected(recipient, senderId,
                        () -> sendNormal(recipient, original, format, displayName, clickable)));
                continue;
            }
            LanguageTag target = targetLanguage(recipient.getUniqueId(), recipient.getLocale());
            if (source == null && remoteTranslator == null) {
                recordOutcome("SOURCE_LANGUAGE_UNKNOWN");
                String original = compose(body, japanizeTemplate, japanizeText);
                slot.complete(() -> sendIfConnected(recipient, senderId,
                        () -> sendNormal(recipient, original, format, displayName, clickable)));
                continue;
            }
            if (target == null) {
                recordOutcome("TARGET_LANGUAGE_UNAVAILABLE");
                String original = compose(body, japanizeTemplate, japanizeText);
                slot.complete(() -> sendIfConnected(recipient, senderId,
                        () -> sendNormal(recipient, original, format, displayName, clickable)));
                continue;
            }
            if (source != null && sameLanguage(source, target)) {
                recordOutcome("SAME_LANGUAGE");
                String rendered = compose(body, japanizeTemplate, japanizeText);
                slot.complete(() -> sendIfConnected(recipient, senderId,
                        () -> sendNormal(recipient, rendered, format, displayName, clickable)));
                continue;
            }
            try {
                translate(body, source, target, recipient.getUniqueId(), "", sourceLocale).whenComplete((result, failure) -> {
                    String translated = compose(failure == null ? translatedDisplay(result, body) : body,
                            japanizeTemplate, japanizeText);
                    slot.complete(() -> sendIfConnected(recipient, senderId,
                            () -> sendNormal(recipient, translated, format, displayName, clickable)));
                });
            } catch (RuntimeException failed) {
                String original = compose(body, japanizeTemplate, japanizeText);
                slot.complete(() -> sendIfConnected(recipient, senderId,
                        () -> sendNormal(recipient, original, format, displayName, clickable)));
            }
        }
        return true;
    }

    java.util.concurrent.CompletableFuture<TranslationResult> translate(
            String body, LanguageTag source, LanguageTag target) {
        return translate(body, source, target, null, "", source == null ? "" : source.value());
    }

    private java.util.concurrent.CompletableFuture<TranslationResult> translate(String body,
            LanguageTag source, LanguageTag target, java.util.UUID recipient, String channelId,
        String originalSourceLanguage) {
        if (remoteTranslator == null && source != null) {
            String custom = phraseBook.find(body, source, target);
            if (custom != null) return java.util.concurrent.CompletableFuture.completedFuture(
                    TranslationResult.translated(custom));
        }
        if (remoteTranslator != null) {
            return remoteTranslator.translate(recipient, channelId,
                    source == null ? originalSourceLanguage : source.value(), target, body)
                    .thenApply(result -> {
                        if (result != null) {
                            recordOutcome(result.status().name());
                            reportFallback(result.status());
                        }
                        return result;
                    })
                    .exceptionally(failure -> {
                        recordOutcome(TranslationResult.Status.FALLBACK_PROVIDER_ERROR.name());
                        return TranslationResult.original(body, TranslationResult.Status.FALLBACK_PROVIDER_ERROR);
                    });
        }
        source = allowedLanguage(source);
        target = allowedLanguage(target);
        if (source == null || target == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                    TranslationResult.original(body, TranslationResult.Status.FALLBACK_CLOSED));
        }
        String custom = phraseBook.find(body, source, target);
        if (custom != null) {
            return java.util.concurrent.CompletableFuture.completedFuture(TranslationResult.translated(custom));
        }
        if (service == null) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                    TranslationResult.original(body, TranslationResult.Status.FALLBACK_CLOSED));
        }
        return service.translate(new TranslationRequest(body, source, target, profile)).handle((result, failure) -> {
            if (failure != null || result == null) {
                recordOutcome(TranslationResult.Status.FALLBACK_PROVIDER_ERROR.name());
                reportFallback(TranslationResult.Status.FALLBACK_PROVIDER_ERROR);
                return TranslationResult.original(body, TranslationResult.Status.FALLBACK_PROVIDER_ERROR);
            }
            recordOutcome(result.status().name());
            reportFallback(result.status());
            return result;
        });
    }

    String diagnosticSummary() {
        return observedOutcomes.entrySet().stream().filter(entry -> entry.getValue().sum() > 0)
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + ":" + entry.getValue().sum()).toList().toString();
    }

    private void recordOutcome(String outcome) {
        observedOutcomes.computeIfAbsent(outcome, ignored -> new LongAdder()).increment();
    }

    java.util.concurrent.CompletableFuture<Optional<String>> translateForExternalTarget(
            String body, String sourceLocale, LanguageTag target) {
        return translateForExternalTarget(body, sourceLocale, target, "");
    }

    java.util.concurrent.CompletableFuture<Optional<String>> translateForExternalTarget(
            String body, String sourceLocale, LanguageTag target, String channelId) {
        LanguageTag source = remoteTranslator == null ? allowedLanguage(sourceLanguage(sourceLocale))
                : sourceLanguage(sourceLocale);
        LanguageTag allowedTarget = remoteTranslator == null ? allowedLanguage(target) : target;
        if (body == null || body.isBlank()) {
            recordOutcome("EMPTY_INPUT");
            return java.util.concurrent.CompletableFuture.completedFuture(Optional.empty());
        }
        if (body.codePointCount(0, body.length()) > (remoteTranslator == null
                ? config.getTranslationMaximumMessageLength() : 4096)) {
            recordOutcome("MESSAGE_TOO_LONG");
            return java.util.concurrent.CompletableFuture.completedFuture(Optional.empty());
        }
        if (source == null && remoteTranslator == null) {
            recordOutcome("SOURCE_LANGUAGE_UNKNOWN");
            return java.util.concurrent.CompletableFuture.completedFuture(Optional.empty());
        }
        if (allowedTarget == null) {
            recordOutcome("TARGET_LANGUAGE_UNAVAILABLE");
            return java.util.concurrent.CompletableFuture.completedFuture(Optional.empty());
        }
        if (source != null && sameLanguage(source, allowedTarget)) {
            recordOutcome("SAME_LANGUAGE");
            return java.util.concurrent.CompletableFuture.completedFuture(Optional.empty());
        }
        return translate(body, source, allowedTarget, null, channelId, sourceLocale).thenApply(result ->
                result != null && result.status() == TranslationResult.Status.TRANSLATED
                        && !result.text().equals(body) ? Optional.of(result.text()) : Optional.empty());
    }

    private synchronized void reportFallback(TranslationResult.Status status) {
        if (logger == null || status == null || !status.name().startsWith("FALLBACK_")
                || status == TranslationResult.Status.FALLBACK_CLOSED) return;

        long now = System.nanoTime();
        Long lastWarning = lastFallbackWarningNanos.get(status);
        if (lastWarning != null && now - lastWarning < Duration.ofMinutes(1).toNanos()) {
            suppressedFallbackCounts.merge(status, 1L, Long::sum);
            return;
        }

        long occurrences = suppressedFallbackCounts.getOrDefault(status, 0L) + 1L;
        lastFallbackWarningNanos.put(status, now);
        suppressedFallbackCounts.remove(status);
        String provider = profile == null ? "unknown" : profile.provider();
        String model = profile == null || profile.model().isBlank() ? "unknown" : profile.model();
        try {
            logger.warning("LunaChat translation fallback: provider=" + provider + ", model=" + model
                    + ", status=" + status + ", occurrencesSinceLastWarning=" + occurrences
                    + ". Original text was retained; check API key validity, model access, quota, and network. "
                    + "Message content and credentials are not logged.");
        } catch (RuntimeException ignored) {
            // Diagnostics must never interfere with fail-open chat delivery.
        }
    }

    private LanguageTag targetLanguage(java.util.UUID playerId, String clientLocale) {
        if (remoteTranslator != null) return selectedLanguage(preferences.get(playerId), clientLocale);
        return selectedLanguage(preferences.get(playerId), clientLocale, allowedLanguages());
    }

    private List<LanguageTag> allowedLanguages() {
        return config == null ? List.of(LanguageTag.of("en"), LanguageTag.of("ja"))
                : config.getTranslationAllowedLanguages();
    }

    private LanguageTag configuredSourceLanguage(String locale) {
        return allowedLanguage(sourceLanguage(locale));
    }

    private LanguageTag allowedLanguage(LanguageTag language) {
        if (language == null) return null;
        return matchAllowedLanguage(language, allowedLanguages());
    }

    static LanguageTag selectedLanguage(java.util.Optional<LanguageTag> preference, String clientLocale) {
        return preference.orElseGet(() -> languageFromLocale(clientLocale));
    }

    static LanguageTag selectedLanguage(java.util.Optional<LanguageTag> preference, String clientLocale,
            List<LanguageTag> allowedLanguages) {
        LanguageTag selected = selectedLanguage(preference, clientLocale);
        if (selected == null) return null;
        return matchAllowedLanguage(selected, allowedLanguages);
    }

    private static LanguageTag matchAllowedLanguage(LanguageTag selected, List<LanguageTag> allowedLanguages) {
        return allowedLanguages.stream().filter(selected::equals).findFirst()
                .orElseGet(() -> allowedLanguages.stream()
                        .filter(allowed -> sameLanguage(selected, allowed)).findFirst().orElse(null));
    }

    static LanguageTag sourceLanguage(String locale) {
        return languageFromLocale(locale);
    }

    private static LanguageTag languageFromLocale(String locale) {
        LanguageTag mapped = LanguageTag.fromMinecraftLocale(locale).orElse(null);
        if (mapped != null && mapped.value().startsWith("zh-")) return mapped;
        return LanguageTag.parse(locale == null ? null : locale.replace('_', '-')).orElse(mapped);
    }

    static boolean sameLanguage(LanguageTag first, LanguageTag second) {
        java.util.Locale source = java.util.Locale.forLanguageTag(first.value());
        java.util.Locale target = java.util.Locale.forLanguageTag(second.value());
        return source.getLanguage().equalsIgnoreCase(target.getLanguage())
                && (source.getScript().isEmpty() || target.getScript().isEmpty()
                        || source.getScript().equalsIgnoreCase(target.getScript()));
    }

    static String translatedDisplay(TranslationResult result, String original) {
        if (result == null) return original;
        if (result.status() == TranslationResult.Status.TRANSLATED && !result.text().equals(original)) {
            return result.text() + ChatColor.GRAY + "(" + original + ")" + ChatColor.RESET;
        }
        return result.text();
    }

    private static String compose(String body, String japanizeTemplate, String japanizeText) {
        if (japanizeTemplate == null || japanizeText == null) return body;
        return japanizeTemplate.replace("%msg", body).replace("%japanize", japanizeText);
    }

    private void warnQueueSaturated() {
        long fallbackCount = OVERFLOW_FALLBACKS.incrementAndGet();
        if (logger == null) return;
        long now = System.nanoTime();
        long previous = LAST_QUEUE_WARNING_NANOS.get();
        if (previous != 0L && now - previous < Duration.ofMinutes(1).toNanos()) return;
        if (!LAST_QUEUE_WARNING_NANOS.compareAndSet(previous, now)) return;
        logger.warning("LunaChat translation delivery queue is full; newest messages use immediate original-text "
                + "fallbacks to keep the ordered queue bounded (pending=" + PENDING_DELIVERIES.get()
                + "/" + MAX_PENDING_DELIVERIES + ", overflowFallbacksSinceStartup=" + fallbackCount
                + "). Immediate fallbacks may appear before earlier queued translations.");
    }

    private DeliverySlot reserve(Player recipient) {
        if (!reservePendingDelivery()) {
            warnQueueSaturated();
            return null;
        }
        java.util.UUID playerId = recipient.getUniqueId();
        DeliveryQueue queue = DELIVERY_QUEUES.computeIfAbsent(playerId, ignored -> new DeliveryQueue());
        synchronized (queue) {
            if (queue.abandoned) {
                PENDING_DELIVERIES.decrementAndGet();
                return null;
            }
            queue.outstanding++;
            return new DeliverySlot(recipient, queue, queue.issued++);
        }
    }

    private static boolean reservePendingDelivery() {
        while (true) {
            int pending = PENDING_DELIVERIES.get();
            if (pending >= MAX_PENDING_DELIVERIES) return false;
            if (PENDING_DELIVERIES.compareAndSet(pending, pending + 1)) return true;
        }
    }

    private static void sendIfConnected(Player recipient, java.util.UUID senderId, Runnable action) {
        if (Bukkit.getPlayer(recipient.getUniqueId()) != recipient || !recipient.isOnline()) return;
        PaperIntegrationService integration = PaperIntegrationService.current();
        if (senderId != null && (integration == null
                || integration.isPlayerIgnoring(recipient.getUniqueId(), senderId))) return;
        action.run();
    }

    private static ChannelDeliveryGuard channelDeliveryGuard(Channel channel, Player recipient) {
        ChannelMember channelRecipient = ChannelMember.getChannelMember(recipient);
        boolean memberAtRequest = channelRecipient != null && channel.getMembers().contains(channelRecipient);
        boolean membershipBased = !channel.isBroadcastChannel();
        LunaChatConfig currentConfig = LunaChat.getConfig();
        boolean listenPermissionAtRequest = currentConfig != null && currentConfig.isOpListenAllChannel()
                && recipient.hasPermission("lunachat-admin.listen-all-channels");
        return new ChannelDeliveryGuard(channel.getChannelId(), membershipBased, memberAtRequest,
                listenPermissionAtRequest);
    }

    /** Revalidates mutable Paper-side channel policy immediately before delivery. */
    private static void sendIfChannelEligible(Player recipient, java.util.UUID senderId,
            ChannelDeliveryGuard guard, Runnable action) {
        if (guard != null && !channelRecipientStillEligible(recipient, senderId, guard)) return;
        sendIfConnected(recipient, senderId, action);
    }

    private static boolean channelRecipientStillEligible(Player recipient, java.util.UUID senderId,
            ChannelDeliveryGuard guard) {
        if (Bukkit.getPlayer(recipient.getUniqueId()) != recipient || !recipient.isOnline()) return false;
        PaperIntegrationService integration = PaperIntegrationService.current();
        if (integration == null) return false;
        Channel channel = integration.channelManager().getChannels().stream()
                .filter(candidate -> candidate.getChannelId().equals(guard.channelId()))
                .findFirst().orElse(null);
        if (channel == null) return false;

        ChannelMember channelRecipient = ChannelMember.getChannelMember(recipient);
        if (channelRecipient == null || channel.getHided().contains(channelRecipient)) return false;
        if (guard.membershipBased() && (guard.memberAtRequest() || guard.listenPermissionAtRequest())) {
            boolean currentlyMember = channel.getMembers().contains(channelRecipient);
            boolean currentlyListenAll = false;
            if (guard.listenPermissionAtRequest()) {
                LunaChatConfig currentConfig = LunaChat.getConfig();
                currentlyListenAll = currentConfig != null && currentConfig.isOpListenAllChannel()
                        && recipient.hasPermission("lunachat-admin.listen-all-channels");
            }
            if (!currentlyMember && !currentlyListenAll) return false;
        }

        if (senderId != null) {
            ChannelMember sender = new ChannelMemberPlayer(senderId);
            com.github.ucchyocean.lc3.LunaChatAPI api = LunaChat.getAPI();
            if (api == null || api.getHidelist(sender).contains(channelRecipient)) return false;
        }
        return true;
    }

    private static void scheduleBatch(Player recipient, DeliveryQueue queue) {
        try {
            Bukkit.getScheduler().runTask(com.github.ucchyocean.lc3.LunaChatBukkit.getInstance(),
                    () -> drainDeliveries(recipient, queue));
        } catch (RuntimeException stopped) {
            abandonQueue(recipient.getUniqueId(), queue);
        }
    }

    private static void abandonQueue(java.util.UUID playerId, DeliveryQueue queue) {
        int released;
        synchronized (queue) {
            if (queue.abandoned) return;
            queue.abandoned = true;
            released = queue.outstanding;
            queue.outstanding = 0;
            queue.ready.clear();
            queue.pending.clear();
            queue.drainScheduled = false;
        }
        DELIVERY_QUEUES.remove(playerId, queue);
        if (released > 0) PENDING_DELIVERIES.addAndGet(-released);
    }

    private static void drainDeliveries(Player recipient, DeliveryQueue queue) {
        for (int delivered = 0; delivered < MAX_DELIVERIES_PER_TICK; delivered++) {
            DeliveryAction delivery;
            synchronized (queue) {
                if (queue.abandoned) return;
                delivery = queue.pending.pollFirst();
                if (delivery == null) {
                    queue.drainScheduled = false;
                    return;
                }
                queue.outstanding--;
                PENDING_DELIVERIES.decrementAndGet();
            }
            try {
                delivery.action().run();
            } catch (RuntimeException ignored) {
                // One bad recipient/plugin callback must not block later ordered deliveries.
            }
        }
        synchronized (queue) {
            if (queue.pending.isEmpty()) {
                queue.drainScheduled = false;
                return;
            }
        }
        scheduleBatch(recipient, queue);
    }

    public static void disconnected(java.util.UUID player) {
        DeliveryQueue queue = DELIVERY_QUEUES.remove(player);
        if (queue != null) abandonQueue(player, queue);
    }

    static int pendingDeliveryCount() { return PENDING_DELIVERIES.get(); }
    static long overflowFallbackCount() { return OVERFLOW_FALLBACKS.get(); }

    private static void sendNormal(Player recipient, String body, String format, String displayName, boolean clickable) {
        if (format == null || format.isBlank()) {
            recipient.sendMessage(body);
        } else if (clickable) {
            ClickableFormat rendered = ClickableFormat.makeFormat(format, null);
            rendered.replace("%msg", body);
            rendered.replace("%displayName", displayName);
            rendered.replace("%username", displayName);
            recipient.spigot().sendMessage(rendered.makeTextComponent());
        } else {
            try {
                recipient.sendMessage(String.format(java.util.Locale.ROOT, format, displayName, body));
            } catch (RuntimeException invalidFormat) {
                recipient.sendMessage(displayName + ": " + body);
            }
        }
    }

    private static void send(Player recipient, String body, String format) {
        if (format == null) {
            recipient.sendMessage(body);
            return;
        }
        ClickableFormat rendered = ClickableFormat.makeFormat(format, null);
        rendered.replace("%msg", body);
        recipient.spigot().sendMessage(rendered.makeTextComponent());
    }

    @Override public void close() { if (service != null) service.close(); }
}
