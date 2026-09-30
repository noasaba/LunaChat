package com.github.ucchyocean.lunachat.api;

import java.util.concurrent.CompletionStage;

/** Authority message observation and idempotent external publication. */
public interface MessageGateway {
    Subscription observeAcceptedMessages(AcceptedMessageListener listener);
    CompletionStage<ExternalPublishResult> publishExternal(ExternalMessageRequest request);

    /**
     * Publishes an external message with an explicit source-language mapping
     * supplied by its bridge (for example a Discord channel mapping).
     * Blank or unsupported values are treated as untranslated. Existing
     * implementations remain compatible and may ignore this optional metadata.
     */
    default CompletionStage<ExternalPublishResult> publishExternal(
            ExternalMessageRequest request, String sourceLanguage) {
        return publishExternal(request);
    }
}
