package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;

import dev.translator.retention.RetentionService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.test.web.server.LocalManagementPort;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/** Browser security headers, support IDs, health probes, shared catalogs, and retention. */
class PlatformIntegrationTest extends IntegrationTestSupport {
    @Autowired HealthEndpointGroups healthGroups;

    @LocalManagementPort
    int managementPort;

    @Autowired RetentionService retention;

    @Test
    void browserPagesCarryARestrictiveContentSecurityPolicy() throws Exception {
        var page = http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(page.statusCode()).isEqualTo(200);
        var headers = page.headers();
        assertThat(headers.firstValue("Content-Security-Policy").orElseThrow())
                .contains("default-src 'none'", "script-src 'self'", "frame-ancestors 'none'");
        assertThat(headers.firstValue("Referrer-Policy").orElseThrow()).isEqualTo("no-referrer");
        assertThat(headers.firstValue("Permissions-Policy").orElseThrow()).contains("camera=()");
        assertThat(headers.firstValue("X-Content-Type-Options").orElseThrow()).isEqualTo("nosniff");
    }

    @Test
    void errorsCarryTheRequestIdThatAlsoIdentifiesTheResponse() throws Exception {
        var response = post(validToken("alice"), "{\"text\":\"\"}");

        assertThat(response.statusCode()).isEqualTo(400);
        String requestId = response.headers().firstValue("X-Request-Id").orElseThrow();
        assertThat(requestId).matches("[0-9a-f]{8}");
        assertThat(json.readTree(response.body()).path("requestId").asText()).isEqualTo(requestId);
    }

    @Test
    void readinessReportsTheDatabaseOnTheManagementPortOnly() throws Exception {
        var readiness = http.send(
                HttpRequest.newBuilder(
                                URI.create(
                                        "http://127.0.0.1:" + managementPort
                                                + "/actuator/health/readiness"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(readiness.statusCode()).isEqualTo(200);
        assertThat(readiness.body()).contains("UP");
        assertThat(healthGroups.get("readiness").isMember("db")).isTrue();

        var publicPort = http.send(
                HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(publicPort.statusCode()).isEqualTo(404);
    }

    @Test
    void clientsReceiveTheSuggestedLanguages() throws Exception {
        var languages = json.readTree(get(validToken("alice"), "/v1/languages").body());

        assertThat(languages.size()).isGreaterThan(30);
        assertThat(languages.get(0).path("code").asText()).isEqualTo("en");
        assertThat(languages.get(0).path("name").asText()).isEqualTo("Английский");
    }

    @Test
    void retentionRemovesOldRequestsButKeepsTheirCostInTheAccountTotal() throws Exception {
        String alice = validToken("alice");
        assertThat(post(alice, request()).statusCode()).isEqualTo(200);
        assertThat(post(alice, request()).statusCode()).isEqualTo(200);
        jdbc.update(
                "UPDATE translation_request SET completed_at = clock_timestamp() - interval '91 days'"
                        + " WHERE request_id = (SELECT request_id FROM translation_request LIMIT 1)");
        var before = json.readTree(get(alice, "/v1/translation-cost").body());

        retention.purge();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM translation_request", Long.class))
                .isEqualTo(1);
        var after = json.readTree(get(alice, "/v1/translation-cost").body());
        assertThat(after.path("totalCostUsd").decimalValue())
                .isEqualByComparingTo(before.path("totalCostUsd").decimalValue())
                .isEqualByComparingTo(new BigDecimal("0.000144"));
    }

    @Test
    void retentionRemovesLongEndedSessions() throws Exception {
        var ended = createUserAndLogin("alice");
        var active = login("alice", userPassword);
        assertThat(auth("logout", refreshBody(ended.path("refreshToken").asText())).statusCode())
                .isEqualTo(204);
        jdbc.update(
                "UPDATE auth_refresh_family SET revoked_at = clock_timestamp() - interval '8 days'"
                        + " WHERE revoked_at IS NOT NULL");

        retention.purge();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_refresh_family", Long.class))
                .isEqualTo(1);
        assertThat(auth("refresh", refreshBody(active.path("refreshToken").asText())).statusCode())
                .isEqualTo(200);
    }
}
