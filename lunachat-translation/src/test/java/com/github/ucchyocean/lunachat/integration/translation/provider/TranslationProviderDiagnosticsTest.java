package com.github.ucchyocean.lunachat.integration.translation.provider;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TranslationProviderDiagnosticsTest {
    @Test
    void reportsHttpStatusWithoutExposingProviderErrorBody() {
        var failure = new CompletionException(
                new AbstractHttpTranslationProvider.ProviderHttpException(429));

        assertEquals("HTTP_429", TranslationProviderDiagnostics.safeFailureCode(failure));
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
