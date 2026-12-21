package dev.translator.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public class AuthRepository {
    private final JdbcTemplate jdbc;

    public AuthRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean createUser(UUID user, String username, String passwordHash) {
        return insertUser(user, username, passwordHash, false);
    }

    public boolean createAdministrator(UUID user, String username, String passwordHash) {
        return insertUser(user, username, passwordHash, true);
    }

    private boolean insertUser(
            UUID user, String username, String passwordHash, boolean administrator) {
        return jdbc.update(
                        """
                        INSERT INTO auth_user(user_id, username, password_hash, administrator)
                        VALUES (?, ?, ?, ?)
                        ON CONFLICT DO NOTHING
                        """,
                        user,
                        username,
                        passwordHash,
                        administrator)
                != 0;
    }

    public User findUser(String username) {
        var users =
                jdbc.query(
                        """
                        SELECT user_id, password_hash, disabled_at IS NOT NULL AS disabled
                        FROM auth_user
                        WHERE username = ?
                        """,
                        (row, number) ->
                                new User(
                                        row.getObject("user_id", UUID.class),
                                        row.getString("password_hash"),
                                        row.getBoolean("disabled")),
                        username);
        return users.isEmpty() ? null : users.getFirst();
    }

    public String findPasswordHash(UUID user) {
        var hashes = jdbc.queryForList(
                """
                SELECT password_hash FROM auth_user WHERE user_id = ?
                """,
                String.class,
                user);
        return hashes.isEmpty() ? null : hashes.getFirst();
    }

    /** Locks the account row; returns null for a missing or disabled account. */
    public String lockActivePasswordHash(UUID user) {
        var hashes = jdbc.queryForList(
                """
                SELECT password_hash FROM auth_user
                WHERE user_id = ? AND disabled_at IS NULL
                FOR NO KEY UPDATE
                """,
                String.class,
                user);
        return hashes.isEmpty() ? null : hashes.getFirst();
    }

    public boolean isAdministrator(UUID user) {
        return Boolean.TRUE.equals(
                jdbc.query(
                        """
                        SELECT administrator FROM auth_user WHERE user_id = ?
                        """,
                        resultSet -> resultSet.next() && resultSet.getBoolean("administrator"),
                        user));
    }

    public boolean isDisabled(UUID user) {
        return Boolean.TRUE.equals(
                jdbc.query(
                        """
                        SELECT disabled_at IS NOT NULL AS disabled FROM auth_user WHERE user_id = ?
                        """,
                        resultSet -> resultSet.next() && resultSet.getBoolean("disabled"),
                        user));
    }

    public List<AccountSummary> listAccounts() {
        return jdbc.query(
                """
                SELECT u.user_id, u.username, u.created_at, u.disabled_at, u.administrator,
                       count(f.family_id) FILTER (
                           WHERE f.revoked_at IS NULL AND f.expires_at > clock_timestamp()
                       ) AS active_sessions
                FROM auth_user u
                LEFT JOIN auth_refresh_family f ON f.user_id = u.user_id
                GROUP BY u.user_id
                ORDER BY u.username
                """,
                (row, number) ->
                        new AccountSummary(
                                row.getObject("user_id", UUID.class),
                                row.getString("username"),
                                row.getObject("created_at", OffsetDateTime.class),
                                row.getObject("disabled_at", OffsetDateTime.class) != null,
                                row.getBoolean("administrator"),
                                row.getLong("active_sessions")));
    }

    /** Locks the account row for an administrative change; returns null when it is missing. */
    public ManagedAccount lockAccount(UUID user) {
        var accounts = jdbc.query(
                """
                SELECT user_id, administrator FROM auth_user WHERE user_id = ? FOR NO KEY UPDATE
                """,
                (row, number) ->
                        new ManagedAccount(
                                row.getObject("user_id", UUID.class), row.getBoolean("administrator")),
                user);
        return accounts.isEmpty() ? null : accounts.getFirst();
    }

    public void setDisabled(UUID user, boolean disabled) {
        jdbc.update(
                """
                UPDATE auth_user
                SET disabled_at = CASE WHEN ? THEN coalesce(disabled_at, clock_timestamp()) END
                WHERE user_id = ?
                """,
                disabled,
                user);
    }

    public void replacePasswordHash(UUID user, String newHash) {
        jdbc.update(
                """
                UPDATE auth_user SET password_hash = ? WHERE user_id = ?
                """,
                newHash,
                user);
    }

    public void recordAdministrativeAction(String actor, String action, UUID target) {
        jdbc.update(
                """
                INSERT INTO admin_audit(actor, action, target_user_id) VALUES (?, ?, ?)
                """,
                actor,
                action,
                target);
    }

    public boolean updatePasswordHash(UUID user, String currentHash, String newHash) {
        return jdbc.update(
                        """
                        UPDATE auth_user SET password_hash = ?
                        WHERE user_id = ? AND password_hash = ?
                        """,
                        newHash,
                        user,
                        currentHash)
                != 0;
    }

    public Family lockFamily(String refreshToken) {
        var ids =
                jdbc.queryForList(
                        """
                        SELECT family_id FROM auth_refresh_token WHERE token_hash = ?
                        """,
                        UUID.class,
                        TokenHash.sha256(refreshToken));
        if (ids.isEmpty()) {
            return null;
        }
        // Read token state only after this shared lock, so rotation and logout serialize.
        return jdbc.queryForObject(
                """
                SELECT * FROM auth_refresh_family WHERE family_id = ? FOR UPDATE
                """,
                (row, number) ->
                        new Family(
                                row.getObject("family_id", UUID.class),
                                row.getObject("user_id", UUID.class),
                                row.getObject("expires_at", OffsetDateTime.class),
                                row.getObject("revoked_at") != null),
                ids.getFirst());
    }

    public boolean isConsumed(String refreshToken) {
        var token =
                jdbc.queryForMap(
                        """
                        SELECT consumed_at FROM auth_refresh_token WHERE token_hash = ?
                        """,
                        TokenHash.sha256(refreshToken));
        return token.get("consumed_at") != null;
    }

    public void consume(String refreshToken, OffsetDateTime now) {
        jdbc.update(
                """
                UPDATE auth_refresh_token SET consumed_at = ? WHERE token_hash = ?
                """,
                now,
                TokenHash.sha256(refreshToken));
    }

    public void createFamily(UUID family, UUID user, OffsetDateTime expires) {
        jdbc.update(
                """
                INSERT INTO auth_refresh_family(family_id, user_id, expires_at) VALUES (?, ?, ?)
                """,
                family,
                user,
                expires);
    }

    public void storeRefreshToken(String refreshToken, UUID family) {
        jdbc.update(
                """
                INSERT INTO auth_refresh_token(token_hash, family_id) VALUES (?, ?)
                """,
                TokenHash.sha256(refreshToken),
                family);
    }

    public void revoke(UUID family, OffsetDateTime now) {
        jdbc.update(
                """
                UPDATE auth_refresh_family SET revoked_at = coalesce(revoked_at, ?)
                WHERE family_id = ?
                """,
                now,
                family);
    }

    public void revokeUserFamilies(UUID user) {
        jdbc.update(
                """
                UPDATE auth_refresh_family SET revoked_at = clock_timestamp()
                WHERE user_id = ? AND revoked_at IS NULL
                """,
                user);
    }

    public OffsetDateTime now() {
        return jdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class);
    }

    public record User(UUID id, String passwordHash, boolean disabled) {}

    public record AccountSummary(
            UUID id,
            String username,
            OffsetDateTime createdAt,
            boolean disabled,
            boolean administrator,
            long activeSessions) {}

    public record ManagedAccount(UUID id, boolean administrator) {}

    public record Family(UUID id, UUID user, OffsetDateTime expires, boolean revoked) {}
}
