package dev.translator;

import dev.translator.config.TranslatorProperties;
import dev.translator.history.HistoryProperties;
import dev.translator.retention.RetentionProperties;
import dev.translator.translation.TranslationPricing;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties({
    TranslatorProperties.class,
    TranslationPricing.class,
    RetentionProperties.class,
    HistoryProperties.class
})
public class TranslatorApplication {
    public static void main(String[] args) {
        SpringApplication.run(TranslatorApplication.class, args);
    }
}
