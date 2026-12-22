package com.github.ucchyocean.lunachat.integration.translation.provider;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Set;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TranslationProviderDiagnosticsTest {
    @Test
    void reportsHttpStatusWithoutExposingProviderErrorBody() {
        var failure = new CompletionException(
                new AbstractHttpTranslationProvider.ProviderHttpException(429, null, Set.of()));

        assertEquals("HTTP_429", TranslationProviderDiagnostics.safeFailureCode(failure));
    }

    @Test
    void reportsOnlyAllowlistedStructuredApiDiagnostics() {
        String body = "{\"error\":{\"status\":\"INVALID_ARGUMENT\","
                + "\"message\":\"API key not valid. Please pass a valid API key. secret player text\","
                + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.BadRequest\","
                + "\"fieldViolations\":[{\"field\":\"generationConfig.thinkingConfig.thinkingLevel\","
                + "\"description\":\"secret key and player message must never appear\"}]},"
                + "{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
                + "\"reason\":\"UNRECOGNIZED_SECRET_REASON\",\"metadata\":{\"secret\":\"never emit\"}}]}}";
        var failure = new CompletionException(
                AbstractHttpTranslationProvider.ProviderHttpException.fromResponse(400, body));

        assertEquals("HTTP_400_INVALID_ARGUMENT_BadRequest_ErrorInfo_FIELD_THINKING_LEVEL_REASON_API_KEY_INVALID",
                TranslationProviderDiagnostics.safeFailureCode(failure));
    }

    @Test
    void ignoresUnrecognizedProviderErrorTextAndFields() {
        String body = "{\"error\":{\"status\":\"SECRET_VALUE\","
                + "\"message\":\"secret key and player message must never appear\","
                + "\"details\":[{\"fieldViolations\":[{\"field\":\"arbitrary-secret\"}]}]}}";
        var failure = AbstractHttpTranslationProvider.ProviderHttpException.fromResponse(400, body);

        assertEquals("HTTP_400", TranslationProviderDiagnostics.safeFailureCode(failure));
    }

    @Test
    void reportsOnlySafeCategoryForNetworkAndOtherFailures() {
        assertEquals("TIMEOUT", TranslationProviderDiagnostics.safeFailureCode(
                new SocketTimeoutException("contains-secret-and-user-text")));
        assertEquals("NETWORK_IO", TranslationProviderDiagnostics.safeFailureCode(
                new IOException("contains-secret-and-user-text")));
        assertEquals("IllegalStateException", TranslationProviderDiagnostics.safeFailureCode(
                new IllegalStateException("contains-secret-and-user-text")));
    }
}
