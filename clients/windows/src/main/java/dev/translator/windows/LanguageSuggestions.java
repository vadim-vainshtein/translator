package dev.translator.windows;

import dev.translator.client.TranslationSession.Language;

import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

import java.util.List;
import java.util.Locale;

/** Shows matching language names under a text field while the user types. */
final class LanguageSuggestions {
    private static final int MAX_SUGGESTIONS = 8;

    private final JTextField field;
    private final JPopupMenu popup = new JPopupMenu();
    private List<Language> languages = List.of();
    private boolean applying;

    private LanguageSuggestions(JTextField field) {
        this.field = field;
        popup.setFocusable(false);
    }

    static LanguageSuggestions attach(JTextField field) {
        LanguageSuggestions suggestions = new LanguageSuggestions(field);
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent event) {
                suggestions.scheduleUpdate();
            }

            @Override
            public void removeUpdate(DocumentEvent event) {
                suggestions.scheduleUpdate();
            }

            @Override
            public void changedUpdate(DocumentEvent event) {
                suggestions.scheduleUpdate();
            }
        });
        return suggestions;
    }

    void setLanguages(List<Language> available) {
        languages = List.copyOf(available);
    }

    private void scheduleUpdate() {
        if (!applying) {
            SwingUtilities.invokeLater(this::update);
        }
    }

    private void update() {
        popup.setVisible(false);
        popup.removeAll();
        String typed = field.getText().trim().toLowerCase(Locale.ROOT);
        if (typed.isEmpty() || !field.isFocusOwner()) {
            return;
        }
        List<Language> matches = languages.stream()
                .filter(language -> matches(language, typed))
                .limit(MAX_SUGGESTIONS)
                .toList();
        if (matches.isEmpty() || matches.size() == 1 && matches.getFirst().name().equalsIgnoreCase(typed)) {
            return;
        }
        for (Language language : matches) {
            JMenuItem item = new JMenuItem(language.name());
            item.addActionListener(event -> apply(language));
            popup.add(item);
        }
        popup.show(field, 0, field.getHeight());
    }

    private static boolean matches(Language language, String typed) {
        return language.name().toLowerCase(Locale.ROOT).startsWith(typed)
                || language.code().equalsIgnoreCase(typed);
    }

    private void apply(Language language) {
        applying = true;
        try {
            field.setText(language.name());
        } finally {
            applying = false;
        }
        field.requestFocusInWindow();
    }
}
