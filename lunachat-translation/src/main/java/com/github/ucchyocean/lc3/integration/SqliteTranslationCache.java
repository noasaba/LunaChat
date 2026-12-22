package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lunachat.core.translation.TranslationCache;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** SQLite-backed cache local to one Paper server. */
public final class SqliteTranslationCache implements TranslationCache {
    private static final String COLUMNS = "source_text, source_language, target_language, provider, model, prompt_version";
    private final Connection connection;
    private final int maximumSize;
    private final int queryTimeoutSeconds;

    public SqliteTranslationCache(File file, int maximumSize) throws SQLException {
        this(file, maximumSize, 2000);
    }

    public SqliteTranslationCache(File file, int maximumSize, int operationTimeoutMillis) throws SQLException {
        if (maximumSize < 0) throw new IllegalArgumentException("maximumSize must be >= 0");
        if (operationTimeoutMillis < 1) throw new IllegalArgumentException("operationTimeoutMillis must be positive");
        File parent = file.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new SQLException("Could not create translation cache directory");
        }
        this.maximumSize = maximumSize;
        this.queryTimeoutSeconds = Math.max(1, 1 + (operationTimeoutMillis - 1) / 1000);
        try {
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection("jdbc:sqlite:" + file.getAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout = " + operationTimeoutMillis);
                statement.setQueryTimeout(queryTimeoutSeconds);
                statement.execute("PRAGMA journal_mode = WAL");
                statement.setQueryTimeout(queryTimeoutSeconds);
                statement.execute("PRAGMA synchronous = NORMAL");
                statement.setQueryTimeout(queryTimeoutSeconds);
                statement.execute("CREATE TABLE IF NOT EXISTS translation_cache ("
                        + "source_text TEXT NOT NULL, source_language TEXT NOT NULL, target_language TEXT NOT NULL, "
                        + "provider TEXT NOT NULL, model TEXT NOT NULL, prompt_version TEXT NOT NULL, "
                        + "translated_text TEXT NOT NULL, stored_at_ms INTEGER NOT NULL, "
                        + "matching_successes INTEGER NOT NULL DEFAULT 1, "
                        + "PRIMARY KEY (" + COLUMNS + "))");
                ensureMatchingSuccessesColumn(statement);
                statement.setQueryTimeout(queryTimeoutSeconds);
                statement.execute("CREATE INDEX IF NOT EXISTS translation_cache_age "
                        + "ON translation_cache (stored_at_ms)");
            }
            evictOverflow();
        } catch (ClassNotFoundException | SQLException failure) {
            throw new SQLException("Could not initialize translation cache database", failure);
        }
    }

    @Override
    public synchronized Entry get(Key key) {
        String sql = "SELECT translated_text, stored_at_ms, matching_successes FROM translation_cache WHERE " + predicates();
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(queryTimeoutSeconds);
            bindKey(query, key);
            try (ResultSet result = query.executeQuery()) {
                return result.next() ? new Entry(result.getString(1), result.getLong(2), result.getInt(3)) : null;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not read translation cache", failure);
        }
    }

    @Override
    public synchronized void put(Key key, String translatedText, long storedAtMillis) {
        String sql = "INSERT INTO translation_cache (" + COLUMNS
                + ", translated_text, stored_at_ms, matching_successes) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1) "
                + "ON CONFLICT (" + COLUMNS + ") DO UPDATE SET "
                + "matching_successes = CASE WHEN translation_cache.translated_text = excluded.translated_text "
                + "THEN translation_cache.matching_successes + 1 ELSE 1 END, "
                + "translated_text = excluded.translated_text, stored_at_ms = excluded.stored_at_ms";
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setQueryTimeout(queryTimeoutSeconds);
            bindKey(insert, key);
            insert.setString(7, translatedText);
            insert.setLong(8, storedAtMillis);
            insert.executeUpdate();
            evictOverflow();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not write translation cache", failure);
        }
    }

    @Override
    public synchronized void remove(Key key) {
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM translation_cache WHERE " + predicates())) {
            delete.setQueryTimeout(queryTimeoutSeconds);
            bindKey(delete, key);
            delete.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not remove translation cache entry", failure);
        }
    }

    @Override
    public synchronized boolean removeIfUnchanged(Key key, Entry expected) {
        String sql = "DELETE FROM translation_cache WHERE " + predicates()
                + " AND translated_text = ? AND stored_at_ms = ? AND matching_successes = ?";
        try (PreparedStatement delete = connection.prepareStatement(sql)) {
            delete.setQueryTimeout(queryTimeoutSeconds);
            bindKey(delete, key);
            delete.setString(7, expected.translatedText());
            delete.setLong(8, expected.storedAtMillis());
            delete.setInt(9, expected.matchingSuccesses());
            return delete.executeUpdate() == 1;
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not conditionally remove translation cache entry", failure);
        }
    }

    @Override
    public synchronized int purgeExpired(long cutoffMillis, int limit) {
        if (limit < 1) return 0;
        String sql = "DELETE FROM translation_cache WHERE rowid IN ("
                + "SELECT rowid FROM translation_cache WHERE stored_at_ms < ? "
                + "ORDER BY stored_at_ms ASC, rowid ASC LIMIT ?)";
        try (PreparedStatement purge = connection.prepareStatement(sql)) {
            purge.setQueryTimeout(queryTimeoutSeconds);
            purge.setLong(1, cutoffMillis);
            purge.setInt(2, limit);
            return purge.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not purge expired translation cache entries", failure);
        }
    }

    private static String predicates() {
        return "source_text = ? AND source_language = ? AND target_language = ? AND provider = ? AND model = ? AND prompt_version = ?";
    }

    private static void ensureMatchingSuccessesColumn(Statement statement) throws SQLException {
        boolean present = false;
        try (ResultSet columns = statement.executeQuery("PRAGMA table_info(translation_cache)")) {
            while (columns.next()) {
                if ("matching_successes".equalsIgnoreCase(columns.getString("name"))) {
                    present = true;
                    break;
                }
            }
        }
        if (!present) {
            // Existing results represent only one observation and must be reconfirmed.
            statement.execute("ALTER TABLE translation_cache ADD COLUMN matching_successes INTEGER NOT NULL DEFAULT 1");
        }
    }

    private static void bindKey(PreparedStatement statement, Key key) throws SQLException {
        statement.setString(1, key.text());
        statement.setString(2, key.source());
        statement.setString(3, key.target());
        statement.setString(4, key.provider());
        statement.setString(5, key.model());
        statement.setString(6, key.promptVersion());
    }

    private void evictOverflow() throws SQLException {
        if (maximumSize == 0) return;
        try (PreparedStatement evict = connection.prepareStatement(
                "DELETE FROM translation_cache WHERE rowid NOT IN "
                        + "(SELECT rowid FROM translation_cache ORDER BY stored_at_ms DESC, rowid DESC LIMIT ?)")) {
            evict.setQueryTimeout(queryTimeoutSeconds);
            evict.setInt(1, maximumSize);
            evict.executeUpdate();
        }
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not close translation cache database", failure);
        }
    }
}
