package dev.translator.provider;

import tools.jackson.core.JacksonException;

import dev.translator.config.TranslatorProperties;
import dev.translator.translation.TranslationCommand;
import dev.translator.translation.TranslationProvider;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Set;

@Component
public class OpenAiProvider implements TranslationProvider {
    private static final Set<Integer> BUSY_STATUSES = Set.of(429);

    private final TranslatorProperties.Openai config;
    private final OpenAiPayload payload = new OpenAiPayload();
    private final ProviderTransport transport;
    private final URI endpoint;

    public OpenAiProvider(TranslatorProperties properties) {
        this.config = properties.openai();
        transport = new ProviderTransport(config.timeout(), config.maxResponseBytes(), BUSY_STATUSES);
        endpoint = ProviderTransport.endpoint(config.baseUrl(), "responses");
    }

    @Override
    public String id() {
        return "openai";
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
                .header("Authorization", "Bearer " + config.apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload.encode(command, model)))
                .build();
    }
}
