package dev.translator.provider;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import dev.translator.api.ApiException;
import dev.translator.config.TranslatorProperties;
import dev.translator.translation.TranslationCommand;
import dev.translator.translation.TranslationPrompt;
import dev.translator.translation.TranslationProvider.ProviderResult;
import dev.translator.translation.TranslationProvider.ProviderUsage;

import java.util.List;
import java.util.Map;

final class OpenAiPayload {
    private final ObjectMapper json = TranslationOutput.strictJson();
    private final TranslationOutput output = new TranslationOutput();

    byte[] encode(TranslationCommand command, TranslatorProperties.Model model) {
        var body =
                Map.ofEntries(
                        Map.entry("model", model.model()),
                        Map.entry("store", false),
                        Map.entry("instructions", TranslationPrompt.instructions(command)),
                        Map.entry("input", List.of(inputMessage(command))),
                        Map.entry("max_output_tokens", model.maxOutputTokens()),
                        Map.entry("text", Map.of("format", responseFormat(command))));
        return json.writeValueAsBytes(body);
    }

    private Map<String, String> inputMessage(TranslationCommand command) {
        return Map.of("role", "user", "content", output.userContent(command));
    }

    private Map<String, Object> responseFormat(TranslationCommand command) {
        return Map.ofEntries(
                Map.entry("type", "json_schema"),
                Map.entry("name", "translation"),
                Map.entry("strict", true),
                Map.entry("schema", output.schema(command)));
    }

    ProviderResult parse(byte[] bytes, TranslationCommand command) {
        JsonNode root = json.readTree(bytes);
        try {
            requireCompleted(root);
            return output.read(outputText(root), command, readUsage(root));
        } catch (ApiException exception) {
            throw withUsage(exception, root);
        } catch (JacksonException exception) {
            throw withUsage(TranslationOutput.invalid(), root);
        }
    }

    private void requireCompleted(JsonNode root) {
        if (root == null || !"completed".equals(root.path("status").asString())) {
            throw TranslationOutput.incomplete();
        }
    }

    private ApiException withUsage(ApiException failure, JsonNode root) {
        if (root == null) {
            return failure;
        }
        return TranslationOutput.withUsage(failure, () -> readUsage(root));
    }

    private ProviderUsage readUsage(JsonNode root) {
        JsonNode usage = root.path("usage");
        Long input = TranslationOutput.tokens(usage.path("input_tokens"));
        Long output = TranslationOutput.tokens(usage.path("output_tokens"));
        Long cached = TranslationOutput.tokens(usage.path("input_tokens_details").path("cached_tokens"));
        if (cached != null && input != null && cached > input) {
            throw TranslationOutput.invalid();
        }
        return new ProviderUsage(input, output, cached);
    }

    private String outputText(JsonNode root) {
        String text = null;
        for (var item : root.path("output")) {
            if (!"message".equals(item.path("type").asString())) {
                continue;
            }
            if (!"completed".equals(item.path("status").asString())) {
                throw TranslationOutput.incomplete();
            }
            text = messageText(item, text);
        }
        if (text == null) {
            throw TranslationOutput.invalid();
        }
        return text;
    }

    private String messageText(JsonNode item, String text) {
        for (var content : item.path("content")) {
            if ("refusal".equals(content.path("type").asString())) {
                throw TranslationOutput.refused();
            }
            if ("output_text".equals(content.path("type").asString())) {
                if (text != null || !content.path("text").isString()) {
                    throw TranslationOutput.invalid();
                }
                text = content.path("text").stringValue();
            }
        }
        return text;
    }
}
