package dev.translator.client;

import dev.translator.client.TranslationSession.SessionEnded;
import dev.translator.client.TranslationSession.LogoutFailure;
import dev.translator.client.TranslatorHttp.ApiFailure;
import dev.translator.client.TranslatorHttp.InvalidResponse;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.net.SocketTimeoutException;

public final class ClientMessages {
    private static final MathContext COST_PRECISION = new MathContext(4, RoundingMode.HALF_UP);

    private ClientMessages() {}

    /** Formats a cost with four significant digits, so small amounts stay readable. */
    public static String usd(BigDecimal cost) {
        if (cost == null) {
            return "недоступна";
        }
        if (cost.signum() == 0) {
            return "0 USD";
        }
        return cost.round(COST_PRECISION).stripTrailingZeros().toPlainString() + " USD";
    }

    public static String describe(Exception error) {
        if (error instanceof LogoutFailure failure) {
            String cleanup = failure.cleanupFailed ? " Не удалось удалить сохранённый вход." : "";
            String server = failure.revocationFailed
                    ? "Сервер не подтвердил завершение сессии."
                    : "Сессия завершена на сервере.";
            return server + cleanup;
        }
        if (error instanceof IllegalArgumentException) {
            return error.getMessage();
        }
        if (error instanceof SessionEnded) {
            return "Сессия завершена. Войдите снова.";
        }
        if (error instanceof ApiFailure failure) {
            return apiMessage(failure);
        }
        if (error instanceof InvalidResponse) {
            return "Сервер вернул неожиданный ответ.";
        }
        if (error instanceof SocketTimeoutException) {
            return "Время ожидания истекло. Результат запроса неизвестен.";
        }
        if (error instanceof IOException) {
            return "Не удалось обменяться данными с сервером. Проверьте адрес и подключение.";
        }
        return "Не удалось завершить операцию.";
    }

    private static String apiMessage(ApiFailure failure) {
        String known = knownApiMessage(failure.code);
        if (known != null) {
            return known;
        }
        String requestCode = failure.requestId.isEmpty() ? "" : " Код запроса: " + failure.requestId + ".";
        return statusMessage(failure.status) + requestCode;
    }

    private static String knownApiMessage(String code) {
        return switch (code) {
            case "INVALID_CREDENTIALS" -> "Неверное имя пользователя или пароль.";
            case "INVALID_REQUEST" -> "Проверьте введённые данные.";
            case "UNSUPPORTED_LANGUAGE" -> "Язык не поддерживается. Проверьте код или название языка.";
            case "UNKNOWN_MODEL" -> "Модель недоступна. Обновите список моделей.";
            case "TEXT_TOO_LARGE", "REQUEST_TOO_LARGE" -> "Текст слишком длинный для этой модели.";
            case "TRANSLATION_REFUSED" -> "Модель отклонила запрос на перевод.";
            case "DAILY_QUOTA", "GLOBAL_DAILY_QUOTA" -> "Дневной лимит переводов исчерпан.";
            case "ACCOUNT_DISABLED" -> "Аккаунт отключён. Обратитесь к администратору.";
            case "AUTH_RATE_LIMIT" -> "Слишком много попыток входа. Подождите минуту и попробуйте снова.";
            default -> null;
        };
    }

    private static String statusMessage(int status) {
        return switch (status) {
            case 401 -> "Сервер отклонил вход. Проверьте имя пользователя и пароль.";
            case 403 -> "У аккаунта недостаточно прав для этой операции.";
            case 429 -> "Слишком много запросов. Подождите и попробуйте снова.";
            default -> "Запрос не выполнен (HTTP " + status + ").";
        };
    }
}
