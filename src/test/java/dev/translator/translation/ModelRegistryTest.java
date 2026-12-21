package dev.translator.translation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import dev.translator.api.ApiException;
import dev.translator.config.TranslatorProperties;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Map;

class ModelRegistryTest {
    private static final TranslatorProperties.Model OPENAI_MODEL =
            new TranslatorProperties.Model("openai", "gpt-test", 20000, 4096, true, null, null, null);
    private static final TranslatorProperties.Model CLAUDE_MODEL =
            new TranslatorProperties.Model("anthropic", "claude-test", 20000, 8192, true, null, null, null);

    private final Authentication user = new TestingAuthenticationToken("user", "unused");

    @Test
    void offersModelsOfEveryConfiguredProvider() {
        var registry = registry(new StubProvider("openai", true), new StubProvider("anthropic", true));

        assertThat(registry.available(user))
                .extracting(ModelRegistry.ModelView::id, ModelRegistry.ModelView::provider)
                .containsExactly(
                        tuple("claude-fast", "anthropic"),
                        tuple("translation-fast", "openai"));
        assertThat(registry.select("claude-fast", user)).isEqualTo(CLAUDE_MODEL);
    }

    @Test
    void hidesModelsOfProvidersWithoutApiKey() {
        var registry = registry(new StubProvider("openai", true), new StubProvider("anthropic", false));

        assertThat(registry.available(user))
                .extracting(ModelRegistry.ModelView::id)
                .containsExactly("translation-fast");
        assertThatThrownBy(() -> registry.select("claude-fast", user))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        exception -> assertThat(exception.code()).isEqualTo("UNKNOWN_MODEL"));
    }

    @Test
    void refusesToStartWithoutAnyUsableModel() {
        assertThatThrownBy(() -> registry(
                        new StubProvider("openai", false), new StubProvider("anthropic", false)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void refusesModelsOfUnknownProviders() {
        assertThatThrownBy(() -> registry(new StubProvider("openai", true)))
                .isInstanceOf(IllegalStateException.class);
    }

    private ModelRegistry registry(TranslationProvider... providers) {
        var models = Map.of("translation-fast", OPENAI_MODEL, "claude-fast", CLAUDE_MODEL);
        var properties = new TranslatorProperties(null, null, null, null, models);
        return new ModelRegistry(properties, List.of(providers));
    }

    private record StubProvider(String id, boolean isConfigured) implements TranslationProvider {
        @Override
        public ProviderResult translate(TranslationCommand command, TranslatorProperties.Model model) {
            throw new UnsupportedOperationException();
        }
    }
}
