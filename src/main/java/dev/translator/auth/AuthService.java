package dev.translator.auth;

import dev.translator.api.ApiException;
import dev.translator.config.TranslatorProperties;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class AuthService {
    private static final int ACCOUNT_LIMIT_FACTOR = 10;

    private final AuthRepository repository;
    private final PasswordEncoder passwords;
    private final TokenIssuer tokens;
    private final TranslatorProperties.Security security;
    private final String dummyPassword;
    private final AuthRateLimiter limiter;
    private final TransactionTemplate transactions;

    public AuthService(
            AuthRepository repository,
            PasswordEncoder passwords,
            TokenIssuer tokens,
            TranslatorProperties properties,
            AuthRateLimiter limiter,
            PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.passwords = passwords;
        this.tokens = tokens;
        this.security = properties.security();
        this.dummyPassword = passwords.encode(UUID.randomUUID().toString());
        this.limiter = limiter;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    @Transactional
    public void register(String actor, String username, String password) {
        validatePassword(password);
        String name = canonical(username);
        UUID user = UUID.randomUUID();
        if (AdminAccount.USERNAME.equals(name)
                || !repository.createUser(user, name, passwords.encode(password))) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "USERNAME_UNAVAILABLE", "Username is unavailable.");
        }
        repository.recordAdministrativeAction(actor, "CREATE_USER", user);
    }

    public List<AuthRepository.AccountSummary> listAccounts() {
        return repository.listAccounts();
    }

    @Transactional
    public void setDisabled(String actor, UUID user, boolean disabled) {
        lockManagedAccount(user);
        repository.setDisabled(user, disabled);
        if (disabled) {
            repository.revokeUserFamilies(user);
        }
        repository.recordAdministrativeAction(actor, disabled ? "DISABLE_USER" : "ENABLE_USER", user);
    }

    public void resetPassword(String actor, UUID user, String newPassword) {
        validatePassword(newPassword);
        String newHash = passwords.encode(newPassword);
        transactions.executeWithoutResult(
                status -> {
                    lockManagedAccount(user);
                    repository.replacePasswordHash(user, newHash);
                    repository.revokeUserFamilies(user);
                    repository.recordAdministrativeAction(actor, "RESET_PASSWORD", user);
                });
    }

    @Transactional
    public void revokeSessions(String actor, UUID user) {
        lockManagedAccount(user);
        repository.revokeUserFamilies(user);
        repository.recordAdministrativeAction(actor, "REVOKE_SESSIONS", user);
    }

    private void lockManagedAccount(UUID user) {
        var account = repository.lockAccount(user);
        if (account == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User does not exist.");
        }
        if (account.administrator()) {
            // The administrator manages itself through password change, never through these actions.
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "ADMINISTRATOR_PROTECTED",
                    "The administrator account cannot be changed here.");
        }
    }

    /** Reports whether a token subject names a disabled local account. */
    public boolean isDisabled(String subject) {
        UUID user;
        try {
            user = UUID.fromString(subject);
        } catch (IllegalArgumentException error) {
            return false;
        }
        return repository.isDisabled(user);
    }

    public Tokens login(String username, String password, String clientAddress) {
        validatePassword(password);
        var user = repository.findUser(canonical(username));
        if (user == null) {
            // Unknown names share an address bucket rather than creating unbounded buckets.
            limiter.admit("missing-login:" + clientAddress);
            passwords.matches(password, dummyPassword);
            throw unauthorized("Invalid username or password.");
        }
        var failureBuckets = loginFailureBuckets(user.id(), clientAddress);
        var attemptBucket = new AuthRateLimiter.Bucket(
                "login-account:" + user.id(), limiter.limit() * ACCOUNT_LIMIT_FACTOR);
        limiter.reserve(Stream.concat(failureBuckets.stream(), Stream.of(attemptBucket)).toList());
        if (!passwords.matches(password, user.passwordHash())) {
            throw unauthorized("Invalid username or password.");
        }
        // Successful logins do not count toward the failure buckets; the account-wide
        // bucket keeps counting every attempt to bound sessions created by a script.
        limiter.release(failureBuckets);
        if (user.disabled()) {
            throw accountDisabled();
        }
        return transactions.execute(status -> newSessionIfPasswordUnchanged(user));
    }

    // Failures from one address lock only that address out of an account, and one address
    // cannot spread failures over many accounts. A much higher account-wide ceiling on all
    // attempts still bounds distributed guessing without letting one client lock the owner out.
    private List<AuthRateLimiter.Bucket> loginFailureBuckets(UUID user, String clientAddress) {
        int limit = limiter.limit();
        return List.of(
                new AuthRateLimiter.Bucket("login:" + user + ":" + clientAddress, limit),
                new AuthRateLimiter.Bucket(
                        "login-address:" + clientAddress, limit * ACCOUNT_LIMIT_FACTOR));
    }

    public void changePassword(String subject, String currentPassword, String newPassword) {
        validatePassword(currentPassword);
        validatePassword(newPassword);
        UUID user = localAccountId(subject);
        limiter.admit("change-password:" + user);

        String currentHash = repository.findPasswordHash(user);
        if (currentHash == null) {
            throw localAccountRequired();
        }
        if (!passwords.matches(currentPassword, currentHash)) {
            throw invalidCurrentPassword();
        }
        if (passwords.matches(newPassword, currentHash)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "PASSWORD_UNCHANGED", "New password must be different.");
        }
        String newHash = passwords.encode(newPassword);
        transactions.executeWithoutResult(
                status -> replacePassword(user, currentHash, newHash));
    }

    // Replay revocation must commit even though the request returns 401.
    @Transactional(noRollbackFor = ApiException.class)
    public Tokens refresh(String refreshToken) {
        var family = repository.lockFamily(refreshToken);
        if (family == null) {
            throw unauthorized("Invalid refresh token.");
        }
        OffsetDateTime now = repository.now();
        requireActiveFamily(family, now);
        revokeReplayedToken(refreshToken, family, now);
        limiter.admitSession(family.id());
        repository.consume(refreshToken, now);
        return tokens.issue(family.user(), family.id(), now, family.expires());
    }

    @Transactional
    public void logout(String refreshToken) {
        var family = repository.lockFamily(refreshToken);
        if (family != null) {
            repository.revoke(family.id(), repository.now());
        }
    }

    private void replacePassword(UUID user, String currentHash, String newHash) {
        if (!repository.updatePasswordHash(user, currentHash, newHash)) {
            throw invalidCurrentPassword();
        }
        repository.revokeUserFamilies(user);
    }

    private void requireActiveFamily(AuthRepository.Family family, OffsetDateTime now) {
        if (family.revoked() || !family.expires().isAfter(now)) {
            throw unauthorized("Invalid refresh token.");
        }
    }

    private void revokeReplayedToken(
            String refreshToken, AuthRepository.Family family, OffsetDateTime now) {
        if (repository.isConsumed(refreshToken)) {
            repository.revoke(family.id(), now);
            throw unauthorized("Invalid refresh token.");
        }
    }

    private Tokens newSessionIfPasswordUnchanged(AuthRepository.User user) {
        // The account lock serializes login's session creation with password changes.
        if (!user.passwordHash().equals(repository.lockActivePasswordHash(user.id()))) {
            throw unauthorized("Invalid username or password.");
        }
        return newSession(user.id());
    }

    private Tokens newSession(UUID user) {
        UUID family = UUID.randomUUID();
        OffsetDateTime now = repository.now();
        OffsetDateTime expires = now.plus(security.refreshTokenTtl());
        repository.createFamily(family, user, expires);
        return tokens.issue(user, family, now, expires);
    }

    private static String canonical(String username) {
        return username.toLowerCase(Locale.ROOT);
    }

    private static UUID localAccountId(String subject) {
        try {
            return UUID.fromString(subject);
        } catch (IllegalArgumentException exception) {
            throw localAccountRequired();
        }
    }

    private static ApiException localAccountRequired() {
        return new ApiException(
                HttpStatus.FORBIDDEN, "LOCAL_ACCOUNT_REQUIRED", "A local account is required.");
    }

    private static ApiException invalidCurrentPassword() {
        return new ApiException(
                HttpStatus.FORBIDDEN, "INVALID_CURRENT_PASSWORD", "Current password is incorrect.");
    }

    private static void validatePassword(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_REQUEST",
                    "Password must not exceed 72 UTF-8 bytes.");
        }
    }

    private static ApiException accountDisabled() {
        return new ApiException(HttpStatus.FORBIDDEN, "ACCOUNT_DISABLED", "The account is disabled.");
    }

    private static ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", message);
    }

    public record Tokens(
            String accessToken,
            String tokenType,
            long expiresIn,
            String refreshToken,
            long refreshExpiresIn) {
        @Override
        public String toString() {
            return "Tokens[REDACTED]";
        }
    }
}
