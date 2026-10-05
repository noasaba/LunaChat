package com.github.ucchyocean.lunachat.velocity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VelocityTranslationConfigTest {
    @TempDir Path directory;

    @Test void firstRunConfigIsOptInUsesRpcCompatibleDeadlineAndDoesNotStoreSecrets() throws Exception {
        var values = VelocityTranslationConfig.load(directory);
        String contents = Files.readString(directory.resolve("translation.properties"));

        assertEquals("false", values.getProperty("enabled"));
        assertEquals("gemini-3.5-flash-lite", values.getProperty("model"));
        assertEquals("4000", values.getProperty("timeout-ms"));
        assertEquals("LUNACHAT_TRANSLATION_GEMINI_API_KEY", values.getProperty("providers.gemini.key-env"));
        assertTrue(contents.contains("credentials are read only from environment variables"));
        assertFalse(contents.contains("LUNACHAT_TRANSLATION_GEMINI_API_KEY="));
        assertFalse(contents.contains("providers.gemini.api-key="));
    }
}
