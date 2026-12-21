package dev.translator.translation;

import dev.translator.api.ApiException;
import dev.translator.config.TranslatorProperties;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class ModelRegistry {
    private final Map<String, TranslatorProperties.Model> models;
    private final Map<String, TranslationProvider> providers;

    public ModelRegistry(TranslatorProperties properties, List<TranslationProvider> providers) {
        this.providers = indexProviders(providers);
        validateModelProviders(properties.models());
        this.models = configuredModels(properties.models());
    }

    private Map<String, TranslationProvider> indexProviders(List<TranslationProvider> providers) {
        var byId = new HashMap<String, TranslationProvider>();
        for (var provider : providers) {
            if (byId.put(provider.id(), provider) != null) {
                throw new IllegalStateException("Duplicate translation provider");
            }
        }
        return Map.copyOf(byId);
    }

    private void validateModelProviders(Map<String, TranslatorProperties.Model> configured) {
        for (var model : configured.values()) {
            if (!providers.containsKey(model.provider())) {
                throw new IllegalStateException("Model references an unavailable provider");
            }
        }
    }

    private Map<String, TranslatorProperties.Model> configuredModels(
            Map<String, TranslatorProperties.Model> configured) {
        var available = new HashMap<String, TranslatorProperties.Model>();
        for (var entry : configured.entrySet()) {
            if (providers.get(entry.getValue().provider()).isConfigured()) {
                available.put(entry.getKey(), entry.getValue());
            }
        }
        if (available.isEmpty()) {
            throw new IllegalStateException("No model uses a provider with a configured API key");
        }
        return Map.copyOf(available);
    }

    public TranslatorProperties.Model select(String alias, Authentication authentication) {
        var model = models.get(alias);
        if (model == null) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "UNKNOWN_MODEL", "The selected model is unavailable.");
        }
        if (!allowed(model, authentication)) {
            throw new ApiException(
                    HttpStatus.FORBIDDEN, "MODEL_FORBIDDEN", "The selected model is not allowed.");
        }
        return model;
    }

    public TranslationProvider provider(TranslatorProperties.Model model) {
        return providers.get(model.provider());
    }

    public List<ModelView> available(Authentication authentication) {
        return models.entrySet().stream()
                .filter(entry -> allowed(entry.getValue(), authentication))
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> ModelView.of(entry.getKey(), entry.getValue()))
                .toList();
    }

    private boolean allowed(TranslatorProperties.Model model, Authentication authentication) {
        String scope = model.requiredScope();
        if (scope == null || scope.isBlank()) {
            return true;
        }
        String requiredAuthority = "SCOPE_" + scope;
        return authentication.getAuthorities().stream()
                .anyMatch(authority -> requiredAuthority.equals(authority.getAuthority()));
    }

    /** Client-facing model description; the exact provider model name stays on the server. */
    public record ModelView(
            String id, String provider, String name, String description, int maxInputBytes) {
        static ModelView of(String alias, TranslatorProperties.Model model) {
            String name = hasText(model.displayName()) ? model.displayName() : alias;
            String description = hasText(model.description()) ? model.description() : "";
            return new ModelView(alias, model.provider(), name, description, model.maxInputBytes());
        }

        private static boolean hasText(String value) {
            return value != null && !value.isBlank();
        }
    }
}
