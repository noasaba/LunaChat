package com.github.ucchyocean.lc3.integration;

import com.github.ucchyocean.lc3.LunaChatConfig;
import com.github.ucchyocean.lunachat.core.translation.LanguageTag;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/** Checks that a saved pre-translation config remains a safe, no-edit migration path. */
public class PreTranslationConfigMigrationTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void preTranslationConfigKeepsChatSettingsAndLeavesTranslationDisabled() throws Exception {
        File configFile = new File(temporary.getRoot(), "config.yml");
        String legacyConfig = """
                lang: ja
                enableChannelChat: true
                playerChatEventListenerPriority: HIGH
                globalMarker: '!'
                globalChannel: global
                forceJoinChannels: [global]
                maxPlayerNameLength: 32
                # This is deliberately an old installation config with no translation section.
                """;
        Files.writeString(configFile.toPath(), legacyConfig);

        LunaChatConfig config = new LunaChatConfig(temporary.getRoot(), new File(temporary.getRoot(), "missing.jar"));

        assertEquals("ja", config.getLang());
        assertEquals("global", config.getGlobalChannel());
        assertEquals(32, config.getMaxPlayerNameLength());
        assertEquals("standalone", config.getIntegrationRole());
        assertFalse("translation must stay opt-in when upgrading a legacy config", config.isTranslationEnabled());
        assertFalse("external translation must stay opt-in when upgrading a legacy config",
                config.isTranslationExternalEnabled());
        assertEquals(List.of(LanguageTag.of("en"), LanguageTag.of("ja")), config.getTranslationAllowedLanguages());
        assertEquals("loading must not rewrite the administrator's existing config", legacyConfig,
                Files.readString(configFile.toPath()));
    }
}
