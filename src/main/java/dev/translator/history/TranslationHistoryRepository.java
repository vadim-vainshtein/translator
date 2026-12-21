package dev.translator.history;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;

@Repository
public class TranslationHistoryRepository {
    private final JdbcTemplate jdbc;

    public TranslationHistoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Serializes history changes of one account, so concurrent saves cannot exceed the limit. */
    public void lockAccount(String account) {
        jdbc.queryForList(
                "SELECT account_id FROM quota_account WHERE account_id = ? FOR UPDATE",
                String.class,
                account);
    }

    public void deleteRepeated(String account, String text, String targetLanguage) {
        jdbc.update(
                """
                DELETE FROM translation_history
                WHERE account_id = ? AND source_text = ? AND target_language = ?
                """,
                account,
                text,
                targetLanguage);
    }

    public void insert(String account, NewEntry entry) {
        jdbc.update(
                """
                INSERT INTO translation_history(
                    account_id, source_text, translated_text, source_language, target_language,
                    source_language_detected)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                account,
                entry.text(),
                entry.translatedText(),
                entry.sourceLanguage(),
                entry.targetLanguage(),
                entry.sourceLanguageDetected());
    }

    public void trim(String account, int limit) {
        jdbc.update(
                """
                DELETE FROM translation_history
                WHERE account_id = ? AND history_id NOT IN (
                    SELECT history_id FROM translation_history
                    WHERE account_id = ?
                    ORDER BY history_id DESC
                    LIMIT ?
                )
                """,
                account,
                account,
                limit);
    }

    /** Takes the same account locks as saving and clearing, in a stable order. */
    public void lockAccountsOverLimit(int limit) {
        jdbc.queryForList(
                """
                SELECT account_id FROM quota_account
                WHERE account_id IN (
                    SELECT account_id FROM translation_history
                    GROUP BY account_id
                    HAVING count(*) > ?
                )
                ORDER BY account_id
                FOR UPDATE
                """,
                String.class,
                limit);
    }

    /** Applies a lowered limit to accounts that have not translated since it changed. */
    public int trimAll(int limit) {
        return jdbc.update(
                """
                DELETE FROM translation_history
                WHERE history_id IN (
                    SELECT history_id FROM (
                        SELECT history_id,
                               row_number() OVER (
                                   PARTITION BY account_id ORDER BY history_id DESC
                               ) AS entry_rank
                        FROM translation_history
                    ) AS ranked
                    WHERE entry_rank > ?
                )
                """,
                limit);
    }

    public List<HistoryEntry> findRecent(String account, int limit) {
        return jdbc.query(
                """
                SELECT source_text, translated_text, source_language, target_language,
                       source_language_detected, created_at
                FROM translation_history
                WHERE account_id = ?
                ORDER BY history_id DESC
                LIMIT ?
                """,
                (row, number) ->
                        new HistoryEntry(
                                row.getString("source_text"),
                                row.getString("translated_text"),
                                row.getString("source_language"),
                                row.getString("target_language"),
                                row.getBoolean("source_language_detected"),
                                row.getObject("created_at", OffsetDateTime.class)),
                account,
                limit);
    }

    public void deleteAll(String account) {
        jdbc.update("DELETE FROM translation_history WHERE account_id = ?", account);
    }

    public record NewEntry(
            String text,
            String translatedText,
            String sourceLanguage,
            String targetLanguage,
            boolean sourceLanguageDetected) {}

    public record HistoryEntry(
            String text,
            String translatedText,
            String sourceLanguage,
            String targetLanguage,
            boolean sourceLanguageDetected,
            OffsetDateTime createdAt) {}
}
