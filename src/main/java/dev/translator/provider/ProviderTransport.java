package dev.translator.provider;

import dev.translator.api.ApiException;

import org.springframework.http.HttpStatus;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Single-attempt HTTP exchange with a provider: no redirects, a bounded response body, and one
 * deadline that covers both the response headers and the body stream.
 */
final class ProviderTransport {
    private final HttpClient client;
    private final Duration timeout;
    private final int maxResponseBytes;
    private final Set<Integer> busyStatuses;

    ProviderTransport(Duration timeout, int maxResponseBytes, Set<Integer> busyStatuses) {
        this.timeout = timeout;
        this.maxResponseBytes = maxResponseBytes;
        this.busyStatuses = Set.copyOf(busyStatuses);
        client =
                HttpClient.newBuilder()
                        .connectTimeout(timeout)
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    static URI endpoint(URI baseUrl, String path) {
        String base = baseUrl.toString();
        return URI.create(base.endsWith("/") ? base + path : base + "/" + path);
    }

    HttpRequest.Builder request(URI endpoint) {
        return HttpRequest.newBuilder(endpoint).timeout(timeout);
    }

    byte[] exchange(HttpRequest request) {
        var response = send(request);
        requireSuccessfulResponse(response.statusCode());
        return response.body();
    }

    private HttpResponse<byte[]> send(HttpRequest request) {
        // Completion consumes the body, so the deadline also bounds stalled response streams.
        var pending =
                client.sendAsync(request, info -> new LimitedBodySubscriber(maxResponseBytes));
        try {
            return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            pending.cancel(true);
            throw timeoutFailure();
        } catch (InterruptedException exception) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw failure(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "REQUEST_INTERRUPTED",
                    "The translation request was interrupted.");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof HttpTimeoutException) {
                throw timeoutFailure();
            }
            throw failure(
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_ERROR",
                    "The translation provider could not complete the request.");
        }
    }

    private void requireSuccessfulResponse(int status) {
        if (busyStatuses.contains(status)) {
            throw failure(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "PROVIDER_BUSY",
                    "The translation provider is busy.");
        }
        if (status < 200 || status >= 300) {
            throw failure(
                    HttpStatus.BAD_GATEWAY,
                    "PROVIDER_ERROR",
                    "The translation provider rejected the request.");
        }
    }

    private ApiException timeoutFailure() {
        return failure(
                HttpStatus.GATEWAY_TIMEOUT,
                "PROVIDER_TIMEOUT",
                "The translation provider timed out.");
    }

    private ApiException failure(HttpStatus status, String code, String message) {
        return new ApiException(status, code, message);
    }
}
