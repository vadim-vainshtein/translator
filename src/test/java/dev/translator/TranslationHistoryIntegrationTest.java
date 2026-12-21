package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;

import dev.translator.history.HistoryProperties;
import dev.translator.history.TranslationHistoryRepository;
import dev.translator.history.TranslationHistoryRepository.HistoryEntry;
import dev.translator.history.TranslationHistoryRepository.NewEntry;
import dev.translator.history.TranslationHistoryService;
import dev.translator.retention.RetentionService;

import tools.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

/** Recent translations stored per account. */
class TranslationHistoryIntegrationTest extends IntegrationTestSupport {
    private static final int DEFAULT_LIMIT = 10;
    private static final String ACCOUNT = "history-account";

    @Autowired TranslationHistoryService history;
    @Autowired TranslationHistoryRepository repository;
    @Autowired RetentionService retention;

    @Test
    void returnsTheCallersTranslationsAndClearsOnlyThem() throws Exception {
        String alice = validToken("alice");
        String bob = validToken("bob");
        assertThat(post(alice, request()).statusCode()).isEqualTo(200);
        assertThat(post(bob, request()).statusCode()).isEqualTo(200);
        replyWithTranslation(
                Map.of("translatedText", "Привет!", "detectedSourceLanguage", "en"),
                Map.of("input_tokens", 100, "output_tokens", 20));
        assertThat(post(alice, """
                {"text":"Hello!","detectSourceLanguage":true,
                 "targetLanguage":"ru","model":"translation-fast"}
                """).statusCode()).isEqualTo(200);

        var saved = historyOf(alice);
        assertThat(saved.path("limit").asInt()).isEqualTo(DEFAULT_LIMIT);
        assertThat(saved.path("entries").size()).isEqualTo(2);
        var newest = saved.at("/entries/0");
        assertThat(newest.path("text").asText()).isEqualTo("Hello!");
        assertThat(newest.path("translatedText").asText()).isEqualTo("Привет!");
        assertThat(newest.path("sourceLanguage").asText()).isEqualTo("en");
        assertThat(newest.path("targetLanguage").asText()).isEqualTo("ru");
        assertThat(newest.path("sourceLanguageDetected").asBoolean()).isTrue();
        assertThat(newest.path("createdAt").asText()).isNotBlank();
        assertThat(saved.at("/entries/1/sourceLanguageDetected").asBoolean()).isFalse();

        assertThat(deleteHistory(alice).statusCode()).isEqualTo(204);

        assertThat(historyOf(alice).path("entries").size()).isZero();
        assertThat(historyOf(bob).path("entries").size()).isEqualTo(1);
    }

    @Test
    void failedTranslationsAreNotSaved() throws Exception {
        upstreamResponse.set("not json");
        String alice = validToken("alice");

        assertThat(post(alice, request()).statusCode()).isEqualTo(502);

        assertThat(historyOf(alice).path("entries").size()).isZero();
    }

    @Test
    void textThatCannotBeStoredStillReturnsThePaidTranslation() throws Exception {
        String alice = validToken("alice");

        // PostgreSQL text values cannot contain a NUL character.
        var response = post(alice, request().replace("Good", "Good\\u0000"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(historyOf(alice).path("entries").size()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM translation_request", String.class))
                .isEqualTo("SUCCEEDED");
    }

    @Test
    void keepsTheNewestEntriesAndMovesARepeatedTranslationToTheTop() {
        createAccount();
        for (int number = 1; number <= DEFAULT_LIMIT + 2; number++) {
            history.remember(ACCOUNT, entry("text " + number));
        }
        assertThat(savedTexts()).hasSize(DEFAULT_LIMIT).startsWith("text 12").endsWith("text 3");
        assertThat(storedRows()).isEqualTo(DEFAULT_LIMIT);

        history.remember(ACCOUNT, entry("text 5"));

        assertThat(savedTexts())
                .hasSize(DEFAULT_LIMIT)
                .startsWith("text 5", "text 12")
                .endsWith("text 3")
                .doesNotHaveDuplicates();
    }

    @Test
    void concurrentSavesDoNotExceedTheLimit() throws Exception {
        createAccount();
        var saves = IntStream.range(0, 30)
                .<Callable<Void>>mapToObj(number -> () -> {
                    history.remember(ACCOUNT, entry("text " + number));
                    return null;
                })
                .toList();
        try (var executor = Executors.newFixedThreadPool(6)) {
            for (var save : executor.invokeAll(saves)) {
                save.get();
            }
        }

        assertThat(storedRows()).isEqualTo(DEFAULT_LIMIT);
    }

    @Test
    void retentionAppliesALoweredLimitAndZeroStoresNothing() {
        createAccount();
        for (int number = 1; number <= DEFAULT_LIMIT; number++) {
            repository.insert(ACCOUNT, entry("text " + number));
        }
        repository.insert(ACCOUNT, entry("beyond the limit"));

        retention.purge();

        assertThat(storedRows()).isEqualTo(DEFAULT_LIMIT);
        assertThat(savedTexts()).startsWith("beyond the limit").endsWith("text 2");

        var disabled = new TranslationHistoryService(repository, new HistoryProperties(0));
        disabled.trimAll();
        disabled.remember(ACCOUNT, entry("not stored"));

        assertThat(storedRows()).isZero();
        assertThat(disabled.recent(ACCOUNT).entries()).isEmpty();
    }

    private void createAccount() {
        jdbc.update("INSERT INTO quota_account(account_id) VALUES (?)", ACCOUNT);
    }

    private NewEntry entry(String text) {
        return new NewEntry(text, "перевод", "en", "ru", false);
    }

    private List<String> savedTexts() {
        return history.recent(ACCOUNT).entries().stream().map(HistoryEntry::text).toList();
    }

    private int storedRows() {
        return jdbc.queryForObject("SELECT count(*) FROM translation_history", Integer.class);
    }

    private JsonNode historyOf(String token) throws Exception {
        var response = get(token, "/v1/translation-history");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        return json.readTree(response.body());
    }

    private HttpResponse<String> deleteHistory(String token) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/translation-history"))
                        .header("Authorization", "Bearer " + token)
                        .DELETE()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
