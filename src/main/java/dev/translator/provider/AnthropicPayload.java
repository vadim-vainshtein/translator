package dev.translator.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.translator.api.ApiException;
import dev.translator.config.TranslatorProperties;
import dev.translator.translation.TranslationCommand;
import dev.translator.translation.TranslationPrompt;
import dev.translator.translation.TranslationProvider.ProviderResult;
import dev.translator.translation.TranslationProvider.ProviderUsage;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Encodes Claude Messages API requests and parses their responses. */
final class AnthropicPayload {
    private final ObjectMapper json = TranslationOutput.strictJson();
    private final TranslationOutput output = new TranslationOutput();
    private final String effort;

    /** @param effort Claude effort level, or {@code null} to use the model's default. */
    AnthropicPayload(String effort) {
        this.effort = effort;
    }

    byte[] encode(TranslationCommand command, TranslatorProperties.Model model) throws IOException {
        var body =
                Map.ofEntries(
                        Map.entry("model", model.model()),
                        Map.entry("max_tokens", model.maxOutputTokens()),
                        Map.entry("system", TranslationPrompt.instructions(command)),
                        Map.entry("messages", List.of(userMessage(command))),
                        Map.entry("output_config", outputConfig(command)));
        return json.writeValueAsBytes(body);
    }

    private Map<String, Object> outputConfig(TranslationCommand command) {
        var config = new LinkedHashMap<String, Object>();
        config.put("format", responseFormat(command));
        // Thinking shares max_tokens with the translation; a low effort keeps it short.
        if (effort != null) {
            config.put("effort", effort);
        }
        return config;
    }

    private Map<String, String> userMessage(TranslationCommand command) throws IOException {
        return Map.of("role", "user", "content", output.userContent(command));
    }

    private Map<String, Object> responseFormat(TranslationCommand command) {
        return Map.of(
                "type", "json_schema",
                "schema", output.schema(command));
    }

    ProviderResult parse(byte[] bytes, TranslationCommand command) throws IOException {
        JsonNode root = json.readTree(bytes);
        try {
            requireFinished(root);
            return output.read(responseText(root), command, readUsage(root));
        } catch (ApiException exception) {
            throw withUsage(exception, root);
        } catch (IOException exception) {
            throw withUsage(TranslationOutput.invalid(), root);
        }
    }

    private void requireFinished(JsonNode root) {
        if (root == null || !root.isObject()) {
            throw TranslationOutput.invalid();
        }
        String stopReason = root.path("stop_reason").asText();
        if ("refusal".equals(stopReason)) {
            throw TranslationOutput.refused();
        }
        if (!"end_turn".equals(stopReason)) {
            throw TranslationOutput.incomplete();
        }
    }

    private ApiException withUsage(ApiException failure, JsonNode root) {
        if (root == null || !root.isObject()) {
            return failure;
        }
        return TranslationOutput.withUsage(failure, () -> readUsage(root));
    }

    private ProviderUsage readUsage(JsonNode root) {
        JsonNode usage = root.path("usage");
        Long uncached = TranslationOutput.tokens(usage.path("input_tokens"));
        Long output = TranslationOutput.tokens(usage.path("output_tokens"));
        Long cacheReads = TranslationOutput.tokens(usage.path("cache_read_input_tokens"));
        Long cacheWrites = TranslationOutput.tokens(usage.path("cache_creation_input_tokens"));
        if (uncached == null) {
            return new ProviderUsage(null, output, null);
        }
        // Claude reports cache reads and writes separately from input_tokens; the quota counts all of them.
        long input = uncached + zeroIfAbsent(cacheReads) + zeroIfAbsent(cacheWrites);
        return new ProviderUsage(input, output, cacheReads);
    }

    private long zeroIfAbsent(Long tokens) {
        return tokens == null ? 0 : tokens;
    }

    private String responseText(JsonNode root) {
        String text = null;
        for (var block : root.path("content")) {
            if (!"text".equals(block.path("type").asText())) {
                continue;
            }
            if (text != null || !block.path("text").isTextual()) {
                throw TranslationOutput.invalid();
            }
            text = block.path("text").textValue();
        }
        if (text == null) {
            throw TranslationOutput.invalid();
        }
        return text;
    }
}
