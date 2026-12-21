package dev.translator.provider;

import tools.jackson.core.JacksonException;

import dev.translator.config.TranslatorProperties;
import dev.translator.translation.TranslationCommand;
import dev.translator.translation.TranslationProvider;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Set;

/** Claude adapter for the Anthropic Messages API. */
@Component
public class AnthropicProvider implements TranslationProvider {
    static final String API_VERSION = "2026-10-21";
    // 529 is Anthropic's "overloaded" status.
    private static final Set<Integer> BUSY_STATUSES = Set.of(429, 529);

    private final TranslatorProperties.Anthropic config;
    private final AnthropicPayload payload;
    private final ProviderTransport transport;
    private final URI endpoint;

    public AnthropicProvider(TranslatorProperties properties) {
        this.config = properties.anthropic();
        payload = new AnthropicPayload(config.hasEffort() ? config.effort() : null);
        transport = new ProviderTransport(config.timeout(), config.maxResponseBytes(), BUSY_STATUSES);
        endpoint = ProviderTransport.endpoint(config.baseUrl(), "messages");
    }

    @Override
    public String id() {
        return "anthropic";
    }

    @Override
    public boolean isConfigured() {
        return config.isConfigured();
    }

    @Override
    public ProviderResult translate(TranslationCommand command, TranslatorProperties.Model model) {
        try {
            byte[] body = transport.exchange(request(command, model));
            return payload.parse(body, command);
        } catch (JacksonException exception) {
            throw TranslationOutput.invalid();
        }
    }

    private HttpRequest request(TranslationCommand command, TranslatorProperties.Model model)
            {
        return transport.request(endpoint)
                .header("x-api-key", config.apiKey())
                .header("anthropic-version", API_VERSION)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload.encode(command, model)))
                .build();
    }
}
