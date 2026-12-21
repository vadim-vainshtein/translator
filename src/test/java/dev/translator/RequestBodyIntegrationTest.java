package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Nonblocking request-body admission, size limits, and deadlines. */
class RequestBodyIntegrationTest extends IntegrationTestSupport {
    @Test
    void slowPublicUploadsDoNotHoldWorkersAndExpireAtTheBodyDeadline() throws Exception {
        try (var first =
                        RawHttpTestClient.partial(
                                port, "/v1/auth/login", "Content-Length: 1024\r\n");
                var second =
                        RawHttpTestClient.partial(
                                port, "/v1/auth/login", "Content-Length: 1024\r\n")) {
            // This server has only two workers, both of which the old blocking filter exhausted.
            var response =
                    http.send(
                            HttpRequest.newBuilder(
                                            URI.create("http://127.0.0.1:" + port + "/v1/models"))
                                    .timeout(Duration.ofSeconds(2))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(RawHttpTestClient.statusLine(first)).contains("408");
            assertThat(RawHttpTestClient.statusLine(second)).contains("408");
        }
        assertThat(auth("login", credentials("missing", "correct horse battery")).statusCode())
                .isEqualTo(401);
    }

    @Test
    void protectedIncompleteBodiesAreRejectedBeforeReadAndDeclaredOversizeIsImmediate()
            throws Exception {
        try (var unauthorized =
                RawHttpTestClient.partial(port, "/v1/translations", "Content-Length: 1024\r\n")) {
            assertThat(RawHttpTestClient.statusLine(unauthorized)).contains("401");
        }
        try (var oversized =
                RawHttpTestClient.partial(port, "/v1/auth/login", "Content-Length: 1000000\r\n")) {
            assertThat(RawHttpTestClient.statusLine(oversized)).contains("413");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_rate_limit", Integer.class))
                .isZero();
    }

    @Test
    void chunkedBodiesStillEnforceTheByteLimit() throws Exception {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(4000);
            byte[] body =
                    "x"
                            .repeat(properties.limits().maxRequestBytes() + 1)
                            .getBytes(StandardCharsets.US_ASCII);
            var stream = socket.getOutputStream();
            stream.write(
                    ("POST /v1/auth/login HTTP/1.1\r\nHost: localhost\r\nContent-Type: "
                                    + "application/json\r\nTransfer-Encoding: chunked\r\n\r\n"
                                    + Integer.toHexString(body.length)
                                    + "\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
            stream.write(body);
            stream.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            stream.flush();
            assertThat(RawHttpTestClient.statusLine(socket)).contains("413");
        }
    }

    @Test
    void uploadCapacityIsBoundedAndPermitsRecoverAfterDisconnect() throws Exception {
        try (var first =
                        RawHttpTestClient.partial(
                                port, "/v1/auth/login", "Content-Length: 1024\r\n");
                var second =
                        RawHttpTestClient.partial(
                                port, "/v1/auth/login", "Content-Length: 1024\r\n")) {
            Thread.sleep(100);
            var rejected = auth("login", credentials("missing", "correct horse battery"));
            assertThat(rejected.statusCode()).isEqualTo(503);
            assertThat(rejected.body()).contains("UPLOAD_CAPACITY");
        }
        // The close/error callbacks release slots; retry only while those callbacks finish.
        HttpResponse<String> recovered = null;
        for (int i = 0; i < 40; i++) {
            recovered = auth("login", credentials("missing", "correct horse battery"));
            if (recovered.statusCode() != 503) {
                break;
            }
            Thread.sleep(25);
        }
        assertThat(recovered.statusCode()).isEqualTo(401);
    }

    @Test
    void uploadDeadlineIsAbsoluteEvenWhenBytesKeepArriving() throws Exception {
        try (var socket =
                        RawHttpTestClient.partial(
                                port, "/v1/auth/login", "Content-Length: 1024\r\n");
                var reader = Executors.newVirtualThreadPerTaskExecutor()) {
            var response = reader.submit(() -> RawHttpTestClient.statusLine(socket));
            long start = System.nanoTime();
            for (int i = 0; i < 30 && !response.isDone(); i++) {
                try {
                    socket.getOutputStream().write(' ');
                    socket.getOutputStream().flush();
                } catch (IOException closed) {
                    break;
                }
                Thread.sleep(100);
            }
            assertThat(response.get(1, TimeUnit.SECONDS)).contains("408");
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isLessThan(Duration.ofSeconds(3));
        }
    }

    @Test
    void normalAsyncUploadsKeepTheirConnectionReusable() throws Exception {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(4000);
            String authorization = validToken("keepalive");
            var input = new BufferedInputStream(socket.getInputStream());
            for (int i = 0; i < 2; i++) {
                RawHttpTestClient.sendTranslation(socket, authorization, request());
                RawHttpTestClient.assertSuccessfulResponse(input);
            }
            assertThat(providerCalls.get()).isEqualTo(2);
        }
    }

    @Test
    void slowTranslationUploadsDoNotTakeSignInCapacity() throws Exception {
        String authorization = "Authorization: Bearer " + validToken("alice") + "\r\n";
        try (var first =
                        RawHttpTestClient.partial(
                                port,
                                "/v1/translations",
                                authorization + "Content-Length: 1024\r\n");
                var second =
                        RawHttpTestClient.partial(
                                port,
                                "/v1/translations",
                                authorization + "Content-Length: 1024\r\n")) {
            Thread.sleep(100);
            var rejected = post(validToken("bob"), request());
            assertThat(rejected.statusCode()).isEqualTo(503);
            assertThat(rejected.body()).contains("UPLOAD_CAPACITY");

            var signIn = auth("login", credentials("missing", "correct horse battery"));
            assertThat(signIn.statusCode()).isEqualTo(401);
        }
    }
}
