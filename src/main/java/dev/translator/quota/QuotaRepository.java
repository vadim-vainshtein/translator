package dev.translator.quota;

import dev.translator.config.TranslatorProperties;
import dev.translator.translation.TranslationCommand;
import dev.translator.translation.TranslationPrompt;
import dev.translator.translation.TranslationProvider.ProviderResult;
import dev.translator.translation.TranslationProvider.ProviderUsage;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class QuotaRepository {
    private static final String GLOBAL_SCOPE = "*";

    private final JdbcTemplate jdbc;

    public QuotaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void lockAdmission(String account) {
        // Always lock deployment first, then account, across all application instances.
        jdbc.queryForObject(
                "SELECT singleton FROM quota_global WHERE singleton = 1 FOR UPDATE", Integer.class);
        jdbc.update(
                "INSERT INTO quota_account(account_id) VALUES (?) ON CONFLICT DO NOTHING", account);
        jdbc.queryForObject(
                "SELECT account_id FROM quota_account WHERE account_id = ? FOR UPDATE",
                String.class,
                account);
    }

    public OffsetDateTime now() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
    }

    public void expireLeases(String account, OffsetDateTime now) {
        jdbc.update(
                """
                UPDATE translation_request
                SET status = 'EXPIRED', completed_at = ?, error_code = 'LEASE_EXPIRED'
                WHERE account_id = ? AND status = 'RUNNING' AND lease_expires_at <= ?
                """,
                now,
                account,
                now);
    }

    public Usage accountUsage(String account, OffsetDateTime now, LocalDate day) {
        long recent = jdbc.queryForObject(
                """
                SELECT count(*) FROM translation_request
                WHERE account_id = ? AND created_at > ?
                """,
                Long.class,
                account,
                now.minusMinutes(1));
        long running = jdbc.queryForObject(
                """
                SELECT count(*) FROM translation_request
                WHERE account_id = ? AND status = 'RUNNING' AND lease_expires_at > ?
                """,
                Long.class,
                account,
                now);
        return new Usage(recent, running, chargedTokens(account, day));
    }

    public Usage globalUsage(OffsetDateTime now, LocalDate day) {
        long running = jdbc.queryForObject(
                """
                SELECT count(*) FROM translation_request
                WHERE status = 'RUNNING' AND lease_expires_at > ?
                """,
                Long.class,
                now);
        return new Usage(0, running, chargedTokens(GLOBAL_SCOPE, day));
    }

    private long chargedTokens(String scope, LocalDate day) {
        var tokens = jdbc.queryForList(
                """
                SELECT charged_tokens FROM quota_usage_day WHERE scope = ? AND usage_day = ?
                """,
                Long.class,
                scope,
                day);
        return tokens.isEmpty() ? 0 : tokens.getFirst();
    }

    // Callers keep the deployment-before-account order used by admission locks.
    private void addChargedTokens(String account, LocalDate day, long tokens) {
        for (String scope : List.of(GLOBAL_SCOPE, account)) {
            jdbc.update(
                    """
                    INSERT INTO quota_usage_day(scope, usage_day, charged_tokens) VALUES (?, ?, ?)
                    ON CONFLICT (scope, usage_day) DO UPDATE SET
                        charged_tokens = quota_usage_day.charged_tokens + EXCLUDED.charged_tokens
                    """,
                    scope,
                    day,
                    tokens);
        }
    }

    public CostSummary costSummary(String account) {
        return jdbc.queryForObject(
                """
                SELECT coalesce(a.archived_cost_usd, 0) + coalesce(r.cost_usd, 0) AS total_cost_usd,
                       coalesce(a.archived_unpriced_requests, 0) + coalesce(r.unpriced, 0)
                           AS unpriced_requests
                FROM (SELECT 1) AS one
                LEFT JOIN quota_account a ON a.account_id = ?
                LEFT JOIN (
                    SELECT sum(cost_usd) AS cost_usd,
                           count(*) FILTER (WHERE cost_usd IS NULL) AS unpriced
                    FROM translation_request
                    WHERE account_id = ? AND status <> 'RUNNING'
                ) r ON true
                """,
                (row, rowNumber) -> new CostSummary(
                        row.getBigDecimal("total_cost_usd"), row.getLong("unpriced_requests")),
                account,
                account);
    }

    public void reserve(
            UUID requestId,
            String account,
            String alias,
            TranslatorProperties.Model model,
            TranslationCommand command,
            OffsetDateTime now,
            OffsetDateTime leaseExpires,
            long reserved) {
        jdbc.update(
                """
                INSERT INTO translation_request(
                    request_id, account_id, model_alias, provider, provider_model, prompt_version,
                    source_language, target_language, created_at, lease_expires_at, status,
                    charged_tokens)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RUNNING', ?)
                """,
                requestId,
                account,
                alias,
                model.provider(),
                model.model(),
                TranslationPrompt.version(command),
                command.sourceLanguage(),
                command.targetLanguage(),
                now,
                leaseExpires,
                reserved);
        addChargedTokens(account, utcDay(now), reserved);
    }

    public void success(UUID requestId, ProviderResult result, BigDecimal costUsd) {
        var previous = lockRequest(requestId);
        if (previous == null) {
            return;
        }
        // Admission time anchors charging to its original day, even across midnight.
        // Record late provider usage without reopening an expired quota lease.
        ProviderUsage usage = result.usage();
        Long reported = chargedTokens(usage);
        boolean running = "RUNNING".equals(previous.status());
        long charged = running && reported != null ? reported : previous.chargedTokens();
        jdbc.update(
                """
                UPDATE translation_request
                SET status = CASE WHEN status = 'RUNNING' THEN 'SUCCEEDED' ELSE status END,
                    completed_at = CASE WHEN status = 'RUNNING' THEN clock_timestamp() ELSE completed_at END,
                    charged_tokens = ?,
                    input_tokens = ?, output_tokens = ?, cached_input_tokens = ?, cost_usd = ?,
                    source_language = coalesce(?, source_language)
                WHERE request_id = ?
                """,
                charged,
                usage.inputTokens(),
                usage.outputTokens(),
                usage.cachedInputTokens(),
                costUsd,
                result.detectedSourceLanguage(),
                requestId);
        if (charged != previous.chargedTokens()) {
            addChargedTokens(
                    previous.account(),
                    utcDay(previous.createdAt()),
                    charged - previous.chargedTokens());
        }
    }

    private LockedRequest lockRequest(UUID requestId) {
        var requests = jdbc.query(
                """
                SELECT account_id, created_at, status, charged_tokens FROM translation_request
                WHERE request_id = ? AND status IN ('RUNNING', 'EXPIRED')
                FOR UPDATE
                """,
                (row, number) ->
                        new LockedRequest(
                                row.getString("account_id"),
                                row.getObject("created_at", OffsetDateTime.class),
                                row.getString("status"),
                                row.getLong("charged_tokens")),
                requestId);
        return requests.isEmpty() ? null : requests.getFirst();
    }

    public static LocalDate utcDay(OffsetDateTime time) {
        return time.withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
    }

    public void failure(UUID requestId, String code, ProviderUsage usage, BigDecimal costUsd) {
        // Keep the reserved quota charge and record any billed provider usage.
        jdbc.update(
                """
                UPDATE translation_request
                SET status = CASE WHEN status = 'RUNNING' THEN 'FAILED' ELSE status END,
                    completed_at = CASE WHEN status = 'RUNNING' THEN clock_timestamp() ELSE completed_at END,
                    error_code = CASE WHEN status = 'RUNNING' THEN ? ELSE error_code END,
                    input_tokens = coalesce(input_tokens, ?),
                    output_tokens = coalesce(output_tokens, ?),
                    cached_input_tokens = coalesce(cached_input_tokens, ?),
                    cost_usd = coalesce(cost_usd, ?)
                WHERE request_id = ? AND status IN ('RUNNING', 'EXPIRED')
                """,
                code,
                usage.inputTokens(),
                usage.outputTokens(),
                usage.cachedInputTokens(),
                costUsd,
                requestId);
    }

    private Long chargedTokens(ProviderUsage usage) {
        if (usage.inputTokens() == null || usage.outputTokens() == null) {
            return null;
        }
        return usage.inputTokens() + usage.outputTokens();
    }

    private long count(Map<String, Object> counts, String key) {
        return ((Number) counts.get(key)).longValue();
    }

    public record Usage(long recent, long running, long tokens) {}

    private record LockedRequest(
            String account, OffsetDateTime createdAt, String status, long chargedTokens) {}
}
