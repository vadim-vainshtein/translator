package dev.translator.history;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** How many recent translations each account keeps; zero turns history off. */
@Validated
@ConfigurationProperties("translator.history")
public record HistoryProperties(@Min(0) @Max(100) int limit) {}
