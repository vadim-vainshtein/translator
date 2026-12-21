package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Translation requests through the real HTTP stack and provider stand-in. */
class TranslationIntegrationTest extends IntegrationTestSupport {
    @Test
    void translatesThroughRealHttpAndKeepsTextsOutOfUsageRecords() throws Exception {
        var response = post(validToken("alice"), request());
        assertThat(response.statusCode()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.path("translatedText").asText()).isEqualTo("Доброе утро!");
        assertThat(body.path("model").asText()).isEqualTo("translation-fast");
        assertThat(body.has("alternatives")).isFalse();
        assertThat(body.has("examples")).isFalse();
        var row =
                jdbc.queryForMap(
                        "SELECT * FROM translation_request WHERE request_id = ?",
                        UUID.fromString(body.path("requestId").asText()));
        assertThat(row.get("status")).isEqualTo("SUCCEEDED");
        assertThat(((Number) row.get("charged_tokens")).longValue()).isEqualTo(120);
        assertThat(row.keySet()).doesNotContain("text", "translated_text", "source_text");
        assertThat(row.get("prompt_version")).isEqualTo("v2");
        assertThat(providerCalls.get()).isEqualTo(1);
    }

    @Test
    void returnsDistinctTranslationsOfAnAmbiguousSentenceWithoutAnEmptyExamplesField() throws Exception {
        replyWithTranslation(
                Map.of("translatedText", "Я пошёл в банк.",
                        "alternatives", List.of("Я пошёл к берегу."), "examples", List.of()),
                Map.of("input_tokens", 100, "output_tokens", 20));
        var response = post(validToken("alice"), """
                {"text":"I went to the bank.","sourceLanguage":"en","targetLanguage":"ru",
                 "model":"translation-fast","includeUsage":true}
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.path("translatedText").asText()).isEqualTo("Я пошёл в банк.");
        assertThat(body.path("alternatives").get(0).asText()).isEqualTo("Я пошёл к берегу.");
        assertThat(body.has("examples")).isFalse();
        assertThat(jdbc.queryForObject(
                "SELECT prompt_version FROM translation_request WHERE request_id = ?",
                String.class,
                UUID.fromString(body.path("requestId").asText()))).isEqualTo("v3");
    }

    @Test
    void returnsUsageExamplesOfAShortExpressionSeparatelyFromTheTranslation() throws Exception {
        replyWithTranslation(
                Map.of("translatedText", "доброе утро", "alternatives", List.of(), "examples", List.of(
                        Map.of("sourceText", "Good morning, Maya!", "translatedText", "Доброе утро, Майя!"))),
                Map.of("input_tokens", 100, "output_tokens", 20));
        var response = post(validToken("alice"), """
                {"text":"good morning","sourceLanguage":"en","targetLanguage":"ru",
                 "model":"translation-fast","includeUsage":true}
                """);

        assertThat(response.statusCode()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.path("translatedText").asText()).isEqualTo("доброе утро");
        assertThat(body.has("alternatives")).isFalse();
        assertThat(body.at("/examples/0/sourceText").asText()).isEqualTo("Good morning, Maya!");
        assertThat(body.at("/examples/0/translatedText").asText()).isEqualTo("Доброе утро, Майя!");
    }

    @Test
    void returnsAndStoresTheDetectedLanguageWithACustomTarget() throws Exception {
        replyWithTranslation(
                Map.of("translatedText", "Goedemorgen!", "detectedSourceLanguage", "en"),
                Map.of("input_tokens", 100, "output_tokens", 20));
        var response = post(validToken("alice"), """
                {"text":"Good morning!","detectSourceLanguage":true,
                 "targetLanguage":"Нидерландский","model":"translation-fast"}
                """);
        assertThat(response.statusCode()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.path("sourceLanguage").asText()).isEqualTo("en");
        assertThat(body.path("targetLanguage").asText()).isEqualTo("Нидерландский");
        assertThat(body.path("translatedText").asText()).isEqualTo("Goedemorgen!");
        var row = jdbc.queryForMap(
                "SELECT source_language, target_language FROM translation_request WHERE request_id = ?",
                UUID.fromString(body.path("requestId").asText()));
        assertThat(row).containsEntry("source_language", "en")
                .containsEntry("target_language", "Нидерландский");
    }

    @Test
    void persistsCachedTokenCostAndOnlySummarizesTheCallersRequests() throws Exception {
        replyWithTranslation(Map.of("translatedText", "Доброе утро!"), Map.of(
                "input_tokens", 100,
                "input_tokens_details", Map.of("cached_tokens", 40),
                "output_tokens", 20));
        String alice = validToken("alice");
        var response = post(alice, request().replace("\"en\"", "\"Американский английский\""));
        assertThat(response.statusCode()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.path("sourceLanguage").asText()).isEqualTo("Американский английский");
        var expected = new BigDecimal("0.000060");
        assertThat(body.path("costUsd").decimalValue()).isEqualByComparingTo(expected);
        assertThat(jdbc.queryForObject(
                "SELECT cost_usd FROM translation_request WHERE request_id = ?",
                BigDecimal.class, UUID.fromString(body.path("requestId").asText())))
                .isEqualByComparingTo(expected);
        assertThat(post(validToken("bob"), request()).statusCode()).isEqualTo(200);

        replyWithTranslation(Map.of("translatedText", "Доброе утро!"), Map.of());
        var unknown = post(alice, request());
        assertThat(unknown.statusCode()).isEqualTo(200);
        assertThat(json.readTree(unknown.body()).path("costUsd").isNull()).isTrue();

        var summary = get(alice, "/v1/translation-cost");
        assertThat(summary.statusCode()).isEqualTo(200);
        var totals = json.readTree(summary.body());
        assertThat(totals.path("totalCostUsd").decimalValue()).isEqualByComparingTo(expected);
        assertThat(totals.path("unpricedRequests").asLong()).isEqualTo(1);
    }

    @Test
    void requiresValidSignedJwtWithAllMandatoryClaims() throws Exception {
        var invalid = invalidAccessTokens();
        for (String accessToken : invalid) {
            assertThat(post(accessToken, request()).statusCode()).isEqualTo(401);
        }
        assertThat(providerCalls.get()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM translation_request", Integer.class))
                .isZero();
    }

    @Test
    void enforcesScopeAndPerModelPermission() throws Exception {
        String insufficientScope =
                token("alice", "translator-api", Instant.now().plusSeconds(300), "profile", key);
        assertThat(post(insufficientScope, request()).statusCode()).isEqualTo(403);
        String premiumRequest = request().replace("translation-fast", "translation-quality");
        assertThat(post(validToken("alice"), premiumRequest).statusCode()).isEqualTo(403);
        var models = get(validToken("alice"), "/v1/models");
        assertThat(models.statusCode()).isEqualTo(200);
        assertThat(models.body())
                .contains("translation-fast", "GPT — быстрая")
                .doesNotContain("translation-quality", "gpt-4.1-mini");
        assertThat(providerCalls.get()).isZero();
    }

    @Test
    void rejectsInvalidRequestsBeforeProviderOrQuota() throws Exception {
        for (String body :
                List.of(
                        request().replace("translation-fast", "unknown"),
                        request().replace("\"en\"", "\"??\""),
                        request().replace("Good morning!", " "),
                        request().replace("\"text\":", "\"unexpected\":\"x\",\"text\":"),
                        "{}")) {
            assertThat(post(validToken("alice"), body).statusCode()).isEqualTo(400);
        }
        assertThat(
                        post(
                                        validToken("alice"),
                                        request().replace("Good morning!", "x".repeat(70000)))
                                .statusCode())
                .isEqualTo(413);
        assertThat(
                        post(
                                        validToken("alice"),
                                        request().replace("Good morning!", "界".repeat(7000)))
                                .statusCode())
                .isEqualTo(413);
        assertThat(providerCalls.get()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM translation_request", Integer.class))
                .isZero();
    }

    private List<String> invalidAccessTokens() throws Exception {
        Instant validUntil = Instant.now().plusSeconds(300);
        var validClaims = SignedJWT.parse(validToken("alice")).getJWTClaimsSet();
        List<String> invalid =
                Arrays.asList(
                        null,
                        "not-a-jwt",
                        token("alice", "wrong-api", validUntil, "translate:write", key),
                        token(
                                "alice",
                                "translator-api",
                                Instant.now().minusSeconds(120),
                                "translate:write",
                                key),
                        token("alice", "translator-api", null, "translate:write", key),
                        token(null, "translator-api", validUntil, "translate:write", key),
                        token(" ", "translator-api", validUntil, "translate:write", key),
                        token("alice", "translator-api", validUntil, "translate:write", key()),
                        sign(
                                new JWTClaimsSet.Builder(validClaims).audience(List.of()).build(),
                                key),
                        sign(
                                new JWTClaimsSet.Builder(validClaims)
                                        .issuer("https://wrong.example/")
                                        .build(),
                                key),
                        sign(
                                new JWTClaimsSet.Builder(validClaims)
                                        .notBeforeTime(Date.from(Instant.now().plusSeconds(300)))
                                        .build(),
                                key));
        return invalid;
    }
}
