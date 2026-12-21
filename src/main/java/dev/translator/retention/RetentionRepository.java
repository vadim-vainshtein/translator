package dev.translator.retention;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;

@Repository
public class RetentionRepository {
    // Arbitrary application-wide key; only one instance purges at a time.
    private static final long PURGE_LOCK = 0x7472616e736c6174L;
    private static final int BATCH_SIZE = 1000;

    private final JdbcTemplate jdbc;

    public RetentionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean tryPurgeLock() {
        return Boolean.TRUE.equals(
                jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, PURGE_LOCK));
    }

    public void lockDeploymentQuota() {
        // Keep the global-before-account lock order used by quota admission.
        jdbc.queryForObject(
                "SELECT singleton FROM quota_global WHERE singleton = 1 FOR UPDATE", Integer.class);
    }

    /** Deletes one batch of finished requests and folds their costs into the account totals. */
    public int purgeTranslationRequests(Duration age) {
        return jdbc.queryForObject(
                """
                WITH purged AS (
                    DELETE FROM translation_request
                    WHERE request_id IN (
                        SELECT request_id FROM translation_request
                        WHERE status <> 'RUNNING'
                            AND completed_at < clock_timestamp() - make_interval(secs => ?)
                        ORDER BY completed_at
                        LIMIT ?
                    )
                    RETURNING account_id, cost_usd
                ),
                totals AS (
                    SELECT account_id,
                           coalesce(sum(cost_usd), 0) AS cost_usd,
                           count(*) FILTER (WHERE cost_usd IS NULL) AS unpriced
                    FROM purged
                    GROUP BY account_id
                ),
                archived AS (
                    UPDATE quota_account a
                    SET archived_cost_usd = a.archived_cost_usd + t.cost_usd,
                        archived_unpriced_requests = a.archived_unpriced_requests + t.unpriced
                    FROM totals t
                    WHERE a.account_id = t.account_id
                    RETURNING 1
                )
                SELECT count(*) FROM purged
                """,
                Integer.class,
                age.toSeconds(),
                BATCH_SIZE);
    }

    public int purgeEndedSessions(Duration age) {
        long seconds = age.toSeconds();
        jdbc.update(
                """
                DELETE FROM auth_refresh_token
                WHERE family_id IN (
                    SELECT family_id FROM auth_refresh_family
                    WHERE expires_at < clock_timestamp() - make_interval(secs => ?)
                        OR revoked_at < clock_timestamp() - make_interval(secs => ?)
                )
                """,
                seconds,
                seconds);
        return jdbc.update(
                """
                DELETE FROM auth_refresh_family
                WHERE expires_at < clock_timestamp() - make_interval(secs => ?)
                    OR revoked_at < clock_timestamp() - make_interval(secs => ?)
                """,
                seconds,
                seconds);
    }

    public int purgeUsageDays(Duration age) {
        return jdbc.update(
                """
                DELETE FROM quota_usage_day
                WHERE usage_day < (clock_timestamp() AT TIME ZONE 'UTC')::date - ?
                """,
                (int) age.toDays());
    }
}
