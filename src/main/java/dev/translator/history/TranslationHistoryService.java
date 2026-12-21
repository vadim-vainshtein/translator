package dev.translator.history;

import dev.translator.history.TranslationHistoryRepository.HistoryEntry;
import dev.translator.history.TranslationHistoryRepository.NewEntry;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** Keeps the most recent translations of each account. */
@Service
public class TranslationHistoryService {
    private final TranslationHistoryRepository repository;
    private final int limit;

    public TranslationHistoryService(
            TranslationHistoryRepository repository, HistoryProperties properties) {
        this.repository = repository;
        this.limit = properties.limit();
    }

    /** Saves the newest entry; a repeated translation moves to the top instead of duplicating. */
    @Transactional
    public void remember(String account, NewEntry entry) {
        if (limit == 0) {
            return;
        }
        repository.lockAccount(account);
        repository.deleteRepeated(account, entry.text(), entry.targetLanguage());
        repository.insert(account, entry);
        repository.trim(account, limit);
    }

    public History recent(String account) {
        return new History(limit, repository.findRecent(account, limit));
    }

    @Transactional
    public void clear(String account) {
        repository.lockAccount(account);
        repository.deleteAll(account);
    }

    @Transactional
    public int trimAll() {
        repository.lockAccountsOverLimit(limit);
        return repository.trimAll(limit);
    }

    public record History(int limit, List<HistoryEntry> entries) {}
}
