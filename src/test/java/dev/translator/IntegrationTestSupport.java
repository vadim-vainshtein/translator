package dev.translator;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import dev.translator.auth.AuthRepository;
import dev.translator.config.TranslatorProperties;
import dev.translator.quota.QuotaService;

import liquibase.integration.spring.SpringLiquibase;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class IntegrationTestSupport {
    // One container and context serve every integration test class.
    static final PostgreSQLContainer postgres = startedPostgres();
    static final RSAKey key = key();
    static final String privateKeyLocation = privateKeyLocation();
    static final AtomicInteger providerCalls = new AtomicInteger();
    static final AtomicReference<String> upstreamResponse = new AtomicReference<>();
    static final AtomicReference<String> capturedRequest = new AtomicReference<>();
    static final HttpServer upstream = server();
    static final String issuer = "translator";
    static final String adminPassword = "test-only-admin-password";
    static final String userPassword = "correct horse battery";
    static final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();

    @Value("${local.server.port}")
    int port;

    @Autowired JdbcTemplate jdbc;
    @Autowired AuthRepository authRepository;
    @Autowired QuotaService quota;
    @Autowired TranslatorProperties properties;
    @Autowired SpringLiquibase liquibase;

    @MockitoSpyBean
    PasswordEncoder passwords;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("translator.security.audience", () -> "translator-api");
        registry.add("ADMIN_PASSWORD", () -> adminPassword);
        registry.add("translator.security.private-key-location", () -> privateKeyLocation);
        registry.add("translator.openai.base-url", () -> base() + "/v1/");
        registry.add("translator.openai.api-key", () -> "test-only-key");
        registry.add("translator.openai.timeout", () -> "1s");
        registry.add("translator.limits.requests-per-minute", () -> "3");
        registry.add("translator.limits.global-concurrent-requests", () -> "3");
        registry.add("translator.limits.global-daily-tokens", () -> "300000");
        registry.add("translator.limits.body-timeout", () -> "500ms");
        registry.add("translator.limits.concurrent-bodies", () -> "2");
        registry.add("translator.limits.concurrent-auth-bodies", () -> "2");
        registry.add("management.server.port", () -> "0");
        registry.add("translator.retention.initial-delay", () -> "1h");
        registry.add("translator.models.translation-fast.model", () -> "gpt-4.1-mini");
        registry.add("server.tomcat.threads.max", () -> "2");
        registry.add("server.tomcat.threads.min-spare", () -> "2");
        registry.add(
                "translator.models.translation-quality.required-scope", () -> "translate:premium");
    }

    @BeforeEach
    void reset() throws Exception {
        jdbc.execute(
                "TRUNCATE translation_request, translation_history, quota_account, "
                        + "quota_usage_day, auth_refresh_token, auth_refresh_family, "
                        + "auth_rate_limit, admin_audit");
        jdbc.update("DELETE FROM auth_user WHERE username <> 'admin'");
        providerCalls.set(0);
        capturedRequest.set(null);
        replyWithTranslation(
                Map.of("translatedText", "Доброе утро!"), Map.of("input_tokens", 100, "output_tokens", 20));
    }

    void replyWithTranslation(Map<String, ?> translation, Map<String, Object> usage)
            throws Exception {
        var content = Map.of("type", "output_text", "text", json.writeValueAsString(translation));
        var message = Map.of("type", "message", "status", "completed", "content", List.of(content));
        upstreamResponse.set(json.writeValueAsString(
                Map.of("status", "completed", "output", List.of(message), "usage", usage)));
    }

    HttpResponse<String> auth(String action, String body) throws Exception {
        return auth(action, body, null);
    }

    HttpResponse<String> auth(String action, String body, String accessToken) throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/auth/" + action))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json");
        if (accessToken != null) {
            builder.header("Authorization", "Bearer " + accessToken);
        }
        return http.send(
                builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> register(String body) throws Exception {
        String adminToken =
                token(
                        "test-admin",
                        "translator-api",
                        Instant.now().plusSeconds(300),
                        "users:create",
                        key);
        return auth("register", body, adminToken);
    }

    JsonNode createUserAndLogin(String username) throws Exception {
        assertThat(register(credentials(username, userPassword)).statusCode()).isEqualTo(201);
        return login(username, userPassword);
    }

    JsonNode login(String username, String password) throws Exception {
        var response = auth("login", credentials(username, password));
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    String credentials(String username, String password) throws Exception {
        return json.writeValueAsString(Map.of("username", username, "password", password));
    }

    String refreshBody(String token) throws Exception {
        return json.writeValueAsString(Map.of("refreshToken", token));
    }

    JsonNode withoutRequestId(String body) throws Exception {
        var error = (tools.jackson.databind.node.ObjectNode) json.readTree(body);
        assertThat(error.path("requestId").asText()).matches("[0-9a-f]{8}");
        error.remove("requestId");
        return error;
    }

    String sha256(String value) throws Exception {
        return HexFormat.of()
                .formatHex(
                        java.security.MessageDigest.getInstance("SHA-256")
                                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    HttpResponse<String> post(String accessToken, String body) throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/translations"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json");
        if (accessToken != null) {
            builder.header("Authorization", "Bearer " + accessToken);
        }
        return http.send(
                builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> get(String token, String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("Authorization", "Bearer " + token)
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    String request() {
        return "{\"text\":\"Good morning!\",\"sourceLanguage\":\"en\","
                + "\"targetLanguage\":\"ru\",\"model\":\"translation-fast\"}";
    }

    String validToken(String subject) throws Exception {
        return token(
                subject, "translator-api", Instant.now().plusSeconds(300), "translate:write", key);
    }

    String token(
            String subject, String audience, Instant expires, String scope, RSAKey signingKey)
            throws Exception {
        var builder =
                new JWTClaimsSet.Builder()
                        .issuer(issuer)
                        .subject(subject)
                        .audience(audience)
                        .issueTime(new Date())
                        .claim("scope", scope);
        if (expires != null) {
            builder.expirationTime(Date.from(expires));
        }
        return sign(builder.build(), signingKey);
    }

    String sign(JWTClaimsSet claims, RSAKey signingKey) throws Exception {
        var signed =
                new SignedJWT(
                        new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
                        claims);
        signed.sign(new RSASSASigner(signingKey));
        return signed.serialize();
    }

    static RSAKey key() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (JOSEException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static String privateKeyLocation() {
        try {
            var path = Files.createTempFile("translator-test-signing-", ".pem");
            String encoded =
                    Base64.getMimeEncoder(64, new byte[] {'\n'})
                            .encodeToString(key.toPrivateKey().getEncoded());
            Files.writeString(
                    path,
                    "-----BEGIN PRIVATE KEY-----\n" + encoded + "\n-----END PRIVATE KEY-----\n");
            path.toFile().deleteOnExit();
            return path.toUri().toString();
        } catch (Exception exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    static String base() {
        return "http://127.0.0.1:" + upstream.getAddress().getPort();
    }

    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/v1/responses",
                    exchange -> {
                        providerCalls.incrementAndGet();
                        capturedRequest.set(
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8));
                        byte[] response = upstreamResponse.get().getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, response.length);
                        try (var stream = exchange.getResponseBody()) {
                            stream.write(response);
                        }
                    });
            server.start();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
            return server;
        } catch (Exception exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static PostgreSQLContainer startedPostgres() {
        var container = new PostgreSQLContainer("postgres:17-alpine");
        container.start();
        return container;
    }
}
