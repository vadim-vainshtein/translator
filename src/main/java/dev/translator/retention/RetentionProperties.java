package dev.translator.retention;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties("translator.retention")
public record RetentionProperties(
        @NotNull Duration translationRequests,
        @NotNull Duration endedSessions,
        @NotNull Duration usageDays) {
    @AssertTrue(message = "retention periods must be at least one day")
    public boolean isLongEnough() {
        return translationRequests != null
                && endedSessions != null
                && usageDays != null
                && translationRequests.compareTo(Duration.ofDays(1)) >= 0
                && endedSessions.compareTo(Duration.ofDays(1)) >= 0
                && usageDays.compareTo(Duration.ofDays(1)) >= 0;
    }
}
