package com.github.ucchyocean.lc3;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.junit.Assert.assertTrue;

/** Guards the temporary Japanize opt-in defaults in both config templates. */
public class JapanizeDefaultsTest {
    @Test public void languageTemplatesKeepJapanizeTemporarilyDisabledByDefault() throws IOException {
        assertTemporarilyDisabled("/config.yml", "temporarily disabled", "re-enable it");
        assertTemporarilyDisabled("/config_ja.yml", "一時的", "再有効化");
    }

    private static void assertTemporarilyDisabled(String resource, String temporaryComment,
            String enableComment) throws IOException {
        try (var stream = LunaChatBukkit.class.getResourceAsStream(resource)) {
            if (stream == null) throw new AssertionError("missing configuration template: " + resource);
            String config = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(resource + " must set japanizeType to none",
                    Pattern.compile("(?m)^japanizeType: none$").matcher(config).find());
            assertTrue(resource + " must disable Japanize for players by default",
                    Pattern.compile("(?m)^japanizePlayerDefault: false$").matcher(config).find());
            assertTrue(resource + " must explain the setting is temporary",
                    config.contains(temporaryComment));
            assertTrue(resource + " must explain how to re-enable Japanize",
                    config.contains(enableComment));
        }
    }
}
