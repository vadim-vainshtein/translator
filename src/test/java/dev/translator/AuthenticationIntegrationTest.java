package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import tools.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Local accounts, sign-in limits, refresh rotation, and password changes. */
class AuthenticationIntegrationTest extends IntegrationTestSupport {
    @Test
    void registersAndLogsInWithSelfIssuedJwtAndHashedCredentials() throws Exception {
        assertThat(properties.security().issuer()).isEqualTo("translator");
        var registered = register(credentials("Alice", userPassword));
        assertThat(registered.statusCode()).isEqualTo(201);
        assertThat(registered.headers().firstValue("Cache-Control").orElseThrow())
                .contains("no-store");
        assertThat(registered.body()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_refresh_family", Integer.class))
                .isZero();
        var tokens = login("alice", userPassword);
        var claims = SignedJWT.parse(tokens.path("accessToken").asText()).getJWTClaimsSet();
        var user = jdbc.queryForMap("SELECT * FROM auth_user WHERE username = 'alice'");
        assertRegisteredIdentity(tokens, claims, user);
        assertIssuedTokenPermissions(tokens, claims);
        assertLoginAndCredentialFailures(claims);
    }

    @Test
    void onlyBootstrappedAdminCanCreateUsersEvenAfterRefreshing() throws Exception {
        String alice = credentials("Alice", userPassword);
        assertThat(auth("register", alice).statusCode()).isEqualTo(401);
        assertThat(auth("login", credentials("admin", userPassword)).statusCode()).isEqualTo(401);

        var admin = login("ADMIN", adminPassword);
        String adminAccessToken = admin.path("accessToken").asText();
        assertThat(auth("register", alice, adminAccessToken).statusCode()).isEqualTo(201);
        assertThat(auth("register", credentials("AdMiN", userPassword), adminAccessToken).statusCode())
                .isEqualTo(409);

        String bob = credentials("bob", userPassword);
        var ordinary = login("alice", userPassword);
        assertThat(auth("register", bob, ordinary.path("accessToken").asText()).statusCode())
                .isEqualTo(403);
        var ordinaryRefreshed = refresh(ordinary);
        assertThat(auth("register", bob, ordinaryRefreshed.path("accessToken").asText()).statusCode())
                .isEqualTo(403);

        var adminRefreshed = refresh(admin);
        assertThat(auth("register", bob, adminRefreshed.path("accessToken").asText()).statusCode())
                .isEqualTo(201);
        assertThat(login("bob", userPassword).path("accessToken").asText()).isNotBlank();
    }

    @Test
    void accountInsertHandlesConflictsOnEitherUniqueIdentity() {
        UUID adminId =
                jdbc.queryForObject("SELECT user_id FROM auth_user WHERE username = 'admin'", UUID.class);
        assertThat(authRepository.createUser(adminId, "another_name", "unused-hash")).isFalse();
        assertThat(authRepository.createUser(UUID.randomUUID(), "admin", "unused-hash")).isFalse();
        assertThat(jdbc.queryForList("SELECT username FROM auth_user", String.class))
                .containsExactly("admin");
    }

    @Test
    void validatesAuthBodiesAndBoundsBeforeCreatingAccounts() throws Exception {
        for (String invalid :
                List.of(
                        "{}",
                        "{\"username\":\"alice\"}",
                        credentials("a", "correct horse battery"),
                        credentials("alice", "short"),
                        credentials("alice", "界".repeat(25)),
                        "{\"username\":\"alice\",\"password\":\"correct horse battery\","
                                + "\"scope\":\"translate:premium\"}")) {
            assertThat(register(invalid).statusCode()).isEqualTo(400);
        }
        assertThat(register(credentials("alice", "x".repeat(70000))).statusCode())
                .isEqualTo(413);
        for (String route : List.of("refresh", "logout")) {
            for (String body :
                    List.of(
                            "{}",
                            "{\"refreshToken\":null}",
                            "{\"refreshToken\":\"\"}",
                            "{\"refreshToken\":\"invalid\"}")) {
                assertThat(auth(route, body).statusCode()).isEqualTo(400);
            }
        }
        assertThat(jdbc.queryForList("SELECT username FROM auth_user", String.class))
                .containsExactly("admin");
        assertThat(providerCalls.get()).isZero();
    }

    @Test
    void passwordChangeReplacesCredentialsAndRevokesEveryRefreshSessionForThatAccount()
            throws Exception {
        var firstSession = createUserAndLogin("alice");
        var secondSession = refresh(login("alice", userPassword));
        var otherAccount = createUserAndLogin("bob");
        String firstAccessToken = firstSession.path("accessToken").asText();
        String newPassword = "界".repeat(24);

        var changed = auth(
                "change-password", passwordChangeBody(userPassword, newPassword), firstAccessToken);
        assertThat(changed.statusCode()).isEqualTo(204);
        assertThat(get(firstAccessToken, "/v1/models").statusCode()).isEqualTo(200);
        assertThat(auth("login", credentials("alice", userPassword)).statusCode()).isEqualTo(401);
        for (var oldSession : List.of(firstSession, secondSession)) {
            String body = refreshBody(oldSession.path("refreshToken").asText());
            assertThat(auth("refresh", body).statusCode()).isEqualTo(401);
        }

        var newSession = login("alice", newPassword);
        var newClaims = SignedJWT.parse(newSession.path("accessToken").asText()).getJWTClaimsSet();
        assertThat(newClaims.getSubject())
                .isEqualTo(SignedJWT.parse(firstAccessToken).getJWTClaimsSet().getSubject());
        refresh(newSession);
        refresh(otherAccount);
        login("bob", userPassword);
    }

    @Test
    void passwordChangeValidatesTheLocalAccountAndBothPasswords() throws Exception {
        var session = createUserAndLogin("alice");
        String accessToken = session.path("accessToken").asText();
        String newPassword = "another long password";
        String validBody = passwordChangeBody(userPassword, newPassword);
        for (String subject : List.of("external-user", UUID.randomUUID().toString())) {
            var rejected = auth("change-password", validBody, validToken(subject));
            assertThat(rejected.statusCode()).isEqualTo(403);
            assertThat(json.readTree(rejected.body()).path("code").asText())
                    .isEqualTo("LOCAL_ACCOUNT_REQUIRED");
        }
        for (String invalid : List.of(
                "{}",
                passwordChangeBody("short", newPassword),
                passwordChangeBody(userPassword, "short"),
                passwordChangeBody("界".repeat(25), newPassword),
                passwordChangeBody(userPassword, "界".repeat(25)))) {
            assertThat(auth("change-password", invalid, accessToken).statusCode()).isEqualTo(400);
        }

        login("alice", userPassword);
        refresh(session);
    }

    @Test
    void rejectedPasswordChangesCountAgainstAnIndependentAccountLimit() throws Exception {
        var session = createUserAndLogin("alice");
        String accessToken = session.path("accessToken").asText();
        String newPassword = "another long password";
        var rejected = auth(
                "change-password", passwordChangeBody("incorrect password", newPassword), accessToken);
        assertThat(rejected.statusCode()).isEqualTo(403);
        assertThat(json.readTree(rejected.body()).path("code").asText())
                .isEqualTo("INVALID_CURRENT_PASSWORD");

        String subject = SignedJWT.parse(accessToken).getJWTClaimsSet().getSubject();
        int updated = jdbc.update(
                "UPDATE auth_rate_limit SET attempts = ? WHERE client_hash = ?",
                properties.security().authRequestsPerMinute(),
                sha256("change-password:" + subject));
        assertThat(updated).isOne();
        var throttled = auth(
                "change-password", passwordChangeBody(userPassword, newPassword), accessToken);
        assertThat(throttled.statusCode()).isEqualTo(429);
        assertThat(json.readTree(throttled.body()).path("code").asText()).isEqualTo("AUTH_RATE_LIMIT");

        login("alice", userPassword);
        refresh(session);
        var otherAccount = createUserAndLogin("bob");
        assertThat(auth(
                        "change-password",
                        passwordChangeBody(userPassword, newPassword),
                        otherAccount.path("accessToken").asText())
                .statusCode()).isEqualTo(204);
    }

    @Test
    void changingToTheCurrentPasswordKeepsTheExistingRefreshSession() throws Exception {
        var session = createUserAndLogin("alice");
        String existingHash = authRepository.findUser("alice").passwordHash();
        var rejected = auth(
                "change-password",
                passwordChangeBody(userPassword, userPassword),
                session.path("accessToken").asText());

        assertThat(rejected.statusCode()).isEqualTo(400);
        assertThat(json.readTree(rejected.body()).path("code").asText()).isEqualTo("PASSWORD_UNCHANGED");
        assertThat(authRepository.findUser("alice").passwordHash()).isEqualTo(existingHash);
        refresh(session);
    }

    @Test
    void aConcurrentLoginWithTheOldPasswordCannotLeaveAnActiveRefreshSession() throws Exception {
        var session = createUserAndLogin("alice");
        String accessToken = session.path("accessToken").asText();
        String changeBody = passwordChangeBody(userPassword, "another long password");
        String loginBody = credentials("alice", userPassword);
        var loginVerified = new CountDownLatch(1);
        var passwordChanged = new CountDownLatch(1);

        // Pause the login after BCrypt has accepted the old password.
        doAnswer(invocation -> {
            boolean matches = (boolean) invocation.callRealMethod();
            if (loginVerified.getCount() != 0) {
                assertThat(matches).isTrue();
                loginVerified.countDown();
                assertThat(passwordChanged.await(15, TimeUnit.SECONDS)).isTrue();
            }
            return matches;
        }).when(passwords).matches(eq(userPassword), anyString());

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var loggingIn = workers.submit(() -> auth("login", loginBody));
            try {
                assertThat(loginVerified.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(auth("change-password", changeBody, accessToken).statusCode()).isEqualTo(204);
            } finally {
                passwordChanged.countDown();
            }
            assertThat(loggingIn.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(401);
        }

        assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM auth_refresh_family WHERE revoked_at IS NULL", Integer.class))
                .isZero();
    }

    @Test
    void rotatesRefreshTokensAndReplayRevokesOnlyTheAffectedFamily() throws Exception {
        var first = createUserAndLogin("alice");
        var independent =
                json.readTree(auth("login", credentials("alice", "correct horse battery")).body());
        var expires =
                jdbc.queryForList(
                        "SELECT family_id, expires_at FROM auth_refresh_family ORDER BY family_id");
        String original = first.path("refreshToken").asText();
        var refreshed = auth("refresh", refreshBody(original));
        assertThat(refreshed.statusCode()).isEqualTo(200);
        var rotated = json.readTree(refreshed.body());
        assertThat(rotated.path("refreshToken").asText()).isNotEqualTo(original);
        assertThat(rotated.path("accessToken").asText())
                .isNotEqualTo(first.path("accessToken").asText());
        assertThat(
                        jdbc.queryForList(
                                "SELECT family_id, expires_at FROM auth_refresh_family ORDER BY"
                                        + " family_id"))
                .isEqualTo(expires);
        assertThat(auth("refresh", refreshBody(original)).statusCode()).isEqualTo(401);
        assertThat(auth("refresh", refreshBody(rotated.path("refreshToken").asText())).statusCode())
                .isEqualTo(401);
        assertThat(
                        auth("refresh", refreshBody(independent.path("refreshToken").asText()))
                                .statusCode())
                .isEqualTo(200);
        // Access tokens are stateless and remain valid until their own expiration.
        assertThat(get(rotated.path("accessToken").asText(), "/v1/models").statusCode())
                .isEqualTo(200);
    }

    @Test
    void independentLoginsRemainActiveAfterAnotherSessionLogsOut() throws Exception {
        var windowsSession = createUserAndLogin("alice");
        var androidSession = login("alice", userPassword);
        var browserSession = login("alice", userPassword);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_refresh_family", Integer.class))
                .isEqualTo(3);

        var renewedWindowsSession = refresh(windowsSession);
        var renewedAndroidSession = refresh(androidSession);
        var renewedBrowserSession = refresh(browserSession);
        assertThat(auth("logout", refreshBody(renewedWindowsSession.path("refreshToken").asText()))
                .statusCode()).isEqualTo(204);

        assertThat(auth("refresh", refreshBody(renewedWindowsSession.path("refreshToken").asText()))
                .statusCode()).isEqualTo(401);
        var activeAndroidSession = refresh(renewedAndroidSession);
        var activeBrowserSession = refresh(renewedBrowserSession);
        assertThat(get(activeAndroidSession.path("accessToken").asText(), "/v1/models").statusCode())
                .isEqualTo(200);
        assertThat(get(activeBrowserSession.path("accessToken").asText(), "/v1/models").statusCode())
                .isEqualTo(200);
    }

    @Test
    void concurrentRefreshHasOneWinnerAndReplayRevokesTheWinner() throws Exception {
        var initial = createUserAndLogin("alice");
        String body = refreshBody(initial.path("refreshToken").asText());
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 2; i++)
                calls.add(
                        workers.submit(
                                () -> {
                                    start.await();
                                    return auth("refresh", body);
                                }));
            start.countDown();
            var responses =
                    List.of(
                            calls.get(0).get(15, TimeUnit.SECONDS),
                            calls.get(1).get(15, TimeUnit.SECONDS));
            assertThat(responses)
                    .extracting(HttpResponse::statusCode)
                    .containsExactlyInAnyOrder(200, 401);
            var winner =
                    json.readTree(
                            responses.stream()
                                    .filter(r -> r.statusCode() == 200)
                                    .findFirst()
                                    .orElseThrow()
                                    .body());
            assertThat(
                            auth("refresh", refreshBody(winner.path("refreshToken").asText()))
                                    .statusCode())
                    .isEqualTo(401);
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM auth_refresh_family WHERE revoked_at IS"
                                            + " NOT NULL",
                                    Integer.class))
                    .isEqualTo(1);
        }
    }

    @Test
    void logoutRevokesWholeFamilyAndExpiredOrUnknownRefreshTokensFail() throws Exception {
        var initial = createUserAndLogin("alice");
        var rotated =
                json.readTree(
                        auth("refresh", refreshBody(initial.path("refreshToken").asText())).body());
        // Logout accepts even an already consumed member and does not need an access token.
        assertThat(auth("logout", refreshBody(initial.path("refreshToken").asText())).statusCode())
                .isEqualTo(204);
        assertThat(auth("logout", refreshBody(initial.path("refreshToken").asText())).statusCode())
                .isEqualTo(204);
        assertThat(auth("refresh", refreshBody(rotated.path("refreshToken").asText())).statusCode())
                .isEqualTo(401);
        var login =
                json.readTree(auth("login", credentials("alice", "correct horse battery")).body());
        jdbc.update(
                "UPDATE auth_refresh_family SET expires_at = clock_timestamp() - interval '1"
                        + " second'");
        assertThat(auth("refresh", refreshBody(login.path("refreshToken").asText())).statusCode())
                .isEqualTo(401);
        assertThat(auth("refresh", refreshBody("a".repeat(43))).statusCode()).isEqualTo(401);
        assertThat(auth("logout", refreshBody("a".repeat(43))).statusCode()).isEqualTo(204);
    }

    @Test
    void authRateLimitCountsFailuresAndResetsAfterWindow() throws Exception {
        assertThat(auth("login", credentials("unknown", "correct horse battery")).statusCode())
                .isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT attempts FROM auth_rate_limit", Integer.class))
                .isEqualTo(1);
        jdbc.update(
                "UPDATE auth_rate_limit SET attempts = ?",
                properties.security().authRequestsPerMinute());
        var denied = auth("login", credentials("other", "correct horse battery"));
        assertThat(denied.statusCode()).isEqualTo(429);
        assertThat(denied.body()).contains("AUTH_RATE_LIMIT");
        assertThat(jdbc.queryForObject("SELECT attempts FROM auth_rate_limit", Integer.class))
                .isEqualTo(properties.security().authRequestsPerMinute() + 1);
        jdbc.update(
                "UPDATE auth_rate_limit SET window_started_at = clock_timestamp() - interval '61"
                        + " seconds'");
        assertThat(auth("login", credentials("other", "correct horse battery")).statusCode())
                .isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT attempts FROM auth_rate_limit", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void refreshWorksAfterAccessExpiryAndRacingLogoutLeavesNoLiveRefreshSession() throws Exception {
        var initial = createUserAndLogin("alice");
        String subject =
                SignedJWT.parse(initial.path("accessToken").asText())
                        .getJWTClaimsSet()
                        .getSubject();
        String expiredAccess =
                token(
                        subject,
                        "translator-api",
                        Instant.now().minusSeconds(120),
                        "translate:write",
                        key);
        assertThat(get(expiredAccess, "/v1/models").statusCode()).isEqualTo(401);
        var renewed = auth("refresh", refreshBody(initial.path("refreshToken").asText()));
        assertThat(renewed.statusCode()).isEqualTo(200);
        var current = json.readTree(renewed.body());
        assertThat(get(current.path("accessToken").asText(), "/v1/models").statusCode())
                .isEqualTo(200);
        assertLogoutWinsRefreshRace(refreshBody(current.path("refreshToken").asText()));
    }

    @Test
    void anonymousFailuresDoNotBlockAnotherAccountLoginRefreshOrLogout() throws Exception {
        var initial = createUserAndLogin("alice");
        assertThat(auth("login", credentials("unknown", "incorrect password")).statusCode())
                .isEqualTo(401);
        jdbc.update(
                "UPDATE auth_rate_limit SET attempts = ? WHERE client_hash = ?",
                properties.security().authRequestsPerMinute(),
                sha256("missing-login:127.0.0.1"));
        assertThat(auth("login", credentials("other_unknown", "incorrect password")).statusCode())
                .isEqualTo(429);
        assertThat(auth("login", credentials("ALICE", "correct horse battery")).statusCode())
                .isEqualTo(200);
        var refreshed = auth("refresh", refreshBody(initial.path("refreshToken").asText()));
        assertThat(refreshed.statusCode()).isEqualTo(200);
        assertThat(auth("refresh", refreshBody("a".repeat(43))).statusCode()).isEqualTo(401);
        jdbc.update(
                "UPDATE auth_rate_limit SET attempts = ? WHERE client_hash = ?",
                properties.security().authRequestsPerMinute(),
                sha256("invalid-session:127.0.0.1"));
        // A separate invalid-session bucket can be exhausted without affecting a real family.
        assertThat(auth("refresh", refreshBody("a".repeat(43))).statusCode()).isEqualTo(429);
        var current = json.readTree(refreshed.body());
        var afterFlood = auth("refresh", refreshBody(current.path("refreshToken").asText()));
        assertThat(afterFlood.statusCode()).isEqualTo(200);
        assertThat(
                        auth(
                                        "logout",
                                        refreshBody(
                                                json.readTree(afterFlood.body())
                                                        .path("refreshToken")
                                                        .asText()))
                                .statusCode())
                .isEqualTo(204);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM auth_refresh_family WHERE revoked_at IS NOT"
                                        + " NULL",
                                Integer.class))
                .isEqualTo(1);
    }

    @Test
    void replayStillRevokesTheFamilyWhenSessionAdmissionIsExhausted() throws Exception {
        var initial = createUserAndLogin("alice");
        var next =
                json.readTree(
                        auth("refresh", refreshBody(initial.path("refreshToken").asText())).body());
        jdbc.update(
                "UPDATE auth_rate_limit SET attempts = ?",
                properties.security().authRequestsPerMinute());
        assertThat(auth("refresh", refreshBody(initial.path("refreshToken").asText())).statusCode())
                .isEqualTo(401);
        assertThat(auth("refresh", refreshBody(next.path("refreshToken").asText())).statusCode())
                .isEqualTo(401);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM auth_refresh_family WHERE revoked_at IS NOT"
                                        + " NULL",
                                Integer.class))
                .isEqualTo(1);
    }

    private void assertLogoutWinsRefreshRace(String body) throws Exception {
        var start = new CountDownLatch(1);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var rotating =
                    workers.submit(
                            () -> {
                                start.await();
                                return auth("refresh", body);
                            });
            var loggingOut =
                    workers.submit(
                            () -> {
                                start.await();
                                return auth("logout", body);
                            });
            start.countDown();
            var refreshed = rotating.get(15, TimeUnit.SECONDS);
            assertThat(refreshed.statusCode()).isIn(200, 401);
            assertThat(loggingOut.get(15, TimeUnit.SECONDS).statusCode()).isEqualTo(204);
            assertThat(auth("refresh", body).statusCode()).isEqualTo(401);
            if (refreshed.statusCode() == 200) {
                assertThat(
                                auth(
                                                "refresh",
                                                refreshBody(
                                                        json.readTree(refreshed.body())
                                                                .path("refreshToken")
                                                                .asText()))
                                        .statusCode())
                        .isEqualTo(401);
            }
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT count(*) FROM auth_refresh_family WHERE revoked_at IS"
                                            + " NULL",
                                    Integer.class))
                    .isZero();
        }
    }

    private void assertRegisteredIdentity(
            JsonNode tokens, JWTClaimsSet claims, Map<String, Object> user) throws Exception {
        assertThat(claims.getSubject()).isEqualTo(user.get("user_id").toString());
        assertThat(claims.getIssuer()).isEqualTo(issuer);
        assertThat(claims.getAudience()).containsExactly("translator-api");
        assertThat(claims.getStringClaim("scope")).isEqualTo("translate:write");
        assertThat(claims.getExpirationTime().toInstant())
                .isEqualTo(claims.getIssueTime().toInstant().plusSeconds(300));
        assertThat(tokens.path("tokenType").asText()).isEqualTo("Bearer");
        assertThat(tokens.path("expiresIn").asLong()).isEqualTo(300);
        assertThat(tokens.path("refreshExpiresIn").asLong()).isEqualTo(30 * 86400);
        assertThat(user.get("username")).isEqualTo("alice");
        assertThat((String) user.get("password_hash"))
                .startsWith("$2a$12$")
                .doesNotContain("correct horse");
        String refresh = tokens.path("refreshToken").asText();
        assertThat(refresh).matches("[A-Za-z0-9_-]{43}");
        assertThat(jdbc.queryForObject("SELECT token_hash FROM auth_refresh_token", String.class))
                .isEqualTo(sha256(refresh));
    }

    private void assertIssuedTokenPermissions(JsonNode tokens, JWTClaimsSet claims)
            throws Exception {
        assertThat(post(tokens.path("accessToken").asText(), request()).statusCode())
                .isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT account_id FROM translation_request", String.class))
                .isEqualTo(sha256("translator\0" + claims.getSubject()));
        assertThat(get(tokens.path("refreshToken").asText(), "/v1/models").statusCode())
                .isEqualTo(401);
        assertThat(get(tokens.path("accessToken").asText(), "/v1/models").body())
                .doesNotContain("translation-quality");
    }

    private void assertLoginAndCredentialFailures(JWTClaimsSet claims) throws Exception {
        var login = auth("login", credentials("ALICE", "correct horse battery"));
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(
                        SignedJWT.parse(json.readTree(login.body()).path("accessToken").asText())
                                .getJWTClaimsSet()
                                .getSubject())
                .isEqualTo(claims.getSubject());
        assertThat(register(credentials("alice", "other correct password")).statusCode())
                .isEqualTo(409);
        var badPassword = auth("login", credentials("alice", "wrong password value"));
        var missingUser = auth("login", credentials("unknown", "wrong password value"));
        assertThat(badPassword.statusCode()).isEqualTo(401);
        assertThat(missingUser.statusCode()).isEqualTo(401);
        // Apart from the per-request support ID, the two failures are indistinguishable.
        assertThat(withoutRequestId(badPassword.body())).isEqualTo(withoutRequestId(missingUser.body()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_refresh_family", Integer.class))
                .isEqualTo(2);
    }

    private JsonNode refresh(JsonNode session) throws Exception {
        var response = auth("refresh", refreshBody(session.path("refreshToken").asText()));
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private String passwordChangeBody(String currentPassword, String newPassword) throws Exception {
        return json.writeValueAsString(
                Map.of("currentPassword", currentPassword, "newPassword", newPassword));
    }
}
