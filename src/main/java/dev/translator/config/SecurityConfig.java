package dev.translator.config;

import dev.translator.auth.AuthService;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.converter.RsaKeyConverters;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;

import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.List;

@Configuration
public class SecurityConfig {
    @Bean
    RSAKey signingKey(TranslatorProperties properties, ResourceLoader resources) throws Exception {
        var privateKey = loadPrivateKey(properties.security().privateKeyLocation(), resources);
        var publicKey = publicKey(privateKey);
        return new RSAKey.Builder(publicKey).privateKey(privateKey).keyIDFromThumbprint().build();
    }

    private RSAPrivateCrtKey loadPrivateKey(String location, ResourceLoader resources)
            throws Exception {
        try (var input = resources.getResource(location).getInputStream()) {
            var key = (RSAPrivateCrtKey) RsaKeyConverters.pkcs8().convert(input);
            if (key == null || key.getModulus().bitLength() < 2048) {
                throw new IllegalArgumentException(
                        "JWT signing key must be an RSA PKCS#8 private key of at least 2048 bits.");
            }
            return key;
        }
    }

    private RSAPublicKey publicKey(RSAPrivateCrtKey privateKey) throws Exception {
        var specification =
                new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent());
        return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(specification);
    }

    @Bean
    JwtEncoder jwtEncoder(RSAKey key) {
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key)));
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    JwtDecoder jwtDecoder(
            TranslatorProperties properties, RSAKey key, ObjectProvider<AuthService> accounts)
            throws Exception {
        var security = properties.security();
        var decoder =
                NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey())
                        .signatureAlgorithm(SignatureAlgorithm.RS256)
                        .build();
        decoder.setJwtValidator(
                new DelegatingOAuth2TokenValidator<>(
                        List.of(
                                new JwtTimestampValidator(Duration.ZERO),
                                new JwtIssuerValidator(security.issuer()),
                                claimsValidator(security.audience()),
                                enabledAccountValidator(accounts))));
        return decoder;
    }

    // Disabling an account revokes its refresh sessions; this also stops access tokens
    // that were issued before, instead of letting them work until they expire.
    private OAuth2TokenValidator<Jwt> enabledAccountValidator(ObjectProvider<AuthService> accounts) {
        return jwt -> {
            if (!accounts.getObject().isDisabled(jwt.getSubject())) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "The account is disabled.", null));
        };
    }

    private OAuth2TokenValidator<Jwt> claimsValidator(String audience) {
        return jwt -> {
            if (hasRequiredClaims(jwt, audience)) {
                return OAuth2TokenValidatorResult.success();
            }
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Required token claims are invalid.", null));
        };
    }

    private boolean hasRequiredClaims(Jwt jwt, String audience) {
        return jwt.getExpiresAt() != null
                && jwt.getSubject() != null
                && !jwt.getSubject().isBlank()
                && jwt.getAudience() != null
                && jwt.getAudience().contains(audience);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(
                        session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(SecurityConfig::browserHeaders)
                .authorizeHttpRequests(
                        auth ->
                                auth.requestMatchers(
                                                HttpMethod.GET,
                                                "/",
                                                "/index.html",
                                                "/app.css",
                                                "/app.js",
                                                "/session-store.js",
                                                "/actuator/health",
                                                "/actuator/health/**")
                                        .permitAll()
                                        .requestMatchers(HttpMethod.POST, "/v1/auth/register")
                                        .hasAuthority("SCOPE_users:create")
                                        .requestMatchers("/v1/admin/**")
                                        .hasAuthority("SCOPE_users:manage")
                                        .requestMatchers(HttpMethod.POST, "/v1/auth/change-password")
                                        .authenticated()
                                        .requestMatchers(
                                                HttpMethod.POST,
                                                "/v1/auth/login",
                                                "/v1/auth/refresh",
                                                "/v1/auth/logout")
                                        .permitAll()
                                        .requestMatchers(HttpMethod.POST, "/v1/translations")
                                        .hasAuthority("SCOPE_translate:write")
                                        .requestMatchers(
                                                HttpMethod.GET,
                                                "/v1/models",
                                                "/v1/languages",
                                                "/v1/translation-cost",
                                                "/v1/translation-history")
                                        .hasAuthority("SCOPE_translate:write")
                                        .requestMatchers(HttpMethod.DELETE, "/v1/translation-history")
                                        .hasAuthority("SCOPE_translate:write")
                                        .anyRequest()
                                        .denyAll())
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> {}))
                .build();
    }

    // The browser client uses only same-origin scripts, styles, and API calls.
    private static void browserHeaders(HeadersConfigurer<HttpSecurity> headers) {
        headers.contentSecurityPolicy(
                        csp ->
                                csp.policyDirectives(
                                        "default-src 'none'; script-src 'self'; style-src 'self'; "
                                                + "img-src 'self' data:; connect-src 'self'; "
                                                + "base-uri 'none'; form-action 'self'; "
                                                + "frame-ancestors 'none'"))
                .referrerPolicy(
                        referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER))
                .permissionsPolicyHeader(
                        permissions ->
                                permissions.policy(
                                        "camera=(), microphone=(), geolocation=(), payment=(), "
                                                + "usb=(), clipboard-write=(self)"));
    }
}
