package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.translator.api.ApiException;
import dev.translator.config.TranslatorProperties;
import dev.translator.translation.TranslationCommand;
import dev.translator.translation.TranslationProvider;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Per-account and deployment-wide admission limits. */
class QuotaIntegrationTest extends IntegrationTestSupport {
    @Test
    void rateLimitIsSharedByRequestsAndIsolatedBySubject() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(post(validToken("alice"), request()).statusCode()).isEqualTo(200);
        }
        var denied = post(validToken("alice"), request());
        assertThat(denied.statusCode()).isEqualTo(429);
        assertThat(denied.body()).contains("RATE_LIMIT");
        assertThat(post(validToken("bob"), request()).statusCode()).isEqualTo(200);
        assertThat(providerCalls.get()).isEqualTo(4);
    }

    @Test
    void failedProviderCallReleasesSlotButRetainsConservativeCharge() throws Exception {
        upstreamResponse.set("""
                {"status":"incomplete","output":[],"usage":{"input_tokens":100,"output_tokens":20}}
                """);
        String alice = validToken("alice");
        var response = post(alice, request());
        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.body()).contains("INCOMPLETE_TRANSLATION");
        var row =
                jdbc.queryForMap(
                        "SELECT status, charged_tokens, error_code, cost_usd FROM translation_request");
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat(((Number) row.get("charged_tokens")).longValue()).isGreaterThan(4096);
        assertThat(row.get("error_code")).isEqualTo("INCOMPLETE_TRANSLATION");
        var expected = new BigDecimal("0.000072");
        assertThat((BigDecimal) row.get("cost_usd")).isEqualByComparingTo(expected);
        var summary = json.readTree(get(alice, "/v1/translation-cost").body());
        assertThat(summary.path("totalCostUsd").decimalValue()).isEqualByComparingTo(expected);
        assertThat(summary.path("unpricedRequests").asLong()).isZero();
    }

    @Test
    void concurrentReservationsAreAtomicAndExpiredLeasesReleaseSlots() throws Exception {
        var command = new TranslationCommand("Hello", "en", "ru");
        var model = properties.models().get("translation-fast");
        var start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                results.add(
                        workers.submit(
                                () ->
                                        reserveAfter(
                                                start,
                                                "concurrent-account",
                                                model,
                                                command,
                                                "CONCURRENCY_LIMIT")));
            }
            start.countDown();
            assertThat(countAdmitted(results)).isEqualTo(2);
        }
        jdbc.update(
                "UPDATE translation_request SET lease_expires_at = "
                        + "clock_timestamp() - interval '1 second'");
        quota.reserve("concurrent-account", "translation-fast", model, command);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM translation_request WHERE status = 'EXPIRED'",
                                Integer.class))
                .isEqualTo(2);
    }

    @Test
    void enforcesDailyReservationBudgetAndPreservesAdmissionDay() {
        var command = new TranslationCommand("Hello", "en", "ru");
        var model = properties.models().get("translation-fast");
        UUID id = quota.reserve("daily-account", "translation-fast", model, command);
        jdbc.update(
                "UPDATE translation_request SET created_at = (date_trunc('day', "
                        + "clock_timestamp() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC') - interval '1 "
                        + "second' WHERE request_id = ?",
                id);
        // Simulate admission just before midnight: the daily counter moves with the request.
        jdbc.update("UPDATE quota_usage_day SET usage_day = usage_day - 1");
        var admittedAt =
                jdbc.queryForObject(
                        "SELECT created_at FROM translation_request WHERE request_id = ?",
                        OffsetDateTime.class,
                        id);
        quota.success(id, new TranslationProvider.ProviderResult("x", 100L, 20L), null);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT created_at FROM translation_request WHERE request_id = ?",
                                OffsetDateTime.class,
                                id))
                .isEqualTo(admittedAt);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT charged_tokens FROM translation_request WHERE request_id ="
                                        + " ?",
                                Long.class,
                                id))
                .isEqualTo(120);
        assertThat(chargedTokens("daily-account", -1)).isEqualTo(120);
        assertThat(chargedTokens("*", -1)).isEqualTo(120);
        assertThat(chargedTokens("daily-account", 0)).isZero();
        UUID today = quota.reserve("daily-account", "translation-fast", model, command);
        jdbc.update(
                "UPDATE quota_usage_day SET charged_tokens = ? "
                        + "WHERE scope = 'daily-account' "
                        + "AND usage_day = (clock_timestamp() AT TIME ZONE 'UTC')::date",
                properties.limits().dailyTokens());
        jdbc.update("UPDATE translation_request SET status = 'SUCCEEDED' WHERE request_id = ?", today);
        assertThatThrownBy(() -> quota.reserve("daily-account", "translation-fast", model, command))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        exception -> assertThat(exception.code()).isEqualTo("DAILY_QUOTA"));
    }

    @Test
    void globalBudgetCannotBeResetByRegisteringAnotherAccount() throws Exception {
        var first = createUserAndLogin("first");
        var second = createUserAndLogin("second");
        assertThat(post(first.path("accessToken").asText(), request()).statusCode()).isEqualTo(200);
        jdbc.update(
                "UPDATE quota_usage_day SET charged_tokens = ? WHERE scope = '*'",
                properties.limits().globalDailyTokens());
        var response = post(second.path("accessToken").asText(), request());
        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(response.body()).contains("GLOBAL_DAILY_QUOTA");
        assertThat(providerCalls.get()).isEqualTo(1);
        // Previous days do not consume today's shared budget.
        jdbc.update("UPDATE quota_usage_day SET usage_day = usage_day - 1");
        assertThat(post(second.path("accessToken").asText(), request()).statusCode())
                .isEqualTo(200);
    }

    @Test
    void globalConcurrencyIsAtomicAcrossDifferentAccountsAndRecoversExpiredLeases()
            throws Exception {
        var command = new TranslationCommand("Hello", "en", "ru");
        var model = properties.models().get("translation-fast");
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String account = "global-account-" + i;
                calls.add(
                        workers.submit(
                                () ->
                                        reserveAfter(
                                                start,
                                                account,
                                                model,
                                                command,
                                                "GLOBAL_CONCURRENCY_LIMIT")));
            }
            start.countDown();
            assertThat(countAdmitted(calls))
                    .isEqualTo(properties.limits().globalConcurrentRequests());
        }
        jdbc.update(
                "UPDATE translation_request SET lease_expires_at = "
                        + "clock_timestamp() - interval '1 second'");
        quota.reserve("new-account", "translation-fast", model, command);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM translation_request "
                                        + "WHERE lease_expires_at > clock_timestamp()",
                                Integer.class))
                .isEqualTo(1);
    }

    private long chargedTokens(String scope, int dayOffset) {
        var tokens =
                jdbc.queryForList(
                        "SELECT charged_tokens FROM quota_usage_day WHERE scope = ? "
                                + "AND usage_day = (clock_timestamp() AT TIME ZONE 'UTC')::date + ?",
                        Long.class,
                        scope,
                        dayOffset);
        return tokens.isEmpty() ? 0 : tokens.getFirst();
    }

    private boolean reserveAfter(
            CountDownLatch start,
            String account,
            TranslatorProperties.Model model,
            TranslationCommand command,
            String expectedDenial)
            throws Exception {
        start.await();
        try {
            quota.reserve(account, "translation-fast", model, command);
            return true;
        } catch (ApiException exception) {
            assertThat(exception.code()).isEqualTo(expectedDenial);
            return false;
        }
    }

    private int countAdmitted(List<Future<Boolean>> results) throws Exception {
        int admitted = 0;
        for (var result : results) {
            if (result.get(10, TimeUnit.SECONDS)) {
                admitted++;
            }
        }
        return admitted;
    }
}
