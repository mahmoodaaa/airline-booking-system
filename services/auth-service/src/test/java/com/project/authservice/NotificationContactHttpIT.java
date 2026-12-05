package com.project.authservice;

import com.project.authservice.entity.User;
import com.project.authservice.dto.response.NotificationContactResponse;
import com.project.authservice.enums.UserRole;
import com.project.authservice.enums.UserStatus;
import com.project.authservice.repository.UserRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Real Tomcat HTTP + security filter/authorization + disposable PostgreSQL. No mocked authentication. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = AuthServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.jpa.hibernate.ddl-auto=create-drop", "spring.jpa.show-sql=false", "debug=false",
                "logging.level.org.hibernate.SQL=OFF", "logging.level.org.hibernate.type.descriptor.sql.BasicBinder=OFF",
                "logging.level.org.springframework.web=INFO", "logging.level.com.project.authservice=WARN",
                "jwt.secret=notification-contact-http-test-signing-key-at-least-256-bits"})
class NotificationContactHttpIT {
    private static final String SECRET = "notification-contact-http-test-signing-key-at-least-256-bits";
    private static final String PASSWORD = "Fixture-password-123!";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("auth_test").withUsername("test").withPassword("test");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper mapper;
    @Autowired Environment environment;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private User customer;

    @BeforeEach
    void seed() {
        users.deleteAll();
        customer = save("customer@example.invalid", UserStatus.ACTIVE, UserRole.CUSTOMER);
    }

    @Test
    void onlyNotificationServiceCanReadMinimalActiveContact() throws Exception {
        var response = request("GET", contactPath(customer.getId()), serviceToken("notification-service", "SERVICE", "SERVICE", 60), null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = mapper.readTree(response.body());
        assertThat(body.path("success").booleanValue()).isTrue();
        assertThat(Set.copyOf(body.path("data").propertyNames())).containsExactlyInAnyOrder("userId", "status", "email");
        assertThat(body.path("data").path("userId").asString()).isEqualTo(customer.getId().toString());
        assertThat(body.path("data").path("email").asString()).isEqualTo(customer.getEmail());
        assertThat(response.body()).doesNotContain("passwordHash", "verificationToken", "PRIVATE_VERIFICATION_TOKEN", customer.getPasswordHash());
        assertThat(new NotificationContactResponse(customer.getId(), customer.getStatus(), customer.getEmail()).toString())
                .doesNotContain(customer.getEmail());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING_VERIFICATION", "SUSPENDED"})
    void inactiveContactReturnsStatusWithoutEmail(String status) throws Exception {
        customer.setStatus(UserStatus.valueOf(status));
        users.saveAndFlush(customer);
        var response = request("GET", contactPath(customer.getId()), serviceToken("notification-service", "SERVICE", "SERVICE", 60), null);
        assertThat(response.statusCode()).isEqualTo(200);
        var data = mapper.readTree(response.body()).path("data");
        assertThat(data.path("status").asString()).isEqualTo(status);
        assertThat(data.path("email").isNull() || data.path("email").isMissingNode()).isTrue();
        assertThat(response.body()).doesNotContain(customer.getEmail());
    }

    @Test
    void missingUserReturnsSafe404() throws Exception {
        var response = request("GET", contactPath(UUID.randomUUID()), serviceToken("notification-service", "SERVICE", "SERVICE", 60), null);
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(mapper.readTree(response.body()).path("data").isNull()).isTrue();
    }

    @Test
    void customerLoginAndExistingProfileStillWorkButCannotReadInternalContact() throws Exception {
        String token = login(customer.getEmail());
        var profile = request("GET", "/api/users/profile", token, null);
        assertThat(profile.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(profile.body()).path("data").path("email").asString()).isEqualTo(customer.getEmail());
        assertThat(request("GET", "/api/auth/me", token, null).statusCode()).isEqualTo(200);
        assertThat(request("GET", contactPath(customer.getId()), token, null).statusCode()).isEqualTo(403);
    }

    @Test
    void adminAuthenticationStillWorksWithoutGrantingInternalServiceAccess() throws Exception {
        var admin = save("admin@example.invalid", UserStatus.ACTIVE, UserRole.ADMIN);
        String token = login(admin.getEmail());
        assertThat(request("GET", "/api/users/" + customer.getId(), token, null).statusCode()).isEqualTo(200);
        assertThat(request("GET", contactPath(customer.getId()), token, null).statusCode()).isEqualTo(403);
    }

    @Test
    void customerRefreshStillIssuesAWorkingCustomerAccessToken() throws Exception {
        var login = request("POST", "/api/auth/login", null,
                mapper.writeValueAsString(java.util.Map.of("email", customer.getEmail(), "password", PASSWORD)));
        assertThat(login.statusCode()).isEqualTo(200);
        String refresh = mapper.readTree(login.body()).path("data").path("refreshToken").asString();
        var response = request("POST", "/api/auth/refresh-token", null,
                mapper.writeValueAsString(java.util.Map.of("refreshToken", refresh)));
        assertThat(response.statusCode()).isEqualTo(200);
        String access = mapper.readTree(response.body()).path("data").path("accessToken").asString();
        assertThat(request("GET", "/api/users/profile", access, null).statusCode()).isEqualTo(200);
        assertThat(request("GET", contactPath(customer.getId()), access, null).statusCode()).isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-service", "missing-type", "wrong-role", "wrong-type"})
    void correctlySignedButUnauthorizedServiceClaimsAreForbidden(String variation) throws Exception {
        String sub = variation.equals("wrong-service") ? "payment-service" : "notification-service";
        String role = variation.equals("wrong-role") ? "CUSTOMER" : "SERVICE";
        String type = variation.equals("missing-type") ? null : variation.equals("wrong-type") ? "USER" : "SERVICE";
        assertThat(request("GET", contactPath(customer.getId()), serviceToken(sub, role, type, 60), null).statusCode()).isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "bad-signature", "expired", "missing-expiration", "malformed"})
    void invalidOrExpiredCredentialsReturnUnauthorized(String variation) throws Exception {
        String token = switch (variation) {
            case "missing" -> null;
            case "malformed" -> "not-a-jwt";
            case "expired" -> serviceToken("notification-service", "SERVICE", "SERVICE", -60);
            case "missing-expiration" -> serviceToken("notification-service", "SERVICE", "SERVICE", null);
            case "bad-signature" -> Jwts.builder().subject("notification-service").claim("role", "SERVICE")
                    .claim("type", "SERVICE").expiration(Date.from(Instant.now().plusSeconds(60)))
                    .signWith(Keys.hmacShaKeyFor("other-http-test-key-at-least-256-bits-long".getBytes(StandardCharsets.UTF_8))).compact();
            default -> throw new IllegalArgumentException();
        };
        assertThat(request("GET", contactPath(customer.getId()), token, null).statusCode()).isEqualTo(401);
    }

    @Test
    void serviceCannotAccessOtherRoutesMethodsOrImpersonateAnAdminViaEmailClaim() throws Exception {
        var admin = save("admin@example.invalid", UserStatus.ACTIVE, UserRole.ADMIN);
        String token = Jwts.builder().subject("notification-service").claim("role", "SERVICE").claim("type", "SERVICE")
                .claim("email", admin.getEmail()).expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        assertThat(request("POST", contactPath(customer.getId()), token, "{}").statusCode()).isEqualTo(403);
        assertThat(request("GET", "/internal/users/" + customer.getId() + "/other", token, null).statusCode()).isEqualTo(403);
        assertThat(request("GET", "/api/users/profile", token, null).statusCode()).isEqualTo(403);
        assertThat(request("GET", "/api/users/" + customer.getId(), token, null).statusCode()).isEqualTo(403);
        assertThat(request("POST", "/api/auth/refresh-token", null,
                mapper.writeValueAsString(java.util.Map.of("refreshToken", token))).statusCode()).isEqualTo(403);
    }

    private User save(String email, UserStatus status, UserRole role) {
        return users.saveAndFlush(User.builder().firstName("Fixture").lastName("Customer").email(email)
                .passwordHash(encoder.encode(PASSWORD)).status(status).role(role)
                .verificationToken("PRIVATE_VERIFICATION_TOKEN_" + UUID.randomUUID()).build());
    }

    private String login(String email) throws Exception {
        String json = mapper.writeValueAsString(java.util.Map.of("email", email, "password", PASSWORD));
        var response = request("POST", "/api/auth/login", null, json);
        assertThat(response.statusCode()).isEqualTo(200);
        return mapper.readTree(response.body()).path("data").path("accessToken").asString();
    }

    private String serviceToken(String sub, String role, String type, Integer expirationSeconds) {
        var builder = Jwts.builder().subject(sub).claim("role", role);
        if (type != null) builder.claim("type", type);
        if (expirationSeconds != null) builder.expiration(Date.from(Instant.now().plusSeconds(expirationSeconds)));
        return builder.signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private String contactPath(UUID userId) { return "/internal/users/" + userId + "/notification-contact"; }

    private HttpResponse<String> request(String method, String path, String token, String body) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + environment.getRequiredProperty("local.server.port") + path);
        var builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if (body != null) builder.header("Content-Type", "application/json");
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
