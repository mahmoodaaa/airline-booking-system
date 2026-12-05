package com.project.notificationservice.service;

import com.project.notificationservice.config.NotificationContactProperties;
import com.project.notificationservice.contact.ContactResolution;
import com.project.notificationservice.contact.ContactResolution.Outcome;
import com.project.notificationservice.service.impl.NotificationContactServiceImpl;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Bounded real HTTP, signed credentials and deliberate response failures; no database/SMTP. */
class NotificationContactServiceTest {
    private static final String SECRET = "notification-contact-client-test-only-key-at-least-256-bits";
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final UUID userId = UUID.randomUUID();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile boolean block;
    private HttpServer server;
    private NotificationContactService client;

    @BeforeEach
    void setup() throws Exception {
        body.set(contact(userId, "ACTIVE", "customer@example.invalid"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            path.set(exchange.getRequestURI().getPath());
            arrived.countDown();
            if (block) {
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            }
            byte[] data = body.get().getBytes(StandardCharsets.UTF_8);
            if (status.get() == 302) exchange.getResponseHeaders().set("Location", origin() + "/redirect-target");
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), data.length);
            try (var output = exchange.getResponseBody()) { output.write(data); }
        });
        server.start();
        client = client(Duration.ofSeconds(2));
    }

    @AfterEach
    void close() {
        release.countDown();
        server.stop(0);
        Thread.interrupted();
    }

    @Test
    void authenticatedLookupUsesFreshShortLivedServiceCredentialsAndReturnsOnlyEligibleContact() {
        var result = client.resolve(userId);
        assertThat(result.outcome()).isEqualTo(Outcome.AVAILABLE);
        assertThat(result.email()).isEqualTo("customer@example.invalid");
        assertThat(result.userId()).isEqualTo(userId);
        assertThat(path.get()).isEqualTo("/internal/users/" + userId + "/notification-contact");
        var claims = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8)))
                .build().parseSignedClaims(authorization.get().substring(7)).getPayload();
        assertThat(claims.getSubject()).isEqualTo("notification-service");
        assertThat(claims.get("role", String.class)).isEqualTo("SERVICE");
        assertThat(claims.get("type", String.class)).isEqualTo("SERVICE");
        assertThat(claims.getExpiration().toInstant()).isAfter(Instant.now()).isBefore(Instant.now().plusSeconds(61));
        assertThat(result.toString()).doesNotContain(result.email());
        client.resolve(userId);
        assertThat(requests).hasValue(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING_VERIFICATION", "SUSPENDED"})
    void inactiveAccountsAreSkippedAndDoNotExposeEmail(String accountStatus) {
        body.set(contact(userId, accountStatus, "do-not-return@example.invalid"));
        var result = client.resolve(userId);
        assertThat(result.outcome()).isEqualTo(Outcome.SKIPPED);
        assertThat(result.reasonCode()).isEqualTo("ACCOUNT_NOT_ELIGIBLE");
        assertThat(result.email()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"404,FAILED,USER_NOT_FOUND", "401,FAILED,AUTH_CONTACT_UNAUTHORIZED", "403,FAILED,AUTH_CONTACT_UNAUTHORIZED",
            "429,RETRY,AUTH_CONTACT_TEMPORARY_FAILURE", "500,RETRY,AUTH_CONTACT_TEMPORARY_FAILURE",
            "503,RETRY,AUTH_CONTACT_TEMPORARY_FAILURE", "400,FAILED,AUTH_CONTACT_REJECTED"})
    void statusClassificationHasNoHiddenRetries(int httpStatus, Outcome expected, String code) {
        status.set(httpStatus);
        body.set("PRIVATE_SERVER_ERROR_BODY");
        var result = client.resolve(userId);
        assertThat(result.outcome()).isEqualTo(expected);
        assertThat(result.reasonCode()).isEqualTo(code);
        assertThat(result.email()).isNull();
        assertThat(requests).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-email", "Display Name <customer@example.invalid>", "customer@example.invalid\r\nBcc: victim@example.invalid", ""})
    void invalidAddressesFailBeforeAnySending(String email) {
        body.set(contact(userId, "ACTIVE", email));
        var result = client.resolve(userId);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.reasonCode()).isEqualTo("INVALID_EMAIL");
        assertThat(result.email()).isNull();
    }

    @Test
    void mismatchedIdentityUnknownStatusAndMalformedResponsesFailSafely() {
        body.set(contact(UUID.randomUUID(), "ACTIVE", "other@example.invalid"));
        assertThat(client.resolve(userId).reasonCode()).isEqualTo("AUTH_CONTACT_IDENTITY_MISMATCH");
        body.set(contact(userId, "UNKNOWN_STATUS", "customer@example.invalid"));
        assertThat(client.resolve(userId).reasonCode()).isEqualTo("AUTH_CONTACT_INVALID_RESPONSE");
        body.set("PRIVATE_INVALID_RESPONSE");
        assertThat(client.resolve(userId).reasonCode()).isEqualTo("AUTH_CONTACT_INVALID_RESPONSE");
    }

    @Test
    void redirectsAreNotFollowedWithServiceCredentials() {
        status.set(302);
        assertThat(client.resolve(userId).outcome()).isEqualTo(Outcome.FAILED);
        assertThat(requests).hasValue(1);
        assertThat(path.get()).doesNotContain("redirect-target");
    }

    @Test
    void timeoutIsRetryableAndRecoveryIsASeparateLookup() throws Exception {
        block = true;
        var bounded = client(Duration.ofMillis(250));
        var result = CompletableFuture.supplyAsync(() -> bounded.resolve(userId));
        try {
            assertThat(arrived.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.get(3, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.RETRY);
        } finally {
            block = false;
            release.countDown();
        }
        assertThat(client.resolve(userId).outcome()).isEqualTo(Outcome.AVAILABLE);
    }

    @Test
    void connectionFailureIsRetryable() {
        server.stop(0);
        assertThat(client.resolve(userId).reasonCode()).isEqualTo("AUTH_CONTACT_UNAVAILABLE");
    }

    @Test
    void databaseTransactionGuardPreventsHttpCall() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> client.resolve(userId)).hasMessageContaining("outside a database transaction");
            assertThat(requests).hasValue(0);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void interruptionPreservesTheFlagAndDoesNotBecomeACompletedLookup() {
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> client.resolve(userId)).hasMessage("AUTH_CONTACT_INTERRUPTED").hasNoCause();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private NotificationContactService client(Duration requestTimeout) {
        return new NotificationContactServiceImpl(new NotificationContactProperties(true, URI.create(origin()),
                Duration.ofSeconds(1), requestTimeout), mapper, SECRET);
    }

    private String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private String contact(UUID id, String accountStatus, String email) {
        var root = mapper.createObjectNode();
        root.put("success", true);
        var data = root.putObject("data");
        data.put("userId", id.toString());
        data.put("status", accountStatus);
        if (email == null) data.putNull("email"); else data.put("email", email);
        return mapper.writeValueAsString(root);
    }
}
