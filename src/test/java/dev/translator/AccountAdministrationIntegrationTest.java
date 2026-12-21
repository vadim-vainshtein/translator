package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import tools.jackson.databind.JsonNode;

import dev.translator.api.ApiException;
import dev.translator.auth.AuthService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/** Administrator account management and the sign-in limits that protect accounts. */
class AccountAdministrationIntegrationTest extends IntegrationTestSupport {
    private static final String ATTACKER = "203.0.113.10";
    private static final String OWNER = "198.51.100.20";

    @Autowired AuthService authService;

    @Test
    void failedPasswordsFromOneAddressDoNotLockTheOwnerOutFromAnother() throws Exception {
        createUserAndLogin("alice");
        for (int attempt = 0; attempt < properties.security().authRequestsPerMinute(); attempt++) {
            assertLoginFails("alice", "wrong password value", ATTACKER, "INVALID_CREDENTIALS");
        }

        assertLoginFails("alice", userPassword, ATTACKER, "AUTH_RATE_LIMIT");
        assertThat(authService.login("alice", userPassword, OWNER).accessToken()).isNotBlank();
    }

    @Test
    void successfulLoginsDoNotUseTheFailureAllowance() throws Exception {
        createUserAndLogin("alice");
        UUID alice = userId("alice");
        int limit = properties.security().authRequestsPerMinute();
        jdbc.update(
                "INSERT INTO auth_rate_limit(client_hash, window_started_at, attempts) "
                        + "VALUES (?, clock_timestamp(), ?)",
                sha256("login:" + alice + ":" + OWNER),
                limit - 1);

        assertThat(authService.login("alice", userPassword, OWNER).accessToken()).isNotBlank();
        assertLoginFails("alice", "wrong password value", OWNER, "INVALID_CREDENTIALS");
        assertLoginFails("alice", userPassword, OWNER, "AUTH_RATE_LIMIT");
    }

    @Test
    void aDistributedAttackStillMeetsTheAccountWideCeiling() throws Exception {
        createUserAndLogin("alice");
        UUID alice = userId("alice");
        jdbc.update(
                """
                INSERT INTO auth_rate_limit(client_hash, window_started_at, attempts)
                VALUES (?, clock_timestamp(), ?)
                ON CONFLICT (client_hash) DO UPDATE SET attempts = excluded.attempts
                """,
                sha256("login-account:" + alice),
                properties.security().authRequestsPerMinute() * 10);

        assertLoginFails("alice", userPassword, OWNER, "AUTH_RATE_LIMIT");
        jdbc.update(
                "UPDATE auth_rate_limit SET window_started_at = clock_timestamp() - interval '61"
                        + " seconds'");
        assertThat(authService.login("alice", userPassword, OWNER).accessToken()).isNotBlank();
    }

    @Test
    void administratorListsAccountsAndOrdinaryUsersCannot() throws Exception {
        var alice = createUserAndLogin("alice");
        var admin = login("admin", adminPassword);

        var accounts = admin(admin, "GET", "", null);
        assertThat(accounts.statusCode()).isEqualTo(200);
        assertThat(accounts.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        var listed = json.readTree(accounts.body());
        assertThat(listed).hasSize(2);
        var aliceView = account(listed, "alice");
        assertThat(aliceView.path("administrator").asBoolean()).isFalse();
        assertThat(aliceView.path("disabled").asBoolean()).isFalse();
        assertThat(aliceView.path("activeSessions").asLong()).isEqualTo(1);
        assertThat(account(listed, "admin").path("administrator").asBoolean()).isTrue();
        assertThat(aliceView.has("passwordHash")).isFalse();

        assertThat(admin(alice, "GET", "", null).statusCode()).isEqualTo(403);
        assertThat(admin(null, "GET", "", null).statusCode()).isEqualTo(401);
    }

    @Test
    void disablingAnAccountEndsItsSessionsUntilItIsEnabledAgain() throws Exception {
        var alice = createUserAndLogin("alice");
        var admin = login("admin", adminPassword);
        UUID id = userId("alice");

        String aliceAccess = alice.path("accessToken").asText();
        assertThat(get(aliceAccess, "/v1/models").statusCode()).isEqualTo(200);

        assertThat(admin(admin, "POST", "/" + id + "/disable", null).statusCode()).isEqualTo(204);
        assertThat(auth("refresh", refreshBody(alice.path("refreshToken").asText())).statusCode())
                .isEqualTo(401);
        assertThat(get(aliceAccess, "/v1/models").statusCode()).isEqualTo(401);
        var refused = auth("login", credentials("alice", userPassword));
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("ACCOUNT_DISABLED");
        assertThat(auth("login", credentials("alice", "wrong password value")).body())
                .contains("INVALID_CREDENTIALS");

        assertThat(admin(admin, "POST", "/" + id + "/enable", null).statusCode()).isEqualTo(204);
        assertThat(login("alice", userPassword).path("accessToken").asText()).isNotBlank();
        assertThat(auditActions(id)).containsExactly("CREATE_USER", "DISABLE_USER", "ENABLE_USER");
    }

    @Test
    void passwordResetReplacesCredentialsAndRevokesSessions() throws Exception {
        var alice = createUserAndLogin("alice");
        var admin = login("admin", adminPassword);
        UUID id = userId("alice");
        String body = json.writeValueAsString(Map.of("newPassword", "a brand new password"));

        assertThat(admin(admin, "POST", "/" + id + "/password", body).statusCode()).isEqualTo(204);

        assertThat(auth("refresh", refreshBody(alice.path("refreshToken").asText())).statusCode())
                .isEqualTo(401);
        assertThat(auth("login", credentials("alice", userPassword)).statusCode()).isEqualTo(401);
        assertThat(login("alice", "a brand new password").path("accessToken").asText()).isNotBlank();
        String tooShort = json.writeValueAsString(Map.of("newPassword", "short"));
        assertThat(admin(admin, "POST", "/" + id + "/password", tooShort).statusCode()).isEqualTo(400);
    }

    @Test
    void revokingSessionsKeepsTheAccountUsable() throws Exception {
        var first = createUserAndLogin("alice");
        var second = login("alice", userPassword);
        var admin = login("admin", adminPassword);
        UUID id = userId("alice");

        assertThat(admin(admin, "POST", "/" + id + "/revoke-sessions", null).statusCode())
                .isEqualTo(204);

        for (var session : new JsonNode[] {first, second}) {
            assertThat(auth("refresh", refreshBody(session.path("refreshToken").asText())).statusCode())
                    .isEqualTo(401);
        }
        assertThat(login("alice", userPassword).path("accessToken").asText()).isNotBlank();
    }

    @Test
    void theAdministratorAndUnknownAccountsCannotBeManaged() throws Exception {
        var admin = login("admin", adminPassword);
        UUID adminId = userId("admin");

        var protectedAdmin = admin(admin, "POST", "/" + adminId + "/disable", null);
        assertThat(protectedAdmin.statusCode()).isEqualTo(409);
        assertThat(protectedAdmin.body()).contains("ADMINISTRATOR_PROTECTED");
        var missing = admin(admin, "POST", "/" + UUID.randomUUID() + "/revoke-sessions", null);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.body()).contains("USER_NOT_FOUND");
        assertThat(admin(admin, "POST", "/not-a-uuid/disable", null).statusCode()).isEqualTo(400);
        assertThat(auditActions(adminId)).isEmpty();
    }

    private void assertLoginFails(String username, String password, String address, String code) {
        assertThatThrownBy(() -> authService.login(username, password, address))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        exception -> assertThat(exception.code()).isEqualTo(code));
    }

    private HttpResponse<String> admin(JsonNode session, String method, String path, String body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/v1/admin/users" + path))
                        .timeout(Duration.ofSeconds(15));
        if (session != null) {
            builder.header("Authorization", "Bearer " + session.path("accessToken").asText());
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        var publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        return http.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode account(JsonNode accounts, String username) {
        for (var account : accounts) {
            if (username.equals(account.path("username").asText())) {
                return account;
            }
        }
        throw new AssertionError("No account " + username);
    }

    private UUID userId(String username) {
        return jdbc.queryForObject(
                "SELECT user_id FROM auth_user WHERE username = ?", UUID.class, username);
    }

    private java.util.List<String> auditActions(UUID target) {
        return jdbc.queryForList(
                "SELECT action FROM admin_audit WHERE target_user_id = ? ORDER BY created_at",
                String.class,
                target);
    }
}
