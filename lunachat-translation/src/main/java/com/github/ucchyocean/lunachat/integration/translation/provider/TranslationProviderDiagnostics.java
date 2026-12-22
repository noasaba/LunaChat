package com.github.ucchyocean.lunachat.integration.translation.provider;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/** Safe provider-failure classification; never includes exception messages or response bodies. */
public final class TranslationProviderDiagnostics {
    private TranslationProviderDiagnostics() {}

    public static String safeFailureCode(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current instanceof AbstractHttpTranslationProvider.ProviderHttpException httpFailure) {
                StringBuilder code = new StringBuilder("HTTP_").append(httpFailure.statusCode());
                if (httpFailure.safeApiStatus() != null) code.append('_').append(httpFailure.safeApiStatus());
                httpFailure.safeDetails().stream().sorted().forEach(detail -> code.append('_').append(detail));
                return code.toString();
            }
            if (current instanceof HttpTimeoutException || current instanceof SocketTimeoutException
                    || current instanceof TimeoutException) return "TIMEOUT";
            if (current instanceof IOException) return "NETWORK_IO";
            if ((current instanceof CompletionException || current instanceof ExecutionException)
                    && current.getCause() != null && current.getCause() != current) {
                current = current.getCause();
                continue;
            }
            String name = current.getClass().getSimpleName();
            return name.matches("[A-Za-z0-9_]{1,64}") ? name : "PROVIDER_ERROR";
        }
        return "PROVIDER_ERROR";
    }
}
