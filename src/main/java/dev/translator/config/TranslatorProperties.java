package dev.translator.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

@Validated
@ConfigurationProperties("translator")
public record TranslatorProperties(
        @Valid @NotNull Security security,
        @Valid @NotNull Openai openai,
        @Valid @NotNull Anthropic anthropic,
        @Valid @NotNull Limits limits,
        @NotEmpty Map<@Pattern(regexp = "[a-z0-9-]{1,100}") String, @Valid Model> models) {
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    @AssertTrue(message = "lease must exceed every provider timeout by at least 10 seconds")
    public boolean isLeaseLongEnough() {
        if (limits == null
                || openai == null
                || anthropic == null
                || limits.lease() == null
                || openai.timeout() == null
                || anthropic.timeout() == null) {
            return false;
        }
        Duration longestTimeout =
                openai.timeout().compareTo(anthropic.timeout()) >= 0
                        ? openai.timeout()
                        : anthropic.timeout();
        return limits.lease().compareTo(longestTimeout.plusSeconds(10)) >= 0;
    }

    @AssertTrue(message = "set an API key for at least one provider: OPENAI_API_KEY or ANTHROPIC_API_KEY")
    public boolean isAnyProviderConfigured() {
        return (openai != null && openai.isConfigured())
                || (anthropic != null && anthropic.isConfigured());
    }

    private static boolean isSafeProviderUrl(URI baseUrl) {
        if (baseUrl == null
                || baseUrl.getHost() == null
                || baseUrl.getHost().isBlank()
                || baseUrl.getUserInfo() != null
                || baseUrl.getQuery() != null
                || baseUrl.getFragment() != null) {
            return false;
        }
        return "https".equals(baseUrl.getScheme())
                || ("http".equals(baseUrl.getScheme()) && LOCAL_HOSTS.contains(baseUrl.getHost()));
    }

    private static boolean isValidProviderTimeout(Duration timeout) {
        return timeout != null
                && timeout.compareTo(Duration.ofSeconds(1)) >= 0
                && timeout.compareTo(Duration.ofSeconds(120)) <= 0;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public record Security(
            @NotBlank String issuer,
            @NotBlank String audience,
            @NotBlank String privateKeyLocation,
            @NotNull Duration accessTokenTtl,
            @NotNull Duration refreshTokenTtl,
            @Min(1) @Max(10000) int authRequestsPerMinute) {
        @AssertTrue(
                message =
                        "access TTL must be 1 minute to 1 hour; refresh TTL must be 1 hour to 90"
                                + " days and exceed access TTL")
        public boolean isValidTokenLifetime() {
            return accessTokenTtl != null
                    && refreshTokenTtl != null
                    && accessTokenTtl.compareTo(Duration.ofMinutes(1)) >= 0
                    && accessTokenTtl.compareTo(Duration.ofHours(1)) <= 0
                    && refreshTokenTtl.compareTo(Duration.ofHours(1)) >= 0
                    && refreshTokenTtl.compareTo(Duration.ofDays(90)) <= 0
                    && refreshTokenTtl.compareTo(accessTokenTtl) > 0;
        }
    }

    public record Openai(
            @NotNull URI baseUrl,
            String apiKey,
            @NotNull Duration timeout,
            @Min(1024) @Max(1048576) int maxResponseBytes) {
        public boolean isConfigured() {
            return hasText(apiKey);
        }

        @AssertTrue(message = "OpenAI URL must use HTTPS, or HTTP on localhost for testing")
        public boolean isSafeUrl() {
            return isSafeProviderUrl(baseUrl);
        }

        @AssertTrue(message = "provider timeout must be between one and 120 seconds")
        public boolean isValidTimeout() {
            return isValidProviderTimeout(timeout);
        }
    }

    public record Anthropic(
            @NotNull URI baseUrl,
            String apiKey,
            @NotNull Duration timeout,
            @Min(1024) @Max(1048576) int maxResponseBytes,
            @Pattern(regexp = "|low|medium|high|xhigh|max") String effort) {
        public boolean hasEffort() {
            return hasText(effort);
        }

        public boolean isConfigured() {
            return hasText(apiKey);
        }

        @AssertTrue(message = "Anthropic URL must use HTTPS, or HTTP on localhost for testing")
        public boolean isSafeUrl() {
            return isSafeProviderUrl(baseUrl);
        }

        @AssertTrue(message = "provider timeout must be between one and 120 seconds")
        public boolean isValidTimeout() {
            return isValidProviderTimeout(timeout);
        }
    }

    public record Limits(
            @Min(1) int requestsPerMinute,
            @Min(1) int concurrentRequests,
            @Min(1) long dailyTokens,
            @NotNull Duration lease,
            @Min(1024) @Max(1048576) int maxRequestBytes,
            @Min(1) int globalConcurrentRequests,
            @Min(1) long globalDailyTokens,
            @NotNull Duration bodyTimeout,
            @Min(1) @Max(1024) int concurrentBodies,
            @Min(1) @Max(1024) int concurrentAuthBodies) {
        @AssertTrue(message = "body timeout must be between 100 milliseconds and 30 seconds")
        public boolean isValidBodyTimeout() {
            return bodyTimeout != null
                    && bodyTimeout.compareTo(Duration.ofMillis(100)) >= 0
                    && bodyTimeout.compareTo(Duration.ofSeconds(30)) <= 0;
        }
    }

    public record Model(
            @Pattern(regexp = "openai|anthropic") @NotBlank String provider,
            @NotBlank @Size(max = 200) String model,
            @Min(1) @Max(100000) int maxInputBytes,
            @Min(1) @Max(32768) int maxOutputTokens,
            @AssertTrue boolean structuredOutput,
            String requiredScope,
            @Size(max = 80) String displayName,
            @Size(max = 200) String description) {}
}
