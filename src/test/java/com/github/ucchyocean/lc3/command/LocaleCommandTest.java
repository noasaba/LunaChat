package com.github.ucchyocean.lc3.command;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class LocaleCommandTest {
    @Test
    public void preferenceFetchFailureReportsPaperLocaleWithoutClaimingVelocityLocale() {
        List<String> messages = LocaleCommand.preferenceFetchFailureMessages("ja_jp", "TIMEOUT");

        assertEquals(3, messages.size());
        assertTrue(messages.get(0).contains("Velocityに保存された翻訳言語を取得できませんでした"));
        assertTrue(messages.get(0).contains("status=TIMEOUT"));
        assertTrue(messages.get(1).contains("このPaperサーバーで観測したMinecraftクライアントlocale: §fja_jp"));
        assertTrue(messages.get(2).contains("Velocityのeffective localeや保存済み設定を示すものではありません"));
    }

    @Test
    public void preferenceFetchFailureUsesSafePlaceholdersForMissingValues() {
        List<String> messages = LocaleCommand.preferenceFetchFailureMessages(null, "§cInjected");

        assertTrue(messages.get(0).contains("status=UNKNOWN"));
        assertTrue(messages.get(1).endsWith("§f不明"));
        assertTrue(messages.get(2).contains("示すものではありません"));
    }
}
