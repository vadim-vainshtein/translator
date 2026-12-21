package dev.translator.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Account administration for tokens with the users:manage scope. */
@RestController
@RequestMapping("/v1/admin/users")
public class AdminController {
    private final AuthService auth;

    public AdminController(AuthService auth) {
        this.auth = auth;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<List<AccountView>> list() {
        var accounts = auth.listAccounts().stream().map(AccountView::from).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(accounts);
    }

    @PostMapping("/{user}/disable")
    ResponseEntity<Void> disable(@PathVariable UUID user, JwtAuthenticationToken authentication) {
        auth.setDisabled(actor(authentication), user, true);
        return noContent();
    }

    @PostMapping("/{user}/enable")
    ResponseEntity<Void> enable(@PathVariable UUID user, JwtAuthenticationToken authentication) {
        auth.setDisabled(actor(authentication), user, false);
        return noContent();
    }

    @PostMapping(value = "/{user}/password", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> resetPassword(
            @PathVariable UUID user,
            @Valid @RequestBody PasswordReset body,
            JwtAuthenticationToken authentication) {
        auth.resetPassword(actor(authentication), user, body.newPassword());
        return noContent();
    }

    @PostMapping("/{user}/revoke-sessions")
    ResponseEntity<Void> revokeSessions(
            @PathVariable UUID user, JwtAuthenticationToken authentication) {
        auth.revokeSessions(actor(authentication), user);
        return noContent();
    }

    private static String actor(JwtAuthenticationToken authentication) {
        return authentication.getToken().getSubject();
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    public record PasswordReset(@NotNull @Size(min = 12, max = 72) String newPassword) {
        @Override
        public String toString() {
            return "PasswordReset[REDACTED]";
        }
    }

    public record AccountView(
            UUID id,
            String username,
            OffsetDateTime createdAt,
            boolean disabled,
            boolean administrator,
            long activeSessions) {
        static AccountView from(AuthRepository.AccountSummary account) {
            return new AccountView(
                    account.id(),
                    account.username(),
                    account.createdAt(),
                    account.disabled(),
                    account.administrator(),
                    account.activeSessions());
        }
    }
}
