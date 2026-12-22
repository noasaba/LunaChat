package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.core.translation.TranslationCache;
import org.mariadb.jdbc.MariaDbPoolDataSource;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/** Shared MySQL/MariaDB-backed translation cache for Paper servers. */
public final class MySqlTranslationCache implements TranslationCache {
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,63}");

    private final MariaDbPoolDataSource pool;
    private final String tableName;
    private final int maximumSize;
    private final int queryTimeoutSeconds;

    public MySqlTranslationCache(String jdbcUrl, String username, String password, String tableName,
            int maximumSize, int poolSize) throws SQLException {
        this(jdbcUrl, username, password, tableName, maximumSize, poolSize, 2000);
    }

    public MySqlTranslationCache(String jdbcUrl, String username, String password, String tableName,
            int maximumSize, int poolSize, int operationTimeoutMillis) throws SQLException {
        if (maximumSize < 0) throw new IllegalArgumentException("maximumSize must be >= 0");
        if (poolSize < 1 || poolSize > 64) throw new IllegalArgumentException("poolSize must be between 1 and 64");
        if (operationTimeoutMillis < 1) throw new IllegalArgumentException("operationTimeoutMillis must be positive");
        this.tableName = validateTableName(tableName);
        String validatedUrl = buildConnectionUrl(jdbcUrl, poolSize, operationTimeoutMillis);
        String validatedUsername = requireNonBlank(username, "username");
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("MySQL/MariaDB cache password environment variable is empty");
        }
        this.maximumSize = maximumSize;
        this.queryTimeoutSeconds = Math.max(1, 1 + (operationTimeoutMillis - 1) / 1000);
        this.pool = new MariaDbPoolDataSource();
        try {
            pool.setUrl(validatedUrl);
            pool.setUser(validatedUsername);
            pool.setPassword(password);
            initializeSchema();
            evictOverflow();
        } catch (SQLException failure) {
            pool.close();
            throw new SQLException("Could not initialize MySQL/MariaDB translation cache", failure);
        }
    }

    @Override
    public Entry get(Key key) {
        String sql = "SELECT translated_text, stored_at_ms, matching_successes FROM `" + tableName
                + "` WHERE cache_key = ?";
        try (Connection connection = pool.getConnection();
                PreparedStatement query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(queryTimeoutSeconds);
            query.setString(1, cacheKey(key));
            try (ResultSet result = query.executeQuery()) {
                return result.next()
                        ? new Entry(result.getString(1), result.getLong(2), result.getInt(3)) : null;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not read translation cache", failure);
        }
    }

    @Override
    public void put(Key key, String translatedText, long storedAtMillis) {
        String sql = "INSERT INTO `" + tableName
                + "` (cache_key, translated_text, stored_at_ms, matching_successes) VALUES (?, ?, ?, 1) "
                + "ON DUPLICATE KEY UPDATE matching_successes = IF("
                + "CAST(translated_text AS BINARY) = CAST(? AS BINARY), matching_successes + 1, 1), "
                + "translated_text = ?, stored_at_ms = ?";
        try (Connection connection = pool.getConnection();
                PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setQueryTimeout(queryTimeoutSeconds);
            insert.setString(1, cacheKey(key));
            insert.setString(2, translatedText);
            insert.setLong(3, storedAtMillis);
            insert.setString(4, translatedText);
            insert.setString(5, translatedText);
            insert.setLong(6, storedAtMillis);
            insert.executeUpdate();
            evictOverflow(connection);
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not write translation cache", failure);
        }
    }

    @Override
    public void remove(Key key) {
        try (Connection connection = pool.getConnection();
                PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM `" + tableName + "` WHERE cache_key = ?")) {
            delete.setQueryTimeout(queryTimeoutSeconds);
            delete.setString(1, cacheKey(key));
            delete.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not remove translation cache entry", failure);
        }
    }

    @Override
    public boolean removeIfUnchanged(Key key, Entry expected) {
        String sql = "DELETE FROM `" + tableName + "` WHERE cache_key = ?"
                + " AND CAST(translated_text AS BINARY) = CAST(? AS BINARY)"
                + " AND stored_at_ms = ? AND matching_successes = ?";
        try (Connection connection = pool.getConnection();
                PreparedStatement delete = connection.prepareStatement(sql)) {
            delete.setQueryTimeout(queryTimeoutSeconds);
            delete.setString(1, cacheKey(key));
            delete.setString(2, expected.translatedText());
            delete.setLong(3, expected.storedAtMillis());
            delete.setInt(4, expected.matchingSuccesses());
            return delete.executeUpdate() == 1;
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not conditionally remove translation cache entry", failure);
        }
    }

    @Override
    public int purgeExpired(long cutoffMillis, int limit) {
        if (limit < 1) return 0;
        String sql = "DELETE FROM `" + tableName
                + "` WHERE stored_at_ms < ? ORDER BY stored_at_ms ASC LIMIT ?";
        try (Connection connection = pool.getConnection();
                PreparedStatement purge = connection.prepareStatement(sql)) {
            purge.setQueryTimeout(queryTimeoutSeconds);
            purge.setLong(1, cutoffMillis);
            purge.setInt(2, limit);
            return purge.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not purge expired translation cache entries", failure);
        }
    }

    private void initializeSchema() throws SQLException {
        String create = "CREATE TABLE IF NOT EXISTS `" + tableName + "` ("
                + "cache_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, "
                + "translated_text LONGTEXT NOT NULL, stored_at_ms BIGINT NOT NULL, "
                + "matching_successes INT NOT NULL DEFAULT 1, PRIMARY KEY (cache_key), "
                + "KEY translation_cache_age (stored_at_ms)) ENGINE=InnoDB "
                + "DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci";
        try (Connection connection = pool.getConnection(); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(queryTimeoutSeconds);
            statement.execute(create);
            ensureMatchingSuccessesColumn(connection, tableName, queryTimeoutSeconds);
        }
    }

    public static void ensureMatchingSuccessesColumn(Connection connection, String tableName) throws SQLException {
        ensureMatchingSuccessesColumn(connection, tableName, 2);
    }

    private static void ensureMatchingSuccessesColumn(Connection connection, String tableName,
            int queryTimeoutSeconds) throws SQLException {
        boolean present = false;
        try (PreparedStatement columns = connection.prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE() "
                        + "AND table_name = ? AND column_name = 'matching_successes'")) {
            columns.setQueryTimeout(queryTimeoutSeconds);
            columns.setString(1, tableName);
            try (ResultSet result = columns.executeQuery()) {
                present = result.next();
            }
        }
        if (!present) {
            // Existing entries are only one successful observation and must be reconfirmed.
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(queryTimeoutSeconds);
                statement.execute("ALTER TABLE `" + tableName
                        + "` ADD COLUMN matching_successes INT NOT NULL DEFAULT 1");
            } catch (SQLException migrationFailure) {
                try {
                    if (hasMatchingSuccessesColumn(connection, tableName, queryTimeoutSeconds)) return;
                } catch (SQLException verificationFailure) {
                    migrationFailure.addSuppressed(verificationFailure);
                }
                throw migrationFailure;
            }
        }
    }

    private static boolean hasMatchingSuccessesColumn(Connection connection, String tableName,
            int queryTimeoutSeconds) throws SQLException {
        try (PreparedStatement columns = connection.prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE() "
                        + "AND table_name = ? AND column_name = 'matching_successes'")) {
            columns.setQueryTimeout(queryTimeoutSeconds);
            columns.setString(1, tableName);
            try (ResultSet result = columns.executeQuery()) {
                return result.next();
            }
        }
    }

    private void evictOverflow() throws SQLException {
        if (maximumSize == 0) return;
        try (Connection connection = pool.getConnection()) {
            evictOverflow(connection);
        }
    }

    private void evictOverflow(Connection connection) throws SQLException {
        if (maximumSize == 0) return;
        try (PreparedStatement evict = connection.prepareStatement(
                "DELETE FROM `" + tableName + "` ORDER BY stored_at_ms ASC LIMIT ?")) {
            evict.setQueryTimeout(queryTimeoutSeconds);
            // Keep the newest maximumSize entries by deleting only the excess oldest rows.
            try (Statement count = connection.createStatement()) {
                count.setQueryTimeout(queryTimeoutSeconds);
                try (ResultSet rows = count.executeQuery("SELECT COUNT(*) FROM `" + tableName + "`")) {
                    if (!rows.next()) return;
                    long total = rows.getLong(1);
                    long excess = total - maximumSize;
                    if (excess <= 0) return;
                    evict.setLong(1, excess);
                    evict.executeUpdate();
                }
            }
        }
    }

    private static String validateTableName(String tableName) {
        String value = tableName == null ? "" : tableName.trim();
        if (!TABLE_NAME.matcher(value).matches()) {
            throw new IllegalArgumentException("MySQL translation cache table-name must be a simple identifier");
        }
        return value;
    }

    private static String buildConnectionUrl(String jdbcUrl, int poolSize) {
        return buildConnectionUrl(jdbcUrl, poolSize, 2000);
    }

    public static String buildConnectionUrl(String jdbcUrl, int poolSize, int operationTimeoutMillis) {
        String url = jdbcUrl == null ? "" : jdbcUrl.trim();
        if (!url.regionMatches(true, 0, "jdbc:mariadb://", 0, "jdbc:mariadb://".length())) {
            throw new IllegalArgumentException("MySQL/MariaDB cache jdbc-url must use jdbc:mariadb://");
        }
        if (poolSize < 1 || poolSize > 64) throw new IllegalArgumentException("poolSize must be between 1 and 64");
        if (operationTimeoutMillis < 1) throw new IllegalArgumentException("operationTimeoutMillis must be positive");
        rejectCredentialOptions(url);
        rejectAuthorityUserInfo(url);
        url = boundedTimeoutOption(url, "connectTimeout", operationTimeoutMillis);
        url = boundedTimeoutOption(url, "socketTimeout", operationTimeoutMillis);
        String separator = !url.contains("?") ? "?"
                : (url.endsWith("?") || url.endsWith("&") ? "" : "&");
        return url + separator + "maxPoolSize=" + poolSize + "&minPoolSize=1&registerJmxPool=false";
    }

    private static String boundedTimeoutOption(String url, String name, int timeoutMillis) {
        int queryStart = url.indexOf('?');
        String prefix = queryStart < 0 ? url : url.substring(0, queryStart);
        String query = queryStart < 0 ? "" : url.substring(queryStart + 1);
        java.util.ArrayList<String> parameters = new java.util.ArrayList<>();
        if (!query.isEmpty()) java.util.Collections.addAll(parameters, query.split("&", -1));
        int match = -1;
        int boundedTimeout = timeoutMillis;
        for (int index = 0; index < parameters.size(); index++) {
            String[] parts = parameters.get(index).split("=", 2);
            if (!parts[0].equalsIgnoreCase(name)) continue;
            if (match >= 0) throw new IllegalArgumentException("Duplicate JDBC " + name + " option");
            match = index;
            int configuredTimeout;
            try {
                configuredTimeout = Integer.parseInt(parts.length == 1 ? "" : parts[1]);
            } catch (NumberFormatException invalid) {
                throw new IllegalArgumentException("JDBC " + name + " must be a millisecond value", invalid);
            }
            if (configuredTimeout < 0) {
                throw new IllegalArgumentException("JDBC " + name + " must not be negative");
            }
            boundedTimeout = configuredTimeout == 0 ? timeoutMillis : Math.min(configuredTimeout, timeoutMillis);
        }
        String option = name + "=" + boundedTimeout;
        if (match >= 0) parameters.set(match, option);
        else parameters.add(option);
        return prefix + "?" + String.join("&", parameters);
    }

    private static String requireNonBlank(String value, String setting) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("MySQL/MariaDB cache " + setting + " is blank");
        }
        return value;
    }

    private static void rejectCredentialOptions(String jdbcUrl) {
        int queryStart = jdbcUrl.indexOf('?');
        if (queryStart < 0 || queryStart == jdbcUrl.length() - 1) return;
        for (String parameter : jdbcUrl.substring(queryStart + 1).split("&")) {
            String name = parameter.split("=", 2)[0].toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
            boolean credential = name.equals("user") || name.equals("username")
                    || name.contains("key") || name.contains("token") || name.contains("secret")
                    || name.contains("password") || name.contains("credential") || name.contains("auth")
                    || name.contains("signature");
            boolean poolSetting = name.equals("maxpoolsize") || name.equals("minpoolsize")
                    || name.equals("registerjmxpool");
            if (credential || poolSetting) {
                throw new IllegalArgumentException("Do not put credentials or pool options in jdbc-url");
            }
        }
    }

    private static void rejectAuthorityUserInfo(String jdbcUrl) {
        try {
            java.net.URI uri = java.net.URI.create(jdbcUrl.substring("jdbc:".length()));
            if (uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException("Do not put credentials in jdbc-url authority userinfo");
            }
        } catch (IllegalArgumentException invalid) {
            if (invalid.getMessage() != null && invalid.getMessage().contains("credentials")) throw invalid;
            throw new IllegalArgumentException("MySQL/MariaDB cache jdbc-url is invalid", invalid);
        }
    }

    private static String cacheKey(Key key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            update(digest, key.text());
            update(digest, key.source());
            update(digest, key.target());
            update(digest, key.provider());
            update(digest, key.model());
            update(digest, key.promptVersion());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    @Override
    public void close() {
        pool.close();
    }
}
