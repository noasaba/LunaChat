package com.github.ucchyocean.lunachat.velocity;

import com.github.ucchyocean.lunachat.core.translation.TranslationResult;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertTrue;

class VelocityTranslationRuntimeTest {
    @Test void authorityStatusCountsFallbackOutcomesWithoutIncludingMessageText() {
        VelocityTranslationRuntime runtime = VelocityTranslationRuntime.disabled();
        runtime.recordOutcome(TranslationResult.original("PRIVATE_SENTINEL",
                TranslationResult.Status.FALLBACK_RATE_LIMITED),
                LoggerFactory.getLogger(VelocityTranslationRuntimeTest.class));

        String status = runtime.status();
        assertTrue(status.contains("FALLBACK_RATE_LIMITED:1"));
        assertTrue(!status.contains("PRIVATE_SENTINEL"));
        runtime.close();
    }

    @Test void statusShowsSanitizedProviderFailureCodeAndActiveTimeout() {
        VelocityTranslationRuntime runtime = VelocityTranslationRuntime.disabled();
        runtime.recordProviderFailure(new IllegalStateException("PRIVATE_PROVIDER_BODY"));

        String status = runtime.status();
        assertTrue(status.contains("timeoutMs=2000"));
        assertTrue(status.contains("providerFailureCodes=[IllegalStateException:1]"));
        assertTrue(!status.contains("PRIVATE_PROVIDER_BODY"));
        runtime.close();
    }
}
