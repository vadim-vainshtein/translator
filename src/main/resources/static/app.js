"use strict";

(() => {
    const element = (id) => document.getElementById(id);
    const ui = {
        authPanel: element("auth-panel"), authForm: element("auth-form"),
        authSubmit: element("auth-submit"),
        authMessage: element("auth-message"), username: element("username"),
        password: element("password"), workspace: element("workspace"),
        accountMenu: element("account-menu"), accountSummary: element("account-summary"),
        logout: element("logout"), manageUsers: element("manage-users"),
        usersDialog: element("users-dialog"), usersClose: element("users-close"), userList: element("user-list"),
        createUserForm: element("create-user-form"),
        createUserSubmit: element("create-user-submit"), createUserMessage: element("create-user-message"),
        newUsername: element("new-username"), newPassword: element("new-password"),
        changePassword: element("change-password"), changePasswordDialog: element("change-password-dialog"),
        changePasswordForm: element("change-password-form"), changePasswordSubmit: element("change-password-submit"),
        changePasswordCancel: element("change-password-cancel"),
        changePasswordMessage: element("change-password-message"), currentPassword: element("current-password"),
        replacementPassword: element("replacement-password"), confirmPassword: element("confirm-password"),
        model: element("model"), modelDescription: element("model-description"), reloadModels: element("reload-models"),
        totalCost: element("total-cost"), requestCost: element("request-cost"),
        sourceLanguage: element("source-language"), targetLanguage: element("target-language"),
        languageOptions: element("language-options"),
        manualSource: element("manual-source"), detectSource: element("detect-source-language"),
        detectedLanguage: element("detected-language"),
        source: element("source-text"), result: element("result-text"),
        includeUsage: element("include-usage"), details: element("translation-details"),
        alternatives: element("translation-alternatives"), examples: element("usage-examples"),
        sourceCount: element("source-count"), inputLimit: element("input-limit"),
        resultStatus: element("result-status"), translate: element("translate"),
        swap: element("swap"), clear: element("clear"), copy: element("copy"),
        message: element("translation-message"),
        historyPanel: element("history-panel"), historyList: element("history-list"),
        historyHint: element("history-hint"), clearHistory: element("clear-history")
    };
    // Used until the server list arrives, and if it cannot be loaded.
    const defaultLanguages = [
        ["en", "Английский"], ["ru", "Русский"], ["kk", "Казахский"], ["de", "Немецкий"],
        ["fr", "Французский"], ["es", "Испанский"], ["it", "Итальянский"], ["pt", "Португальский"],
        ["zh", "Китайский"], ["ja", "Японский"], ["ko", "Корейский"], ["ar", "Арабский"],
        ["hi", "Хинди"], ["uk", "Украинский"], ["tr", "Турецкий"]
    ];
    const messages = {
        USERNAME_UNAVAILABLE: "Это имя пользователя уже занято. Выберите другое.",
        INVALID_CREDENTIALS: "Неверное имя пользователя или пароль.",
        ACCOUNT_DISABLED: "Аккаунт отключён. Обратитесь к администратору.",
        INVALID_CURRENT_PASSWORD: "Текущий пароль неверен.",
        PASSWORD_UNCHANGED: "Новый пароль должен отличаться от текущего.",
        INVALID_REQUEST: "Проверьте введённые данные и ограничения полей.",
        UNSUPPORTED_LANGUAGE: "Проверьте название языка или выберите его из списка.",
        UNKNOWN_MODEL: "Модель больше недоступна. Загрузите список моделей снова.",
        MODEL_FORBIDDEN: "У вашего аккаунта нет доступа к этой модели.",
        TEXT_TOO_LARGE: "Текст превышает лимит выбранной модели. Сократите его.",
        REQUEST_TOO_LARGE: "Запрос слишком большой. Сократите исходный текст.",
        RATE_LIMIT: "Слишком много запросов. Подождите минуту и попробуйте снова.",
        AUTH_RATE_LIMIT: "Слишком много попыток. Подождите минуту и попробуйте снова.",
        CONCURRENCY_LIMIT: "Предыдущие переводы ещё выполняются. Попробуйте немного позже.",
        GLOBAL_CONCURRENCY_LIMIT: "Сервис занят. Попробуйте немного позже.",
        DAILY_QUOTA: "Дневной лимит переводов вашего аккаунта исчерпан.",
        GLOBAL_DAILY_QUOTA: "Дневной бюджет сервиса исчерпан. Попробуйте позже.",
        UPLOAD_CAPACITY: "Сервис занят. Попробуйте немного позже.",
        PROVIDER_BUSY: "Сервис перевода временно занят. Попробуйте позже.",
        PROVIDER_TIMEOUT: "Сервис перевода не успел ответить. Повторите запрос вручную, когда будете готовы.",
        PROVIDER_ERROR: "Сервис перевода временно недоступен. Попробуйте позже.",
        INVALID_PROVIDER_RESPONSE: "Не удалось получить корректный перевод. Попробуйте позже.",
        USER_NOT_FOUND: "Пользователь не найден. Обновите список.",
        ADMINISTRATOR_PROTECTED: "Учётную запись администратора здесь изменить нельзя."
    };
    const state = {
        session: null, models: [], authBusy: false, creatingUser: false,
        translating: false, loadingWorkspace: false, refresh: null, detectedSource: null, costRevision: 0,
        history: { limit: 0, entries: [] }, historyRevision: 0
    };
    const sessionStore = new BrowserSessionStore();
    const includeUsagePreferenceKey = "translator.includeUsage";
    const localHistoryPrefix = "translator.history.";
    const languageNames = new Map(defaultLanguages);
    const localizedLanguages = new Intl.DisplayNames(["ru"], { type: "language" });
    const usd = new Intl.NumberFormat("ru-RU", { maximumSignificantDigits: 4 });
    const passwordFields = [ui.currentPassword, ui.replacementPassword, ui.confirmPassword];
    const bytes = (value) => new TextEncoder().encode(value).length;
    const number = (value) => value.toLocaleString("ru-RU");

    class RequestError extends Error {
        constructor(message, status = 0, requestId = "") {
            super(requestId ? `${message} Код запроса: ${requestId}.` : message);
            this.status = status;
        }
    }

    function showMessage(target, text = "", success = false) {
        target.textContent = text;
        target.hidden = !text;
        target.classList.toggle("success", success);
    }

    function selectedModel() {
        return state.models.find((model) => model.id === ui.model.value);
    }

    // Accepts a code, a suggested name, or any other language name the server validates.
    function languageValue(input) {
        const typed = input.value.trim();
        for (const [code, name] of languageNames) {
            if (name.toLocaleLowerCase("ru") === typed.toLocaleLowerCase("ru")) {
                return code;
            }
        }
        return typed;
    }

    function setLanguage(input, value) {
        input.value = languageNames.get(value) ?? value;
    }

    function setLanguageOptions(languages) {
        languageNames.clear();
        for (const [code, name] of languages) {
            languageNames.set(code, name);
        }
        ui.languageOptions.replaceChildren(...languages.map(([, name]) => new Option(name, name)));
    }

    function detectedLanguageLabel(code) {
        if (code === "und") {
            return "Не удалось определить язык";
        }
        const name = languageNames.get(code) ?? (/^[a-z]{2,3}$/.test(code)
            ? localizedLanguages.of(code) : code);
        return `Определённый язык: ${name}`;
    }

    function validCost(value) {
        return Number.isFinite(value) && value >= 0;
    }

    function formatUsd(value) {
        return value === 0 ? "0 USD" : `${usd.format(value)} USD`;
    }

    function inputAllowed() {
        const model = selectedModel();
        return Boolean(ui.source.value.trim()) && ui.source.value.length <= 10000
            && Boolean(model) && bytes(ui.source.value) <= model.maxInputBytes
            && (ui.detectSource.checked || Boolean(languageValue(ui.sourceLanguage)))
            && Boolean(languageValue(ui.targetLanguage));
    }

    function updateLanguageControls() {
        const auto = ui.detectSource.checked;
        const sourceStatus = state.detectedSource
            ? detectedLanguageLabel(state.detectedSource) : "Исходный язык определится при переводе";
        ui.manualSource.hidden = auto;
        ui.detectedLanguage.hidden = !auto;
        if (ui.detectedLanguage.textContent !== sourceStatus) {
            ui.detectedLanguage.textContent = sourceStatus;
        }
        ui.detectSource.disabled = state.translating;
        ui.sourceLanguage.disabled = state.translating || auto;
        ui.targetLanguage.disabled = state.translating;
        const source = auto ? state.detectedSource : languageValue(ui.sourceLanguage);
        const target = languageValue(ui.targetLanguage);
        ui.swap.disabled = state.translating || !source || (auto && source === "und") || !target;
    }

    function updateModelDescription() {
        const model = selectedModel();
        ui.modelDescription.textContent = model?.description ?? "";
    }

    function updateControls() {
        const busy = state.authBusy || state.creatingUser || state.loadingWorkspace || state.translating;
        const signedIn = Boolean(state.session);
        ui.authPanel.hidden = signedIn;
        ui.workspace.hidden = !signedIn;
        ui.accountSummary.textContent = state.session?.username || "Аккаунт";
        ui.logout.disabled = busy;
        ui.changePassword.disabled = busy;
        ui.changePasswordSubmit.disabled = busy;
        for (const input of passwordFields) {
            input.disabled = busy;
        }
        ui.authSubmit.disabled = busy;
        ui.username.disabled = busy;
        ui.password.disabled = busy;
        ui.manageUsers.hidden = !state.session?.canManageUsers;
        ui.createUserSubmit.disabled = busy;
        ui.newUsername.disabled = busy;
        ui.newPassword.disabled = busy;
        ui.model.disabled = busy || !signedIn || state.models.length === 0;
        ui.reloadModels.disabled = busy;
        ui.clearHistory.disabled = state.authBusy || state.loadingWorkspace;
        ui.source.disabled = state.translating;
        ui.includeUsage.disabled = state.translating;
        updateLanguageControls();
        ui.clear.disabled = state.translating || !ui.source.value;
        ui.copy.disabled = state.translating || !ui.result.value;
        ui.translate.disabled = busy || !signedIn || !inputAllowed();
        ui.translate.textContent = state.translating ? "Переводим…" : "Перевести";
        ui.sourceCount.textContent = `${number(ui.source.value.length)} / 10 000 символов`;
        const model = selectedModel();
        ui.inputLimit.textContent = model
            ? `${number(bytes(ui.source.value))} / ${number(model.maxInputBytes)} байт · до 10 000 символов`
            : "До 10 000 символов. Лимит в байтах зависит от модели.";
        ui.source.setCustomValidity(model && bytes(ui.source.value) > model.maxInputBytes
            ? "Текст превышает лимит модели в байтах." : "");
        ui.result.setAttribute("aria-busy", String(state.translating));
    }

    async function request(path, { body, token, method } = {}) {
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), 45000);
        const headers = { Accept: "application/json" };
        if (body !== undefined) {
            headers["Content-Type"] = "application/json";
        }
        if (token) {
            headers.Authorization = `Bearer ${token}`;
        }
        try {
            const response = await fetch(path, {
                method: method ?? (body === undefined ? "GET" : "POST"), headers,
                body: body === undefined ? undefined : JSON.stringify(body),
                cache: "no-store", credentials: "omit", signal: controller.signal
            });
            const payload = response.status === 204 ? null : await response.json().catch(() => null);
            if (!response.ok) {
                const fallback = response.status === 429
                    ? "Слишком много запросов. Подождите и попробуйте снова."
                    : response.status === 401 ? "Войдите в аккаунт снова."
                    : response.status === 403 ? "Доступ запрещён. Проверьте права аккаунта."
                    : `Запрос не выполнен (HTTP ${response.status}). Попробуйте позже.`;
                const known = messages[payload?.code];
                // Support codes help find unexpected failures in server logs.
                const requestId = !known && typeof payload?.requestId === "string" ? payload.requestId : "";
                throw new RequestError(known || fallback, response.status, requestId);
            }
            return payload;
        } catch (error) {
            if (error instanceof RequestError) {
                throw error;
            }
            throw new RequestError(error.name === "AbortError"
                ? "Время ожидания истекло. Результат запроса неизвестен; повторите его вручную."
                : "Нет связи с сервером. Проверьте подключение. Запрос не повторён автоматически.");
        } finally {
            clearTimeout(timer);
        }
    }

    function scopes(accessToken) {
        try {
            const payload = accessToken.split(".")[1].replace(/-/g, "+").replace(/_/g, "/");
            const { scope } = JSON.parse(atob(payload));
            return typeof scope === "string" ? scope.split(" ") : [];
        } catch {
            return [];
        }
    }

    function saveSession(tokens, username = ui.username.value) {
        if (!tokens?.accessToken || !tokens?.refreshToken || !Number.isFinite(tokens.expiresIn)) {
            throw new RequestError("Сервер вернул некорректную сессию. Войдите снова.");
        }
        sessionStore.save(tokens.refreshToken, username);
        const granted = scopes(tokens.accessToken);
        state.session = {
            ...tokens,
            username,
            expiresAt: Date.now() + tokens.expiresIn * 1000,
            canManageUsers: granted.includes("users:manage")
        };
    }

    function clearSession() {
        let cleanupWarning = "";
        try {
            sessionStore.clear();
        } catch {
            cleanupWarning = "Не удалось удалить сохранённый вход из хранилища браузера.";
        }
        state.session = null;
        state.costRevision++;
        state.models = [];
        ui.createUserForm.reset();
        ui.newPassword.setCustomValidity("");
        showMessage(ui.createUserMessage);
        ui.userList.replaceChildren();
        closeDialog(ui.usersDialog);
        closePasswordChange();
        ui.accountMenu.open = false;
        ui.model.replaceChildren(new Option("Загрузка…", ""));
        ui.totalCost.textContent = "";
        invalidateResult();
        resetHistory();
        return cleanupWarning;
    }

    async function refreshSession() {
        if (!state.session) {
            throw new RequestError("Войдите в аккаунт, чтобы продолжить.", 401);
        }
        if (!state.refresh) {
            const { refreshToken, username } = state.session;
            state.refresh = (async () => {
                try {
                    sessionStore.clear();
                    saveSession(await request("/v1/auth/refresh", { body: { refreshToken } }), username);
                } catch (error) {
                    // A lost response may have consumed the single-use token. Never replay it.
                    const cleanupWarning = clearSession();
                    showMessage(ui.authMessage, "Не удалось обновить сессию. Войдите снова. "
                        + error.message + " " + cleanupWarning);
                    throw error;
                }
            })().finally(() => { state.refresh = null; });
        }
        return state.refresh;
    }

    async function authenticatedRequest(path, body, method) {
        if (!state.session) {
            throw new RequestError("Войдите в аккаунт, чтобы продолжить.", 401);
        }
        let refreshed = false;
        if (Date.now() >= state.session.expiresAt - 5000) {
            await refreshSession();
            refreshed = true;
        }
        try {
            return await request(path, { body, method, token: state.session.accessToken });
        } catch (error) {
            if (error.status !== 401) {
                throw error;
            }
            if (!refreshed) {
                await refreshSession();
                try {
                    return await request(path, { body, method, token: state.session.accessToken });
                } catch (retryError) {
                    if (retryError.status !== 401) {
                        throw retryError;
                    }
                }
            }
            clearSession();
            showMessage(ui.authMessage, "Сессия завершена. Войдите снова.");
            throw new RequestError("Сессия завершена. Войдите снова.", 401);
        }
    }

    const providerLabels = { openai: "OpenAI", anthropic: "Claude (Anthropic)" };

    function modelOptions(models) {
        const providers = [...new Set(models.map((model) => model.provider))];
        if (providers.length < 2) {
            return models.map((model) => new Option(model.name, model.id));
        }
        return providers.map((provider) => {
            const group = document.createElement("optgroup");
            group.label = providerLabels[provider] ?? provider;
            group.append(...models
                .filter((model) => model.provider === provider)
                .map((model) => new Option(model.name, model.id)));
            return group;
        });
    }

    async function loadModels() {
        const models = await authenticatedRequest("/v1/models");
        if (!Array.isArray(models) || models.some((model) => !model?.id || !model.name
            || !Number.isInteger(model.maxInputBytes) || model.maxInputBytes <= 0)) {
            throw new RequestError("Сервер вернул некорректный список моделей.");
        }
        const previous = ui.model.value;
        state.models = models;
        ui.model.replaceChildren(...modelOptions(models));
        if (models.some((model) => model.id === previous)) {
            ui.model.value = previous;
        }
        updateModelDescription();
        if (!models.length) {
            ui.model.add(new Option("Нет доступных моделей", ""));
            throw new RequestError("Для аккаунта нет доступных моделей. Обратитесь к администратору.");
        }
    }

    async function loadLanguages() {
        try {
            const languages = await authenticatedRequest("/v1/languages");
            if (Array.isArray(languages) && languages.length && languages.every((language) =>
                typeof language?.code === "string" && typeof language?.name === "string")) {
                const source = languageValue(ui.sourceLanguage);
                const target = languageValue(ui.targetLanguage);
                setLanguageOptions(languages.map(({ code, name }) => [code, name]));
                setLanguage(ui.sourceLanguage, source);
                setLanguage(ui.targetLanguage, target);
            }
        } catch {
            // The built-in suggestions stay available; any language name can still be typed.
        }
    }

    async function loadCost() {
        const token = state.session?.accessToken;
        if (!token) {
            return;
        }
        const revision = ++state.costRevision;
        let label;
        try {
            const summary = await request("/v1/translation-cost", { token });
            if (!validCost(summary?.totalCostUsd) || !Number.isInteger(summary.unpricedRequests)
                || summary.unpricedRequests < 0) {
                throw new RequestError("Сервер вернул некорректную стоимость.");
            }
            const unpriced = summary.unpricedRequests
                ? ` · без расчёта: ${number(summary.unpricedRequests)}` : "";
            label = `Учтено по аккаунту: ${formatUsd(summary.totalCostUsd)}${unpriced}`;
        } catch {
            label = "Общая стоимость недоступна";
        }
        if (revision === state.costRevision) {
            ui.totalCost.textContent = label;
        }
    }

    async function loadWorkspace() {
        state.loadingWorkspace = true;
        ui.totalCost.textContent = "Загрузка стоимости…";
        updateControls();
        try {
            await loadModels();
        } finally {
            state.loadingWorkspace = false;
            updateControls();
            void loadHistory();
            void loadLanguages();
            void loadCost();
        }
    }

    function invalidateResult() {
        state.detectedSource = null;
        ui.requestCost.hidden = true;
        ui.requestCost.textContent = "";
        ui.result.value = "";
        renderUsage();
        ui.resultStatus.textContent = "Готов к работе";
        showMessage(ui.message);
        updateControls();
    }

    function usageText(tag, text) {
        const line = document.createElement(tag);
        line.dir = "auto";
        line.textContent = text;
        return line;
    }

    function renderUsage({ alternatives = [], examples = [] } = {}) {
        ui.alternatives.replaceChildren(...alternatives.map((text) => usageText("li", text)));
        ui.examples.replaceChildren(...examples.map(({ sourceText, translatedText }) => {
            const example = document.createElement("li");
            example.append(usageText("span", sourceText), usageText("span", translatedText));
            return example;
        }));
        ui.alternatives.parentElement.hidden = alternatives.length === 0;
        ui.examples.parentElement.hidden = examples.length === 0;
        ui.details.hidden = alternatives.length === 0 && examples.length === 0;
    }

    function validHistory(history) {
        return Number.isInteger(history?.limit) && Array.isArray(history.entries)
            && history.entries.every((entry) => typeof entry?.text === "string"
                && typeof entry.translatedText === "string" && typeof entry.sourceLanguage === "string"
                && typeof entry.targetLanguage === "string");
    }

    async function loadHistory() {
        const token = state.session?.accessToken;
        if (!token) {
            return;
        }
        const revision = ++state.historyRevision;
        try {
            const history = await request("/v1/translation-history", { token });
            if (revision === state.historyRevision && validHistory(history)) {
                state.history = history;
                renderHistory();
            }
        } catch {
            // History is a convenience; the list already on the page stays usable.
        }
    }

    async function clearHistory() {
        if (ui.clearHistory.disabled) {
            return;
        }
        // Blocks signing out, so the request cannot be retried under another account.
        state.authBusy = true;
        showMessage(ui.message);
        updateControls();
        try {
            await authenticatedRequest("/v1/translation-history", undefined, "DELETE");
            resetHistory();
            // A translation that finished meanwhile may already be saved again.
            void loadHistory();
        } catch (error) {
            if (state.session) {
                showMessage(ui.message, `Не удалось очистить историю. ${error.message}`);
            }
        } finally {
            state.authBusy = false;
            updateControls();
        }
    }

    // Raising the revision discards a list that was requested before the reset.
    function resetHistory() {
        state.historyRevision++;
        state.history = { limit: 0, entries: [] };
        renderHistory();
    }

    // Earlier versions kept translated texts in this browser; the server stores them now.
    function removeLocalHistory() {
        try {
            for (const key of Object.keys(localStorage)) {
                if (key.startsWith(localHistoryPrefix)) {
                    localStorage.removeItem(key);
                }
            }
        } catch {
            // Without storage access there is nothing to remove.
        }
    }

    function renderHistory() {
        const { limit, entries } = state.history;
        ui.historyHint.textContent = `Последние переводы, не больше ${number(limit)}. `
            + "Хранятся на сервере и доступны после входа с любого устройства.";
        ui.historyPanel.hidden = entries.length === 0;
        ui.historyList.replaceChildren(...entries.map((entry) => {
            const item = document.createElement("li");
            const restore = document.createElement("button");
            restore.type = "button";
            restore.className = "history-item";
            restore.append(
                usageText("span", entry.text.slice(0, 160)),
                usageText("span", entry.translatedText.slice(0, 160)));
            restore.addEventListener("click", () => restoreHistory(entry));
            item.append(restore);
            return item;
        }));
    }

    function restoreHistory(entry) {
        if (state.translating) {
            return;
        }
        ui.detectSource.checked = Boolean(entry.sourceLanguageDetected);
        if (!entry.sourceLanguageDetected) {
            setLanguage(ui.sourceLanguage, entry.sourceLanguage);
        }
        setLanguage(ui.targetLanguage, entry.targetLanguage);
        ui.source.value = entry.text;
        invalidateResult();
        state.detectedSource = entry.sourceLanguageDetected ? entry.sourceLanguage : null;
        ui.result.value = entry.translatedText;
        ui.resultStatus.textContent = "Перевод из истории";
        updateControls();
        ui.source.focus();
    }

    function validatePassword(input) {
        if (bytes(input.value) <= 72) {
            return true;
        }
        input.setCustomValidity("Пароль не должен превышать 72 байта UTF-8.");
        input.reportValidity();
        return false;
    }

    function openDialog(dialog) {
        ui.accountMenu.open = false;
        if (!dialog.open && typeof dialog.showModal === "function") {
            dialog.showModal();
        }
    }

    function closeDialog(dialog) {
        if (dialog.open && typeof dialog.close === "function") {
            dialog.close();
        }
    }

    function closePasswordChange() {
        ui.changePasswordForm.reset();
        for (const input of passwordFields) {
            input.setCustomValidity("");
        }
        showMessage(ui.changePasswordMessage);
        closeDialog(ui.changePasswordDialog);
    }

    function validatePasswordChange() {
        if (!validatePassword(ui.currentPassword) || !validatePassword(ui.replacementPassword)) {
            return false;
        }
        if (ui.replacementPassword.value !== ui.confirmPassword.value) {
            ui.confirmPassword.setCustomValidity("Новые пароли не совпадают.");
            ui.confirmPassword.reportValidity();
            return false;
        }
        return true;
    }

    function actionButton(text, action) {
        const button = document.createElement("button");
        button.type = "button";
        button.className = "text-button";
        button.textContent = text;
        button.addEventListener("click", action);
        return button;
    }

    function userRow(account) {
        const item = document.createElement("li");
        item.className = "user-row";
        const details = document.createElement("div");
        const name = usageText("strong", account.username);
        const sessions = account.activeSessions === 1 ? "1 активный сеанс"
            : `активных сеансов: ${number(account.activeSessions)}`;
        const status = usageText("span", [
            account.administrator ? "администратор" : null,
            account.disabled ? "отключён" : null,
            sessions
        ].filter(Boolean).join(" · "));
        status.className = "hint";
        details.append(name, status);
        item.append(details);
        if (account.administrator) {
            return item;
        }
        const actions = document.createElement("div");
        actions.className = "user-actions";
        const path = `/v1/admin/users/${encodeURIComponent(account.id)}`;
        actions.append(
            actionButton(account.disabled ? "Включить" : "Отключить", () => runUserAction(
                `${path}/${account.disabled ? "enable" : "disable"}`, {},
                account.disabled ? `${account.username}: аккаунт включён.`
                    : `${account.username}: аккаунт отключён, сеансы завершены.`)),
            actionButton("Завершить сеансы", () => runUserAction(
                `${path}/revoke-sessions`, {}, `${account.username}: все сеансы завершены.`)),
            actionButton("Новый пароль", () => toggleResetForm(item, account, path)));
        item.append(actions);
        return item;
    }

    function toggleResetForm(item, account, path) {
        const existing = item.querySelector("form");
        if (existing) {
            existing.remove();
            return;
        }
        const form = document.createElement("form");
        form.className = "reset-form";
        const input = document.createElement("input");
        input.type = "password";
        input.required = true;
        input.minLength = 12;
        input.maxLength = 72;
        input.autocomplete = "new-password";
        input.setAttribute("aria-label", `Новый пароль для ${account.username}`);
        input.placeholder = "Новый пароль, от 12 символов";
        const submit = document.createElement("button");
        submit.type = "submit";
        submit.className = "button button-primary";
        submit.textContent = "Сохранить";
        form.append(input, submit);
        form.addEventListener("submit", async (event) => {
            event.preventDefault();
            if (!validatePassword(input)) {
                return;
            }
            const body = { newPassword: input.value };
            input.value = "";
            await runUserAction(`${path}/password`, body,
                `${account.username}: пароль изменён, сеансы завершены.`);
            body.newPassword = "";
        });
        item.append(form);
        input.focus();
    }

    async function runUserAction(path, body, success) {
        showMessage(ui.createUserMessage);
        try {
            await authenticatedRequest(path, body);
            showMessage(ui.createUserMessage, success, true);
            await loadUsers();
        } catch (error) {
            if (state.session) {
                showMessage(ui.createUserMessage, error.message);
            }
        }
    }

    async function loadUsers() {
        const accounts = await authenticatedRequest("/v1/admin/users");
        if (!Array.isArray(accounts)) {
            throw new RequestError("Сервер вернул некорректный список пользователей.");
        }
        ui.userList.replaceChildren(...accounts.map(userRow));
    }

    ui.password.addEventListener("input", () => ui.password.setCustomValidity(""));
    ui.authForm.addEventListener("submit", async (event) => {
        event.preventDefault();
        if (ui.authSubmit.disabled || !validatePassword(ui.password)) {
            return;
        }
        state.authBusy = true;
        showMessage(ui.authMessage);
        showMessage(ui.message);
        const body = { username: ui.username.value, password: ui.password.value };
        updateControls();
        ui.authSubmit.textContent = "Подождите…";
        try {
            saveSession(await request("/v1/auth/login", { body }));
            ui.password.value = "";
            await loadWorkspace();
            ui.source.focus();
        } catch (error) {
            showMessage(state.session ? ui.message : ui.authMessage, error.message);
        } finally {
            body.password = "";
            state.authBusy = false;
            ui.authSubmit.textContent = "Войти";
            updateControls();
        }
    });

    ui.manageUsers.addEventListener("click", async () => {
        openDialog(ui.usersDialog);
        ui.newUsername.focus();
        showMessage(ui.createUserMessage);
        try {
            await loadUsers();
        } catch (error) {
            if (state.session) {
                showMessage(ui.createUserMessage, error.message);
            }
        }
    });
    ui.usersClose.addEventListener("click", () => closeDialog(ui.usersDialog));

    ui.newPassword.addEventListener("input", () => ui.newPassword.setCustomValidity(""));
    ui.createUserForm.addEventListener("submit", async (event) => {
        event.preventDefault();
        if (!state.session?.canManageUsers || ui.createUserSubmit.disabled || !validatePassword(ui.newPassword)) {
            return;
        }
        state.creatingUser = true;
        showMessage(ui.createUserMessage);
        updateControls();
        const body = { username: ui.newUsername.value, password: ui.newPassword.value };
        try {
            await authenticatedRequest("/v1/auth/register", body);
            ui.createUserForm.reset();
            showMessage(ui.createUserMessage, `Пользователь ${body.username} создан.`, true);
            await loadUsers();
        } catch (error) {
            if (state.session) {
                showMessage(ui.createUserMessage, error.message);
            }
        } finally {
            body.password = "";
            ui.newPassword.value = "";
            state.creatingUser = false;
            updateControls();
        }
    });

    ui.changePassword.addEventListener("click", () => {
        openDialog(ui.changePasswordDialog);
        ui.currentPassword.focus();
    });
    ui.changePasswordCancel.addEventListener("click", closePasswordChange);

    ui.currentPassword.addEventListener("input", () => ui.currentPassword.setCustomValidity(""));
    ui.replacementPassword.addEventListener("input", () => {
        ui.replacementPassword.setCustomValidity("");
        ui.confirmPassword.setCustomValidity("");
    });
    ui.confirmPassword.addEventListener("input", () => ui.confirmPassword.setCustomValidity(""));
    ui.changePasswordForm.addEventListener("submit", async (event) => {
        event.preventDefault();
        if (!state.session || ui.changePasswordSubmit.disabled || !validatePasswordChange()) {
            return;
        }
        state.authBusy = true;
        showMessage(ui.changePasswordMessage);
        updateControls();
        const body = {
            currentPassword: ui.currentPassword.value,
            newPassword: ui.replacementPassword.value
        };
        try {
            await authenticatedRequest("/v1/auth/change-password", body);
            clearSession();
            showMessage(ui.authMessage, "Пароль изменён. Войдите с новым паролем.", true);
        } catch (error) {
            if (state.session) {
                showMessage(ui.changePasswordMessage, error.message);
            }
        } finally {
            body.currentPassword = "";
            body.newPassword = "";
            ui.changePasswordForm.reset();
            state.authBusy = false;
            updateControls();
            if (!state.session) {
                ui.password.focus();
            }
        }
    });

    ui.reloadModels.addEventListener("click", async () => {
        showMessage(ui.message);
        try {
            await loadWorkspace();
        } catch (error) {
            showMessage(ui.message, error.message);
        }
    });

    ui.logout.addEventListener("click", async () => {
        if (ui.logout.disabled || !state.session) {
            return;
        }
        const refreshToken = state.session.refreshToken;
        state.authBusy = true;
        updateControls();
        const cleanupWarning = clearSession();
        let warning = "";
        try {
            await request("/v1/auth/logout", { body: { refreshToken } });
        } catch (error) {
            warning = "Вход в этой вкладке завершён, но сервер не подтвердил отзыв сессии. " + error.message;
        } finally {
            state.authBusy = false;
            warning = [warning, cleanupWarning].filter(Boolean).join(" ");
            showMessage(ui.authMessage, warning || "Вы вышли из аккаунта.", !warning);
            ui.username.focus();
            updateControls();
        }
    });

    ui.translate.addEventListener("click", async () => {
        if (ui.translate.disabled) {
            return;
        }
        const detectSourceLanguage = ui.detectSource.checked;
        const body = {
            text: ui.source.value, detectSourceLanguage,
            includeUsage: ui.includeUsage.checked || undefined,
            sourceLanguage: detectSourceLanguage ? undefined : languageValue(ui.sourceLanguage),
            targetLanguage: languageValue(ui.targetLanguage), model: ui.model.value
        };
        state.translating = true;
        invalidateResult();
        ui.resultStatus.textContent = "Переводим текст…";
        try {
            const result = await authenticatedRequest("/v1/translations", body);
            if (typeof result?.translatedText !== "string" || (detectSourceLanguage
                && (typeof result.sourceLanguage !== "string" || !result.sourceLanguage.trim()))) {
                throw new RequestError("Сервер вернул некорректный перевод. Повторите запрос вручную.");
            }
            ui.result.value = result.translatedText;
            if (body.includeUsage) {
                renderUsage(result);
            }
            ui.resultStatus.textContent = "Перевод готов";
            state.detectedSource = detectSourceLanguage ? result.sourceLanguage : null;
            ui.requestCost.textContent = validCost(result.costUsd)
                ? `Стоимость перевода: ${formatUsd(result.costUsd)}`
                : "Стоимость перевода недоступна";
            ui.requestCost.hidden = false;
            void loadHistory();
        } catch (error) {
            ui.resultStatus.textContent = "Перевод не выполнен";
            showMessage(ui.message, error.message);
        } finally {
            state.translating = false;
            updateControls();
            void loadCost();
        }
    });

    ui.copy.addEventListener("click", async () => {
        try {
            await navigator.clipboard.writeText(ui.result.value);
            ui.resultStatus.textContent = "Перевод скопирован";
        } catch {
            ui.result.focus();
            ui.result.select();
            ui.resultStatus.textContent = "Текст выделен. Нажмите Ctrl + C для копирования.";
        }
    });
    ui.clear.addEventListener("click", () => {
        ui.source.value = "";
        invalidateResult();
        ui.source.focus();
    });
    ui.clearHistory.addEventListener("click", clearHistory);
    ui.swap.addEventListener("click", () => {
        const previousSource = ui.detectSource.checked ? state.detectedSource
            : languageValue(ui.sourceLanguage);
        const previousTarget = languageValue(ui.targetLanguage);
        ui.detectSource.checked = false;
        setLanguage(ui.sourceLanguage, previousTarget);
        setLanguage(ui.targetLanguage, previousSource);
        if (ui.result.value && ui.result.value.length <= 10000) {
            ui.source.value = ui.result.value;
        }
        invalidateResult();
    });
    ui.source.addEventListener("input", invalidateResult);
    ui.detectSource.addEventListener("change", invalidateResult);
    ui.includeUsage.addEventListener("change", () => {
        try {
            localStorage.setItem(includeUsagePreferenceKey, String(ui.includeUsage.checked));
        } catch {
            // The checkbox still applies to translations on this page.
        }
        invalidateResult();
    });
    for (const input of [ui.sourceLanguage, ui.targetLanguage]) {
        input.addEventListener("input", invalidateResult);
        // Show every suggestion again when a field is focused with a finished value.
        input.addEventListener("focus", () => input.select?.());
    }
    ui.model.addEventListener("change", () => {
        updateModelDescription();
        invalidateResult();
    });
    ui.source.addEventListener("keydown", (event) => {
        if ((event.ctrlKey || event.metaKey) && event.key === "Enter") {
            event.preventDefault();
            ui.translate.click();
        }
    });

    setLanguageOptions(defaultLanguages);
    setLanguage(ui.sourceLanguage, "en");
    setLanguage(ui.targetLanguage, "ru");
    try {
        ui.includeUsage.checked = localStorage.getItem(includeUsagePreferenceKey) === "true";
    } catch {
        ui.includeUsage.checked = false;
    }
    async function restoreSession() {
        state.authBusy = true;
        updateControls();
        try {
            if (!await sessionStore.open()) {
                element("session-status").textContent =
                    "Сохранение входа недоступно. Используйте HTTPS и разрешите локальное хранилище.";
            }
            const saved = sessionStore.load();
            if (saved) {
                ui.username.value = saved.username;
                showMessage(ui.authMessage, "Восстановление сессии…");
                sessionStore.clear();
                saveSession(await request("/v1/auth/refresh", {
                    body: { refreshToken: saved.refreshToken }
                }), saved.username);
                showMessage(ui.authMessage);
                await loadWorkspace();
            }
        } catch (error) {
            if (!state.session) {
                showMessage(ui.authMessage, "Не удалось восстановить сессию. Войдите снова. " + error.message);
            } else {
                showMessage(ui.message, error.message);
            }
        } finally {
            state.authBusy = false;
            updateControls();
        }
    }

    removeLocalHistory();
    restoreSession();
})();
