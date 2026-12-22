package com.github.ucchyocean.lunachat.api;

import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** Authority message observation and idempotent external publication. */
public interface MessageGateway {
    Subscription observeAcceptedMessages(AcceptedMessageListener listener);

    /**
     * Observes accepted messages with source language and any precomputed
     * translated variants. Older implementations preserve compatibility by
     * delivering the message with empty metadata.
     */
    default Subscription observeAcceptedMessageContexts(Consumer<AcceptedMessageContext> listener) {
        java.util.Objects.requireNonNull(listener, "listener");
        return observeAcceptedMessages(message -> listener.accept(new AcceptedMessageContext(message, "")));
    }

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
