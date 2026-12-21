package dev.translator.provider;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import dev.translator.api.ApiException;
import dev.translator.translation.TranslationCommand;
import dev.translator.translation.TranslationLanguage;
import dev.translator.translation.TranslationProvider.ProviderFailure;
import dev.translator.translation.TranslationProvider.ProviderResult;
import dev.translator.translation.TranslationProvider.ProviderUsage;
import dev.translator.translation.TranslationProvider.UsageExample;

import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Provider-neutral structured translation output: the JSON schema requested from a model and the
 * validation of the JSON text it returns. Provider payload classes own their own envelopes.
 */
final class TranslationOutput {
    private static final int MAX_USAGE_EXAMPLES = 2;

    private final ObjectMapper json = strictJson();

    static ObjectMapper strictJson() {
        return JsonMapper.builder()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    String userContent(TranslationCommand command) {
        var fields = command.detectSourceLanguage()
                ? Map.of("text", command.text(), "targetLanguage", command.targetLanguage())
                : Map.of(
                        "text", command.text(),
                        "sourceLanguage", command.sourceLanguage(),
                        "targetLanguage", command.targetLanguage());
        return json.writeValueAsString(fields);
    }

    Map<String, Object> schema(TranslationCommand command) {
        var stringType = Map.of("type", "string");
        var fields = new LinkedHashMap<String, Map<String, ?>>();
        fields.put("translatedText", stringType);
        if (command.detectSourceLanguage()) {
            fields.put("detectedSourceLanguage", stringType);
        }
        if (command.includeUsage()) {
            var example = objectSchema(Map.of("sourceText", stringType, "translatedText", stringType));
            fields.put("alternatives", Map.of("type", "array", "items", stringType));
            fields.put("examples", Map.of("type", "array", "items", example));
        }
        return objectSchema(fields);
    }

    private Map<String, Object> objectSchema(Map<String, ?> fields) {
        return Map.ofEntries(
                Map.entry("type", "object"),
                Map.entry("properties", fields),
                Map.entry("required", List.copyOf(fields.keySet())),
                Map.entry("additionalProperties", false));
    }

    ProviderResult read(String text, TranslationCommand command, ProviderUsage usage) {
        JsonNode result = json.readTree(text);
        int fieldCount = 1 + (command.detectSourceLanguage() ? 1 : 0) + (command.includeUsage() ? 2 : 0);
        if (result == null || !result.isObject() || result.size() != fieldCount) {
            throw invalid();
        }
        String translatedText = requiredText(result.path("translatedText"));
        String detected = command.detectSourceLanguage()
                ? detectedSourceLanguage(result.path("detectedSourceLanguage"))
                : null;
        List<String> alternatives = command.includeUsage()
                ? alternatives(result.path("alternatives"), translatedText)
                : List.of();
        List<UsageExample> examples = command.includeUsage() ? examples(result.path("examples")) : List.of();
        return new ProviderResult(translatedText, usage, detected, alternatives, examples);
    }

    private List<String> alternatives(JsonNode values, String translatedText) {
        if (!values.isArray()) {
            throw invalid();
        }
        var alternatives = new LinkedHashSet<String>();
        for (JsonNode value : values) {
            alternatives.add(requiredText(value));
        }
        alternatives.remove(translatedText);
        return List.copyOf(alternatives);
    }

    private List<UsageExample> examples(JsonNode values) {
        if (!values.isArray()) {
            throw invalid();
        }
        var examples = new ArrayList<UsageExample>();
        for (JsonNode value : values) {
            if (!value.isObject() || value.size() != 2) {
                throw invalid();
            }
            String sourceText = requiredText(value.path("sourceText"));
            String translatedText = requiredText(value.path("translatedText"));
            if (examples.size() < MAX_USAGE_EXAMPLES) {
                examples.add(new UsageExample(sourceText, translatedText));
            }
        }
        return List.copyOf(examples);
    }

    private String requiredText(JsonNode node) {
        if (!node.isString() || node.stringValue().isBlank()) {
            throw invalid();
        }
        return node.stringValue();
    }

    private String detectedSourceLanguage(JsonNode node) {
        if (!node.isString()) {
            throw invalid();
        }
        String language = node.stringValue().strip();
        if (!TranslationLanguage.isValid(language)) {
            throw invalid();
        }
        return language;
    }

    /** Reads a provider-reported token count; absent counts are unknown rather than zero. */
    static Long tokens(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber()
                || !node.canConvertToLong()
                || node.longValue() < 0
                || node.longValue() > 1_000_000_000L) {
            throw invalid();
        }
        return node.longValue();
    }

    /** Attaches billed usage to a failure when the provider reported usable token counts. */
    static ApiException withUsage(ApiException failure, Supplier<ProviderUsage> usageReader) {
        ProviderUsage usage;
        try {
            usage = usageReader.get();
        } catch (ApiException invalidUsage) {
            return failure;
        }
        return usage.equals(ProviderUsage.UNKNOWN) ? failure : new ProviderFailure(failure, usage);
    }

    static ApiException incomplete() {
        return new ApiException(
                HttpStatus.BAD_GATEWAY,
                "INCOMPLETE_TRANSLATION",
                "The translation provider did not finish the translation.");
    }

    static ApiException refused() {
        return new ApiException(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "TRANSLATION_REFUSED",
                "The provider declined to translate this text.");
    }

    static ApiException invalid() {
        return new ApiException(
                HttpStatus.BAD_GATEWAY,
                "INVALID_PROVIDER_RESPONSE",
                "The translation provider returned an invalid response.");
    }
}
