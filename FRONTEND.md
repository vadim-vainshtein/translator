# Browser frontend

The application serves a Russian-language translation interface at
`http://localhost:8080/` (or the configured host and port). Start the service using
the existing instructions in [README.md](README.md), then open that address.
No Node.js installation, frontend build, or separate web server is needed.
The Maven build packages the HTML, CSS, and JavaScript with the application.

The page opens with a sign-in form only. Sign in with an existing account and its
current password; the workspace appears after a successful login. `ADMIN_PASSWORD`
sets the initial password for `admin`. Usernames and passwords follow the API
constraints, including the password limit of 72 UTF-8 bytes.

The toolbar holds the model, the **Варианты и примеры** switch, and the account
menu. The menu shows the account's recorded costs in USD and contains
**Сменить пароль** and **Выйти**. Changing the password opens a dialog that asks
for the current password and the new one twice; a successful change signs you out
in this tab. Administrators also see **Пользователи**, a dialog that creates
accounts and lists existing ones with buttons to disable or enable an account,
set a new password, and end all its sessions.

Type a language name or code in either language field; the list suggests the
languages returned by `/v1/languages`, and any other name is accepted as typed.
Use **Определить автоматически** to have the model identify the source language
during translation. The result shows the detected language.

Select a model by name; the description next to it explains what the model is
best for. Use **Перевести** or Ctrl+Enter (Command+Enter on macOS). The result can
be copied. The ⇄ button swaps the languages and, when the result fits the
character limit, uses it as the next source text. In automatic mode, swapping is
available after a language is detected. On narrow screens the translate button
stays at the bottom of the screen.

Enable **Варианты и примеры** to see alternate meanings for ambiguous words,
short expressions, and short standalone sentences. Usage examples appear for words
and short expressions. The browser remembers this setting when the page is closed
and reopened. The copy button copies the main translation.

Costs use the provider's token counts and the configured rates and are shown with
four significant digits. The workspace footer shows the cost of the current
result. The server validates languages, model limits, quotas, and permissions.
Errors the page cannot explain include the request code (`requestId`) that an
administrator can find in the server logs.

**Недавние переводы** lists the last translations of the signed-in account, 10 by
default. The server stores them with their texts, so the list survives sign-out and
follows the account to other browsers; translations made in the Windows and Android
clients appear in it too. **Очистить историю** deletes the list from the server.
Clicking an entry restores it without a new translation. `TRANSLATION_HISTORY_LIMIT`
changes the number of entries, and `0` turns history off. Lists that earlier versions
kept in the browser's local storage are deleted when the page opens.

The page follows the system light or dark theme, uses at least 12px text, and
keeps text contrast at 4.5:1 or higher.

The browser saves the refresh token and username in local storage and restores
the login after reloading or reopening the page. Passwords and access tokens stay
in page memory. Each tab exclusively owns its saved session using Web Locks.
New tabs restore an available saved session or accept a separate login when all
saved sessions are in use. Accounts can have any number of independent sessions.
**Выйти** removes and revokes only the current tab's session.

Persistence requires HTTPS or a loopback origin, Web Locks support, and writable
local storage. When these are unavailable, the footer reports that login lasts
only until the page is closed. Saved sessions belong to the browser profile and
origin. Use a trusted browser profile, and sign out to remove the saved login.
The server session lifetime applies, 30 days by default. Expired or revoked
sessions require sign-in. The saved credential is removed before refreshing so
single-use refresh tokens are never replayed after an uncertain outcome or page
closure during refresh. Failed translation
requests are not retried automatically, except after an explicit authentication
rejection and successful token refresh. **Выйти** calls the existing logout API
and clears the local session; a server failure is reported to the user.

The frontend uses only same-origin API requests and self-hosted assets. No API
key is exposed in browser code. Translation requires the running service and its
configured provider; opening the page and signing in do not invoke the provider.

The browser assets are publicly available. They are served with a strict
Content-Security-Policy, so the page must not use inline scripts or styles. Account
creation and management require the `users:create` and `users:manage` scopes,
which the server grants to administrator accounts.
Use `./mvnw verify` or `.\mvnw.cmd verify` with JDK 21 and Docker for validation;
`-Dtest=FrontendAccessTest test` checks public assets and protected routes without
requiring Docker or a provider.

Run `node --test src/test/js/session-store.test.cjs` to exercise browser session
restoration, parallel tabs, logout isolation, and storage/transport failures.
