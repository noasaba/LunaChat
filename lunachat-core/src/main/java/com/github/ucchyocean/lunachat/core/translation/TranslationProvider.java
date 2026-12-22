package com.github.ucchyocean.lunachat.core.translation;

import java.util.concurrent.CompletionStage;

/** Provider-specific implementations translate one normalized request. */
@FunctionalInterface
public interface TranslationProvider {
    CompletionStage<String> translate(TranslationRequest request);
}
