/*
 * @author     ucchy
 * @license    LGPLv3
 * @copyright  Copyright ucchy 2020
 */
package com.github.ucchyocean.lc3;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.regex.Pattern;

import com.github.ucchyocean.lc3.japanize.JapanizeType;
import com.github.ucchyocean.lc3.util.EventPriority;
import com.github.ucchyocean.lc3.util.Utility;
import com.github.ucchyocean.lc3.util.YamlConfig;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;

/**
 * LunaChatのコンフィグクラス
 * @author ucchy
 */
public class LunaChatConfig {

    /** メッセージの言語 */
    private String lang;

    /** チャンネルチャット機能を利用可能にするかどうか */
    private boolean enableChannelChat;

    /** チャットイベントの処理優先度 */
    private EventPriority playerChatEventListenerPriority;

    /** チャンネルチャットに入っていない人の発言を、グローバルとして扱うかどうか */
    private boolean noJoinAsGlobal;

    /** チャンネルチャットの発言内容を、ログに残すかどうか */
    private boolean loggingChat;

    /** チャンネルチャットの発言内容を、コンソールに表示するかどうか */
    private boolean displayChatOnConsole;

    /** グローバルマーカー  これが発言の頭に入っている場合は、強制的にグローバル発言になる */
    private String globalMarker;

    /** 全てのメンバーが退出したときに、チャンネルを削除するかどうか */
    private boolean zeroMemberRemove;

    /** ログイン時に、参加中チャンネルを表示するかどうか */
    private boolean showListOnJoin;

    /** /ch join コマンドで存在しないチャンネルを指定したときに、
     *  チャンネルを新規作成して入室するかどうか */
    private boolean createChannelOnJoinCommand;

    /** サーバーに初参加したユーザーを参加させる、既定のチャンネル。<br/>
     *  参加させない場合は、から文字列 "" を指定すること。 */
    private String globalChannel;

    /** サーバーに参加したユーザーに必ず参加させるチャンネル。<br/>
     *  グローバルチャンネルとは別で指定できる。 */
    private List<String> forceJoinChannels;

    /** formatコマンド実行時に、必ず含まれる必要があるキーワード。 */
    private List<String> formatConstraint;

    /** チャンネルを作成したときに、デフォルトで設定されるフォーマット */
    private String defaultFormat;

    /** プライベートメッセージを送信するときに、適用されるフォーマット */
    private String defaultFormatForPrivateMessage;

    /** コマンドで検索可能なプレイヤー名の最大長 */
    private int maxPlayerNameLength;

    /** Integration API runtime settings. */
    private String integrationRole;
    private String integrationServerId;
    private int integrationMaxPending;
    private int integrationDedupCapacity;
    private String integrationSharePass;
    private String integrationSharedSecret;

    /** Optional player-locale chat translation settings. */
    private boolean translationEnabled;
    private boolean translationExternalEnabled;
    private LanguageTag translationExternalTargetLanguage;
    private List<LanguageTag> translationAllowedLanguages;
    private String translationProvider;
    private int translationTimeoutMillis;
    private int translationMaximumMessageLength;
    private int translationMaximumOutputTokens;
    private int translationThreads;
    private int translationQueueCapacity;
    private int translationMaximumConcurrentRequests;
    private boolean translationCacheEnabled;
    private String translationCacheStorage;
    private int translationCacheMaximumSize;
    private int translationCacheMaximumTextLength;
    private long translationCacheExpireMillis;
    private String translationCacheMysqlJdbcUrl;
    private String translationCacheMysqlUsername;
    private String translationCacheMysqlPasswordEnv;
    private String translationCacheMysqlTableName;
    private int translationCacheMysqlPoolSize;
    private int translationRequestsPerMinute;
    private String translationDeepLKeyEnv;
    private String translationGoogleKeyEnv;
    private String translationOpenAiKeyEnv;
    private String translationOpenAiModel;
    private String translationGeminiKeyEnv;
    private String translationGeminiModel;
    private String translationDeepSeekKeyEnv;
    private String translationDeepSeekModel;
    private String translationOllamaBaseUrl;
    private String translationOllamaModel;
    private String translationCompatibleBaseUrl;
    private String translationCompatibleKeyEnv;
    private String translationCompatibleModel;
    private String translationCompatibleOutputTokenParameter;

    /** OPの画面に、全チャンネルの発言内容を表示するかどうか */
    private boolean opListenAllChannel;

    /** チャンネルを新規作成するときに、チャンネル名が満たさなければならない、最低文字列長 */
    private int minChannelNameLength;

    /** チャンネルを新規作成するときに、チャンネル名が満たさなければならない、最大文字列長 */
    private int maxChannelNameLength;

    /** クイックチャンネルチャット機能を有効化するかどうか */
    private boolean enableQuickChannelChat;

    /** クイックチャンネルチャット機能に使用する記号 */
    private String quickChannelChatSeparator;

    /** ブロードキャストチャンネルの発言内容を、dynmapに送信するかどうか。<br/>
     *  dynmapがロードされていない場合は、この設定は無視される（false扱い）。 */
    private boolean sendBroadcastChannelChatToDynmap;

    /** dynmapへ送信するときに、チャンネルのフォーマットを反映して送信するかどうか。*/
    private boolean sendFormattedMessageToDynmap;

    /** dynmapのWebUIから発言された発言内容を表示するチャンネル。 */
    private String dynmapChannel;

    /** NGワードの設定 */
    private List<String> ngword;

    /** NGワードを発言した人に対して実行するアクション<br/>
     *  mask = マスクするのみ<br/>
     *  kick = マスクしてチャンネルからキックする<br/>
     *  ban = マスクしてチャンネルからBANする */
    private NGWordAction ngwordAction;

    /** NGワードの設定、正規表現マッチング用にコンパイルされたもの */
    private List<Pattern> ngwordCompiled;

    /** 通常チャット（非チャンネルチャット）の装飾を、LunaChatから行うかどうか */
    private boolean enableNormalChatMessageFormat;

    /** 通常チャットの装飾フォーマット */
    private String normalChatMessageFormat;

    /** 通常チャットで、カラーコードを使用可能にするかどうか */
    private boolean enableNormalChatColorCode;

    /** 通常チャットを、クリック可能にするかどうか */
    private boolean enableNormalChatClickable;

    /** 通常チャットを、コンソールに表示するかどうか */
    private boolean displayNormalChatOnConsole;

    /** Japanize変換のタイプ<br/>
     *  none = 日本語変換をしない<br/>
     *  kana = カナ変換のみする<br/>
     *  googleime = カナ変換後、GoogleIMEで漢字変換する */
    private JapanizeType japanizeType;

    /** Japanize変換の1行表示と2行表示の切り替え<br/>
     *  1 = 1行表示<br/>
     *  2 = 2行表示 */
    private int japanizeDisplayLine;

    /** Japanize変換の1行表示時のフォーマット */
    private String japanizeLine1Format;

    /** Japanize変換の2行表示時の2行目のフォーマット */
    private String japanizeLine2Format;

    /** 発言に含まれているプレイヤー名を、Japanize変換から除外するかどうか */
    private boolean japanizeIgnorePlayerName;

    /** ノンジャパナイズマーカー これが発言の頭に入っている場合は、一時的にjapanizeを実行しない */
    private String noneJapanizeMarker;

    /** プレイヤーのJapanize変換を、デフォルトでオンにするかオフにするかを設定する。 */
    private boolean japanizePlayerDefault;

    /** 通常チャットで、JapanizeDisplayLine=2のとき、Japanize変換したあと表示するまでのウェイト(tick)
     *  隠し設定。 */
    private int japanizeWait;

    // === 以下、BungeeCord用設定 ===

    /** Bungeeパススルーモード */
    private boolean bungeePassThroughMode;

    /**
     * コンストラクタ
     * @param dataFolder コンフィグ格納フォルダ
     * @param jarFile プラグインJarファイル
     */
    public LunaChatConfig(File dataFolder, File jarFile) {
        reloadConfig(dataFolder, jarFile);
    }

    /**
     * config.yml を再読み込みする
     */
    public void reloadConfig(File dataFolder, File jarFile) {

        File configFile = new File(dataFolder, "config.yml");
        if ( !configFile.exists() ) {
            Utility.copyFileFromJar(jarFile, configFile, "config_ja.yml", false);
            String language = Utility.getDefaultLocale().getLanguage();
            if ( language.equals("ja") ) {
                Utility.copyFileFromJar(jarFile, configFile, "config_ja.yml", false);
            } else {
                Utility.copyFileFromJar(jarFile, configFile, "config.yml", false);
            }
        }

        YamlConfig config = YamlConfig.load(configFile);

        lang = config.getString("lang", "en");
        enableChannelChat = config.getBoolean("enableChannelChat", true);
        playerChatEventListenerPriority
            = getEventPriority(config.getString("playerChatEventListenerPriority"), EventPriority.HIGHEST);
        noJoinAsGlobal = config.getBoolean("noJoinAsGlobal", true);
        loggingChat = config.getBoolean("loggingChat", true);
        displayChatOnConsole = config.getBoolean("displayChatOnConsole", true);
        globalMarker = config.getString("globalMarker", "!");
        zeroMemberRemove = config.getBoolean("zeroMemberRemove", false);
        showListOnJoin = config.getBoolean("showListOnJoin", false);
        createChannelOnJoinCommand =
            config.getBoolean("createChannelOnJoinCommand", false);

        // チャンネルチャット有効のときだけ、globalChannel設定を読み込む
        // (see issue #58)
        if ( enableChannelChat ) {
            globalChannel = config.getString("globalChannel", "");
        } else {
            globalChannel = "";
        }
        // チャンネルチャット有効のときだけ、forceJoinChannels設定を読み込む
        // (see issue #58)
        if ( enableChannelChat ) {
            forceJoinChannels = config.getStringList("forceJoinChannels");
        } else {
            forceJoinChannels = new ArrayList<String>();
        }

        if ( config.contains("formatConstraint") ) {
            formatConstraint = config.getStringList("formatConstraint");
        } else {
            formatConstraint = new ArrayList<String>();
            formatConstraint.add("%username");
            formatConstraint.add("%msg");
        }

        defaultFormat = config.getString("defaultFormat",
                "&f[%color%ch&f]%prefix%username%suffix&a:&f %msg");
        defaultFormatForPrivateMessage =
                config.getString("defaultFormatForPrivateMessage",
                "&7[%player -> %to]&f %msg");
        maxPlayerNameLength = Math.max(1,
                config.getInt("maxPlayerNameLength", 16));
        integrationSharePass = config.getString("integration.sharePass", "").trim();
        integrationRole = integrationSharePass.isBlank()
                ? config.getString("integration.role", "standalone").toLowerCase() : "network_edge";
        integrationServerId = config.getString("integration.serverId", "paper-1");
        integrationMaxPending = Math.max(1, config.getInt("integration.maxPending", 256));
        integrationDedupCapacity = Math.max(1, config.getInt("integration.dedupCapacity", 4096));
        integrationSharedSecret = config.getString("integration.sharedSecret", "").trim();

        translationEnabled = config.getBoolean("translation.enabled", false);
        translationExternalEnabled = config.getBoolean("translation.external.enabled", false);
        translationExternalTargetLanguage = LanguageTag.parse(
                config.getString("translation.external.target-language", "ja"))
                .orElse(LanguageTag.of("ja"));
        List<String> configuredLanguages = config.getStringList("translation.allowed-languages");
        if (configuredLanguages == null && !config.contains("translation.allowed-languages")) {
            configuredLanguages = List.of("en", "ja");
        }
        translationAllowedLanguages = configuredLanguages == null ? List.of() : configuredLanguages.stream()
                .map(LanguageTag::parse)
                .flatMap(java.util.Optional::stream)
                .distinct()
                .toList();
        translationProvider = config.getString("translation.provider", "openai-compatible").trim().toLowerCase();
        translationTimeoutMillis = bounded(config.getInt("translation.timeout-millis", 2000), 100, 30000);
        translationMaximumMessageLength = bounded(config.getInt("translation.maximum-message-length", 512), 1, 4096);
        translationMaximumOutputTokens = bounded(config.getInt("translation.maximum-output-tokens", 512), 1, 8192);
        translationThreads = bounded(config.getInt("translation.executor.threads", 4), 1, 32);
        translationQueueCapacity = bounded(config.getInt("translation.executor.queue-capacity", 128), 1, 4096);
        translationMaximumConcurrentRequests = bounded(
                config.getInt("translation.executor.maximum-concurrent-requests", 4), 1, 64);
        translationCacheEnabled = config.getBoolean("translation.cache.enabled", true);
        translationCacheStorage = config.getString("translation.cache.storage", "sqlite").trim().toLowerCase();
        translationCacheMysqlJdbcUrl = config.getString("translation.cache.mysql.jdbc-url",
                "jdbc:mariadb://127.0.0.1:3306/lunachat").trim();
        translationCacheMysqlUsername = config.getString("translation.cache.mysql.username", "lunachat").trim();
        translationCacheMysqlPasswordEnv = config.getString(
                "translation.cache.mysql.password-env", "LUNACHAT_TRANSLATION_DB_PASSWORD").trim();
        translationCacheMysqlTableName = config.getString(
                "translation.cache.mysql.table-name", "lunachat_translation_cache").trim();
        translationCacheMysqlPoolSize = bounded(
                config.getInt("translation.cache.mysql.pool-size", 8), 1, 64);
        translationCacheMaximumSize = bounded(config.getInt("translation.cache.maximum-size", 10000), 1, 1000000);
        translationCacheMaximumTextLength = bounded(
                config.getInt("translation.cache.maximum-text-length", 128), 1, 4096);
        translationRequestsPerMinute = bounded(
                config.getInt("translation.rate-limit.requests-per-minute", 30), 0, 100000);
        if (config.contains("translation.cache.expire-after-days")) {
            long days = config.getInt("translation.cache.expire-after-days", 1);
            translationCacheExpireMillis = days == -1 ? 0L
                    : days >= 1 && days <= 36500 ? days * 24L * 60 * 60 * 1000 : 24L * 60 * 60 * 1000;
        } else {
            // Keep existing installations' expire-after-access setting working during migration.
            translationCacheExpireMillis = durationMillis(
                    config.getString("translation.cache.expire-after-access", "24h"), 24L * 60 * 60 * 1000);
        }
        translationDeepLKeyEnv = config.getString("translation.providers.deepl.api-key-env", "DEEPL_AUTH_KEY");
        translationGoogleKeyEnv = config.getString("translation.providers.google.api-key-env", "GOOGLE_TRANSLATE_API_KEY");
        translationOpenAiKeyEnv = config.getString("translation.providers.openai.api-key-env", "OPENAI_API_KEY");
        translationOpenAiModel = config.getString("translation.providers.openai.model", "gpt-4o-mini");
        translationGeminiKeyEnv = config.getString("translation.providers.gemini.api-key-env", "GEMINI_API_KEY");
        translationGeminiModel = config.getString("translation.providers.gemini.model", "gemini-3.5-flash-lite").trim();
        if (translationGeminiModel.isBlank() || translationGeminiModel.startsWith("gemini-2.0-")) {
            translationGeminiModel = "gemini-3.5-flash-lite";
        }
        translationDeepSeekKeyEnv = config.getString("translation.providers.deepseek.api-key-env", "DEEPSEEK_API_KEY");
        translationDeepSeekModel = config.getString("translation.providers.deepseek.model", "deepseek-chat");
        translationOllamaBaseUrl = config.getString("translation.providers.ollama.base-url", "http://127.0.0.1:11434");
        translationOllamaModel = config.getString("translation.providers.ollama.model", "");
        translationCompatibleBaseUrl = config.getString("translation.providers.openai-compatible.base-url", "");
        translationCompatibleKeyEnv = config.getString("translation.providers.openai-compatible.api-key-env", "");
        translationCompatibleModel = config.getString("translation.providers.openai-compatible.model", "");
        translationCompatibleOutputTokenParameter = config.getString(
                "translation.providers.openai-compatible.output-token-parameter", "max_tokens")
                .trim().toLowerCase();

        opListenAllChannel = config.getBoolean("opListenAllChannel", false);

        minChannelNameLength = config.getInt("minChannelNameLength", 4);
        maxChannelNameLength = config.getInt("maxChannelNameLength", 20);

        enableQuickChannelChat = config.getBoolean("enableQuickChannelChat", true);
        quickChannelChatSeparator = config.getString("quickChannelChatSeparator", ":");

        sendBroadcastChannelChatToDynmap =
            config.getBoolean("sendBroadcastChannelChatToDynmap", true);
        sendFormattedMessageToDynmap =
            config.getBoolean("sendFormattedMessageToDynmap", false);
        dynmapChannel = config.getString("dynmapChannel", "");
        ngword = config.getStringList("ngword");
        if (ngword == null) ngword = List.of();
        ngwordAction = NGWordAction.fromID(config.getString("ngwordAction", "mask"));

        ngwordCompiled = new ArrayList<Pattern>();
        for ( String word : ngword ) {
            ngwordCompiled.add(Pattern.compile(word));
        }

        enableNormalChatMessageFormat =
                config.getBoolean("enableNormalChatMessageFormat", true);
        normalChatMessageFormat =
                config.getString("normalChatMessageFormat", "&f%prefix%username%suffix&a:&f %msg");
        enableNormalChatColorCode =
                config.getBoolean("enableNormalChatColorCode", true);
        enableNormalChatClickable =
                config.getBoolean("enableNormalChatClickable", false);
        displayNormalChatOnConsole =
                config.getBoolean("displayNormalChatOnConsole", true);

        japanizeType = JapanizeType.fromID(config.getString("japanizeType"), null);
        japanizeDisplayLine = config.getInt("japanizeDisplayLine", 2);
        if ( japanizeDisplayLine != 1 && japanizeDisplayLine != 2 ) {
            japanizeDisplayLine = 2;
        }
        japanizeLine1Format = config.getString("japanizeLine1Format", "%msg &6(%japanize)");
        japanizeLine2Format = config.getString("japanizeLine2Format", "&6[JP] %japanize");
        japanizeIgnorePlayerName = config.getBoolean("japanizeIgnorePlayerName", true);
        noneJapanizeMarker = config.getString("noneJapanizeMarker", "$");
        japanizePlayerDefault = config.getBoolean("japanizePlayerDefault", true);
        japanizeWait = config.getInt("japanizeWait", 1);

        bungeePassThroughMode = config.getBoolean("bungeePassThroughMode", false);

        // globalチャンネルが、使用可能なチャンネル名かどうかを調べる
        if ( globalChannel != null && !globalChannel.equals("") &&
                !globalChannel.matches("[0-9a-zA-Z\\-_]{1,20}") ) {

            // コンソールに警告を表示する
            LunaChat.getPlugin().log(Level.WARNING, Messages.errmsgCannotUseForGlobal(globalChannel));
            globalChannel = "";
        }
    }

    /**
     * メッセージの言語
     * @return lang
     */
    public String getLang() {
        return lang;
    }

    /**
     * チャンネルチャット機能を利用可能にするかどうか
     * @return enableChannelChatを返す
     */
    public boolean isEnableChannelChat() {
        return enableChannelChat;
    }

    /**
     * チャットイベントの処理優先度
     * @return playerChatEventListenerPriorityを返す
     */
    public EventPriority getPlayerChatEventListenerPriority() {
        return playerChatEventListenerPriority;
    }

    /**
     * チャンネルチャットに入っていない人の発言を、グローバルとして扱うかどうか
     * @return noJoinAsGlobalを返す
     */
    public boolean isNoJoinAsGlobal() {
        return noJoinAsGlobal;
    }

    /**
     * チャンネルチャットの発言内容を、ログに残すかどうか
     * @return loggingChatを返す
     */
    public boolean isLoggingChat() {
        return loggingChat;
    }

    /**
     * チャンネルチャットの発言内容を、コンソールに表示するかどうか
     * @return displayChatOnConsoleを返す
     */
    public boolean isDisplayChatOnConsole() {
        return displayChatOnConsole;
    }

    /**
     * グローバルマーカー  これが発言の頭に入っている場合は、強制的にグローバル発言になる
     * @return globalMarkerを返す
     */
    public String getGlobalMarker() {
        return globalMarker;
    }

    /**
     * 全てのメンバーが退出したときに、チャンネルを削除するかどうか
     * @return zeroMemberRemoveを返す
     */
    public boolean isZeroMemberRemove() {
        return zeroMemberRemove;
    }

    /**
     * ログイン時に、参加中チャンネルを表示するかどうか
     * @return showListOnJoinを返す
     */
    public boolean isShowListOnJoin() {
        return showListOnJoin;
    }

    /**
     * /ch join コマンドで存在しないチャンネルを指定したときに、チャンネルを新規作成して入室するかどうか
     * @return createChannelOnJoinCommandを返す
     */
    public boolean isCreateChannelOnJoinCommand() {
        return createChannelOnJoinCommand;
    }

    /**
     * サーバーに初参加したユーザーを参加させる、既定のチャンネル。<br/>
     * 参加させない場合は、から文字列 "" を指定すること。
     * @return globalChannelを返す
     */
    public String getGlobalChannel() {
        return globalChannel;
    }

    /**
     * サーバーに参加したユーザーに必ず参加させるチャンネル。<br/>
     * グローバルチャンネルとは別で指定できる。
     * @return globalChannelを返す
     */
    public List<String> getForceJoinChannels() {
        return forceJoinChannels;
    }

    /**
     * formatコマンド実行時に、必ず含まれる必要があるキーワード。
     * @return formatConstraintを返す
     */
    public List<String> getFormatConstraint() {
        return formatConstraint;
    }

    /**
     * チャンネルを作成したときに、デフォルトで設定されるフォーマット。
     * @return defaultFormatを返す
     */
    public String getDefaultFormat() {
        return defaultFormat;
    }

    /**
     * プライベートメッセージを送信するときに、適用されるフォーマット。
     * @return defaultFormatForPrivateMessageを返す
     */
    public String getDefaultFormatForPrivateMessage() {
        return defaultFormatForPrivateMessage;
    }

    /**
     * OPの画面に、全チャンネルの発言内容を表示するかどうか
     * @return opListenAllChannel opListenAllChannelを返す
     */
    public boolean isOpListenAllChannel() {
        return opListenAllChannel;
    }

    /**
     * チャンネルを新規作成するときに、チャンネル名が満たさなければならない、最低文字列長
     * @return minChannelNameLength
     */
    public int getMinChannelNameLength() {
        return minChannelNameLength;
    }

    /**
     * チャンネルを新規作成するときに、チャンネル名が満たさなければならない、最大文字列長
     * @return maxChannelNameLength
     */
    public int getMaxChannelNameLength() {
        return maxChannelNameLength;
    }

    /**
     * クイックチャンネルチャット機能を有効化するかどうかを取得する
     * @return enableQuickChannelChat
     */
    public boolean isEnableQuickChannelChat() {
        return enableQuickChannelChat;
    }

    /**
     * クイックチャンネルチャット機能に使用する記号
     * @return quickChannelChatSeparator
     */
    public String getQuickChannelChatSeparator() {
        return quickChannelChatSeparator;
    }

    /**
     * コマンドで検索可能なプレイヤー名の最大長。
     * @return 最大文字数
     */
    public int getMaxPlayerNameLength() {
        return maxPlayerNameLength;
    }

    public String getIntegrationRole() { return integrationRole; }
    public String getIntegrationServerId() { return integrationServerId; }
    public int getIntegrationMaxPending() { return integrationMaxPending; }
    public int getIntegrationDedupCapacity() { return integrationDedupCapacity; }
    public String getIntegrationSharePass() { return integrationSharePass; }
    public String getIntegrationSharedSecret() { return integrationSharedSecret; }

    private static int bounded(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long durationMillis(String value, long fallback) {
        try {
            String normalized = value.trim().toLowerCase();
            if (normalized.endsWith("ms")) return Math.max(1, Long.parseLong(normalized.substring(0, normalized.length() - 2)));
            if (normalized.endsWith("s")) return Math.max(1, Long.parseLong(normalized.substring(0, normalized.length() - 1)) * 1000);
            if (normalized.endsWith("m")) return Math.max(1, Long.parseLong(normalized.substring(0, normalized.length() - 1)) * 60_000);
            if (normalized.endsWith("h")) return Math.max(1, Long.parseLong(normalized.substring(0, normalized.length() - 1)) * 3_600_000);
            return Math.max(1, Long.parseLong(normalized));
        } catch (RuntimeException invalid) {
            return fallback;
        }
    }

    public boolean isTranslationEnabled() { return translationEnabled; }
    public boolean isTranslationExternalEnabled() { return translationExternalEnabled; }
    public LanguageTag getTranslationExternalTargetLanguage() { return translationExternalTargetLanguage; }
    public List<LanguageTag> getTranslationAllowedLanguages() { return translationAllowedLanguages; }
    public String getTranslationProvider() { return translationProvider; }
    public int getTranslationTimeoutMillis() { return translationTimeoutMillis; }
    public int getTranslationMaximumMessageLength() { return translationMaximumMessageLength; }
    public int getTranslationMaximumOutputTokens() { return translationMaximumOutputTokens; }
    public int getTranslationThreads() { return translationThreads; }
    public int getTranslationQueueCapacity() { return translationQueueCapacity; }
    public int getTranslationMaximumConcurrentRequests() { return translationMaximumConcurrentRequests; }
    public boolean isTranslationCacheEnabled() { return translationCacheEnabled; }
    public String getTranslationCacheStorage() { return translationCacheStorage; }
    public int getTranslationCacheMaximumSize() { return translationCacheMaximumSize; }
    public int getTranslationCacheMaximumTextLength() { return translationCacheMaximumTextLength; }
    public long getTranslationCacheExpireMillis() { return translationCacheExpireMillis; }
    public String getTranslationCacheMysqlJdbcUrl() { return translationCacheMysqlJdbcUrl; }
    public String getTranslationCacheMysqlUsername() { return translationCacheMysqlUsername; }
    public String getTranslationCacheMysqlPasswordEnv() { return translationCacheMysqlPasswordEnv; }
    public String getTranslationCacheMysqlTableName() { return translationCacheMysqlTableName; }
    public int getTranslationCacheMysqlPoolSize() { return translationCacheMysqlPoolSize; }
    public int getTranslationRequestsPerMinute() { return translationRequestsPerMinute; }
    public String getTranslationDeepLKeyEnv() { return translationDeepLKeyEnv; }
    public String getTranslationGoogleKeyEnv() { return translationGoogleKeyEnv; }
    public String getTranslationOpenAiKeyEnv() { return translationOpenAiKeyEnv; }
    public String getTranslationOpenAiModel() { return translationOpenAiModel; }
    public String getTranslationGeminiKeyEnv() { return translationGeminiKeyEnv; }
    public String getTranslationGeminiModel() { return translationGeminiModel; }
    public String getTranslationDeepSeekKeyEnv() { return translationDeepSeekKeyEnv; }
    public String getTranslationDeepSeekModel() { return translationDeepSeekModel; }
    public String getTranslationOllamaBaseUrl() { return translationOllamaBaseUrl; }
    public String getTranslationOllamaModel() { return translationOllamaModel; }
    public String getTranslationCompatibleBaseUrl() { return translationCompatibleBaseUrl; }
    public String getTranslationCompatibleKeyEnv() { return translationCompatibleKeyEnv; }
    public String getTranslationCompatibleModel() { return translationCompatibleModel; }
    public String getTranslationCompatibleOutputTokenParameter() {
        return translationCompatibleOutputTokenParameter;
    }

    /**
     * NGワード
     * @return ngwordを返す
     * @deprecated 全て正規表現に変更するため、getNgwordCompiledを使用してください
     */
    @Deprecated
    public List<String> getNgword() {
        return ngword;
    }

    /**
     * NGワードを発言した人に対して実行するアクション<br/>
     *  mask = マスクするのみ<br/>
     *  kick = マスクしてチャンネルからキックする<br/>
     *  ban = マスクしてチャンネルからBANする
     * @return ngwordActionを返す
     */
    public NGWordAction getNgwordAction() {
        return ngwordAction;
    }

    /**
     * コンパイルされたNGワード
     * @return ngwordCompiledを返す
     */
    public List<Pattern> getNgwordCompiled() {
        return ngwordCompiled;
    }

    /**
     * ブロードキャストチャンネルの発言内容を、dynmapに送信するかどうか。<br/>
     * dynmapがロードされていない場合は、この設定は無視される（false扱い）。
     * @return sendBroadcastChannelChatToDynmapを返す
     */
    public boolean isSendBroadcastChannelChatToDynmap() {
        return sendBroadcastChannelChatToDynmap;
    }

    /**
     * dynmapへ送信するときに、チャンネルのフォーマットを反映して送信するかどうか。
     * @return sendFormattedMessageToDynmapを返す
     */
    public boolean isSendFormattedMessageToDynmap() {
        return sendFormattedMessageToDynmap;
    }

    /**
     * dynmapのWebUIから発言された発言内容を表示するチャンネル。
     * @return dynmapChannel dynmapの発言を表示するチャンネル名を返す
     */
    public String getDynmapChannel() {
        return dynmapChannel;
    }

    /**
     * 通常チャット（非チャンネルチャット）の装飾を、LunaChatから行うかどうか
     * @return enableNormalChatMessageFormatを返す
     */
    public boolean isEnableNormalChatMessageFormat() {
        return enableNormalChatMessageFormat;
    }

    /**
     * 通常チャットの装飾フォーマット
     * @return normalChatMessageFormatを返す
     */
    public String getNormalChatMessageFormat() {
        return normalChatMessageFormat;
    }

    /**
     * Japanize変換のタイプ<br/>
     *  none = 日本語変換をしない<br/>
     *  kana = カナ変換のみする<br/>
     *  googleime = カナ変換後、GoogleIMEで漢字変換する
     * @return japanizeTypeを返す
     */
    public JapanizeType getJapanizeType() {
        return japanizeType;
    }

    /**
     * Japanize変換の1行表示と2行表示の切り替え<br/>
     *  1 = 1行表示<br/>
     *  2 = 2行表示<br/>
     * @return japanizeDisplayLineを返す
     */
    public int getJapanizeDisplayLine() {
        return japanizeDisplayLine;
    }

    /**
     * Japanize変換の1行表示時のフォーマット
     * @return japanizeLine1Formatを返す
     */
    public String getJapanizeLine1Format() {
        return japanizeLine1Format;
    }

    /**
     * Japanize変換の2行表示時の2行目のフォーマット
     * @return japanizeLine2Formatを返す
     */
    public String getJapanizeLine2Format() {
        return japanizeLine2Format;
    }

    /**
     * 発言に含まれているプレイヤー名を、Japanize変換から除外するかどうか
     * @return japanizeIgnorePlayerName
     */
    public boolean isJapanizeIgnorePlayerName() {
        return japanizeIgnorePlayerName;
    }

    /**
     * ノンジャパナイズマーカー これが発言の頭に入っている場合は、一時的にjapanizeを実行しない
     * @return noneJapanizeMarkerを返す
     */
    public String getNoneJapanizeMarker() {
        return noneJapanizeMarker;
    }

    /**
     * プレイヤーのJapanize変換を、デフォルトでオンにするかオフにするかを設定する。
     * @return japanizePlayerDefault
     */
    public boolean isJapanizePlayerDefault() {
        return japanizePlayerDefault;
    }

    /**
     * 通常チャットで、JapanizeDisplayLine=2のとき、Japanize変換したあと表示するまでのウェイト(tick)
     * @return japanizeWaitを返す
     */
    public int getJapanizeWait() {
        return japanizeWait;
    }

    /**
     * 通常チャットで、カラーコードを使用可能にするかどうか
     * @return enableNormalChatColorCodeを返す
     */
    public boolean isEnableNormalChatColorCode() {
        return enableNormalChatColorCode;
    }

    /**
     * 通常チャットを、クリック可能にするかどうか
     * @return enableNormalChatClickable
     */
    public boolean isEnableNormalChatClickable() {
        return enableNormalChatClickable;
    }

    /**
     * 通常チャットを、コンソールに表示するかどうか
     * @return displayNormalChatOnConsole
     */
    public boolean isDisplayNormalChatOnConsole() {
        return displayNormalChatOnConsole;
    }

    /**
     * Bungeeパススルーモードかどうかを返す
     * @return bungeePassThroughMode
     */
    public boolean isBungeePassThroughMode() {
        return bungeePassThroughMode;
    }

    /**
     * 指定された文字列から、対応するEventPriorityを返す。
     * @param value 文字列
     * @param def デフォルト
     * @return EventPriority
     */
    private static EventPriority getEventPriority(String value, EventPriority def) {

        if ( value == null ) return def;

        if ( value.equalsIgnoreCase("LOWEST") ) {
            return EventPriority.LOWEST;
        } else if ( value.equalsIgnoreCase("LOW") ) {
            return EventPriority.LOW;
        } else if ( value.equalsIgnoreCase("NORMAL") ) {
            return EventPriority.NORMAL;
        } else if ( value.equalsIgnoreCase("HIGH") ) {
            return EventPriority.HIGH;
        } else if ( value.equalsIgnoreCase("HIGHEST") ) {
            return EventPriority.HIGHEST;
        }

        return def;
    }
}
