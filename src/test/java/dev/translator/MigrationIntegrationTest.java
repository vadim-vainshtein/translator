package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Liquibase schema history and re-run safety. */
class MigrationIntegrationTest extends IntegrationTestSupport {
    // Runs on every start, so its execution time changes; schema changesets must not.
    private static final String PROTECT_HISTORY = "007-protect-migration-history";
    private static final String SCHEMA_HISTORY =
            """
            SELECT id, author, filename, dateexecuted, md5sum FROM databasechangelog
            WHERE id <> '007-protect-migration-history'
            ORDER BY orderexecuted
            """;

    @Test
    void liquibaseAppliesSchemaOnceAndPreservesDataOnRerun() throws Exception {
        var history = jdbc.queryForList(SCHEMA_HISTORY);
        assertThat(history).hasSize(7);
        assertThat(history.getFirst().get("id")).isEqualTo("001-translation-metadata");
        assertThat(history.getFirst().get("author")).isEqualTo("translator");
        assertThat(history.getFirst().get("filename"))
                .isEqualTo("db/changelog/changes/001-translation-metadata.xml");
        assertThat(history.getLast().get("id")).isEqualTo("008-translation-history");
        assertThat(jdbc.queryForObject("SELECT to_regclass('flyway_schema_history')", String.class))
                .isNull();
        jdbc.update("INSERT INTO quota_account(account_id) VALUES (?)", "migration-rerun-account");

        liquibase.afterPropertiesSet();

        assertThat(jdbc.queryForList(SCHEMA_HISTORY)).isEqualTo(history);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT exectype FROM databasechangelog WHERE id = ?",
                                String.class,
                                PROTECT_HISTORY))
                .isEqualTo("RERAN");
        assertThat(jdbc.queryForObject("SELECT account_id FROM quota_account", String.class))
                .isEqualTo("migration-rerun-account");
        assertThat(
                        jdbc.queryForList(
                                "SELECT indexname FROM pg_indexes WHERE tablename ="
                                        + " 'translation_request'",
                                String.class))
                .contains("translation_request_account_created", "translation_request_running");
    }
}
