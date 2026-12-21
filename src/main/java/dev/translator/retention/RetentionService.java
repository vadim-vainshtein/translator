package dev.translator.retention;

import dev.translator.history.TranslationHistoryService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Removes finished records that limits, sessions, and cost totals no longer need. */
@Service
public class RetentionService {
    private static final Logger log = LoggerFactory.getLogger(RetentionService.class);
    private static final int MAX_BATCHES = 1000;

    private final RetentionRepository repository;
    private final RetentionProperties retention;
    private final TranslationHistoryService history;
    private final TransactionTemplate transactions;

    public RetentionService(
            RetentionRepository repository,
            RetentionProperties retention,
            TranslationHistoryService history,
            PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.retention = retention;
        this.history = history;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Scheduled(
            initialDelayString = "${translator.retention.initial-delay:5m}",
            fixedDelayString = "${translator.retention.interval:1h}")
    public void purge() {
        int requests = 0;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            Integer purged = transactions.execute(status -> purgeRequestBatch());
            if (purged == null || purged == 0) {
                break;
            }
            requests += purged;
        }
        Integer sessions = transactions.execute(status -> purgeSessionsAndUsage());
        history.trimAll();
        if (requests > 0 || (sessions != null && sessions > 0)) {
            log.info("Retention removed requests={} sessions={}", requests, sessions);
        }
    }

    private int purgeRequestBatch() {
        if (!repository.tryPurgeLock()) {
            return 0;
        }
        repository.lockDeploymentQuota();
        return repository.purgeTranslationRequests(retention.translationRequests());
    }

    private int purgeSessionsAndUsage() {
        if (!repository.tryPurgeLock()) {
            return 0;
        }
        repository.purgeUsageDays(retention.usageDays());
        return repository.purgeEndedSessions(retention.endedSessions());
    }
}
