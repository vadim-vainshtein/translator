package dev.translator.translation;

import java.util.List;

/** Suggested languages shared by all clients; other language names remain accepted. */
public final class LanguageCatalog {
    private static final List<Language> LANGUAGES =
            List.of(
                    new Language("en", "Английский"),
                    new Language("ru", "Русский"),
                    new Language("kk", "Казахский"),
                    new Language("uk", "Украинский"),
                    new Language("be", "Белорусский"),
                    new Language("de", "Немецкий"),
                    new Language("fr", "Французский"),
                    new Language("es", "Испанский"),
                    new Language("it", "Итальянский"),
                    new Language("pt", "Португальский"),
                    new Language("nl", "Нидерландский"),
                    new Language("pl", "Польский"),
                    new Language("cs", "Чешский"),
                    new Language("sk", "Словацкий"),
                    new Language("sr", "Сербский"),
                    new Language("bg", "Болгарский"),
                    new Language("ro", "Румынский"),
                    new Language("hu", "Венгерский"),
                    new Language("el", "Греческий"),
                    new Language("sv", "Шведский"),
                    new Language("no", "Норвежский"),
                    new Language("da", "Датский"),
                    new Language("fi", "Финский"),
                    new Language("et", "Эстонский"),
                    new Language("lv", "Латышский"),
                    new Language("lt", "Литовский"),
                    new Language("tr", "Турецкий"),
                    new Language("az", "Азербайджанский"),
                    new Language("hy", "Армянский"),
                    new Language("ka", "Грузинский"),
                    new Language("uz", "Узбекский"),
                    new Language("ky", "Киргизский"),
                    new Language("tg", "Таджикский"),
                    new Language("he", "Иврит"),
                    new Language("ar", "Арабский"),
                    new Language("fa", "Персидский"),
                    new Language("hi", "Хинди"),
                    new Language("zh", "Китайский"),
                    new Language("ja", "Японский"),
                    new Language("ko", "Корейский"),
                    new Language("vi", "Вьетнамский"),
                    new Language("th", "Тайский"),
                    new Language("id", "Индонезийский"));

    private LanguageCatalog() {}

    public static List<Language> languages() {
        return LANGUAGES;
    }

    public record Language(String code, String name) {}
}
