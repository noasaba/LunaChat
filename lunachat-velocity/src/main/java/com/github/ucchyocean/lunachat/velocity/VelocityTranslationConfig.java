package com.github.ucchyocean.lunachat.velocity;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/** Creates a commented first-run config without ever storing provider credentials. */
final class VelocityTranslationConfig {
    private VelocityTranslationConfig() {}

    static Properties load(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve("translation.properties");
        if (!Files.exists(file)) {
            Path temporary = Files.createTempFile(directory, "translation-config-", ".tmp");
            try {
                Files.writeString(temporary, defaults(), StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, file);
                } catch (java.nio.file.FileAlreadyExistsException concurrentCreate) {
                    // Another startup created the same first-run file.
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        Properties values = new Properties();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            values.load(reader);
        }
        return values;
    }

    private static String defaults() {
        return "# LunaChat Velocity translation settings (credentials are read only from environment variables).\n"
                + "enabled=false\n"
                + "provider=gemini\n"
                + "model=gemini-3.5-flash-lite\n"
                + "allowed-languages=en,ja\n"
                + "timeout-ms=4000\n"
                + "maximum-output-tokens=512\n"
                + "maximum-message-length=512\n"
                + "executor.threads=2\n"
                + "executor.queue-capacity=128\n"
                + "executor.maximum-concurrent=4\n"
                + "limits.requests-per-minute=30\n"
                + "cache.storage=sqlite\n"
                + "cache.sqlite.file=translation-cache.db\n"
                + "cache.expire-after-days=-1\n"
                + "cache.maximum-text-length=128\n"
                + "cache.mysql.jdbc-url=\n"
                + "cache.mysql.username=\n"
                + "cache.mysql.password-env=LUNACHAT_TRANSLATION_DB_PASSWORD\n"
                + "cache.mysql.table=translation_cache\n"
                + "cache.mysql.pool-size=4\n"
                + "providers.deepl.key-env=LUNACHAT_TRANSLATION_DEEPL_API_KEY\n"
                + "providers.google.key-env=LUNACHAT_TRANSLATION_GOOGLE_API_KEY\n"
                + "providers.openai.key-env=LUNACHAT_TRANSLATION_OPENAI_API_KEY\n"
                + "providers.openai-compatible.key-env=LUNACHAT_TRANSLATION_COMPATIBLE_API_KEY\n"
                + "providers.openai-compatible.base-url=https://api.openai.com/v1/chat/completions\n"
                + "providers.openai-compatible.output-token-parameter=max_tokens\n"
                + "providers.gemini.key-env=LUNACHAT_TRANSLATION_GEMINI_API_KEY\n"
                + "providers.deepseek.key-env=LUNACHAT_TRANSLATION_DEEPSEEK_API_KEY\n"
                + "providers.ollama.base-url=http://localhost:11434/v1/chat/completions\n"
                + "# Available language examples: ko, zh-Hans, zh-Hant, fr, de, es, pt-BR, ru\n"
                + "# Add only languages you actually serve to allowed-languages to control API costs.\n";
    }
}
