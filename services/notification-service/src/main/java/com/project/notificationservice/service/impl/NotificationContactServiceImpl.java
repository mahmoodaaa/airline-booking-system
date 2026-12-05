package com.project.notificationservice.service.impl;

import com.project.notificationservice.config.NotificationContactProperties;
import com.project.notificationservice.contact.ContactResolution;
import com.project.notificationservice.contact.ContactResolution.Outcome;
import com.project.notificationservice.service.NotificationContactService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import javax.crypto.SecretKey;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "notification.contact.enabled", havingValue = "true")
public class NotificationContactServiceImpl implements NotificationContactService {
    private final NotificationContactProperties properties;
    private final SecretKey key;
    private final HttpClient http;
    private final ObjectReader reader;

    public NotificationContactServiceImpl(NotificationContactProperties properties, ObjectMapper mapper,
            @Value("${notification.contact.jwt-secret:}") String secret) {
        this.properties = properties;
        URI uri = properties.baseUrl();
        if (uri == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) {
            throw new IllegalArgumentException("Auth contact base URL must be an HTTP(S) origin without credentials or path");
        }
        requireBounded(properties.connectTimeout());
        requireBounded(properties.requestTimeout());
        if (secret == null || secret.isBlank() || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("Auth contact SERVICE signing key must be configured with at least 256 bits");
        }
        this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.http = HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
        this.reader = mapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public ContactResolution resolve(UUID userId) {
        Objects.requireNonNull(userId, "userId is required");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Auth contact HTTP must run outside a database transaction");
        }
        Instant now = Instant.now();
        String token = Jwts.builder().subject("notification-service").claim("role", "SERVICE")
                .claim("type", "SERVICE").issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(60)))
                .signWith(key).compact();
        var request = HttpRequest.newBuilder(properties.baseUrl().resolve("/internal/users/" + userId + "/notification-contact"))
                .timeout(properties.requestTimeout()).header("Authorization", "Bearer " + token)
                .header("Accept", "application/json").GET().build();
        final HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("AUTH_CONTACT_INTERRUPTED");
        } catch (IOException ex) {
            return result(Outcome.RETRY, userId, "AUTH_CONTACT_UNAVAILABLE");
        }
        int status = response.statusCode();
        if (status == 404) return result(Outcome.FAILED, userId, "USER_NOT_FOUND");
        if (status == 401 || status == 403) return result(Outcome.FAILED, userId, "AUTH_CONTACT_UNAUTHORIZED");
        if (status == 429 || status >= 500 && status <= 599) {
            return result(Outcome.RETRY, userId, "AUTH_CONTACT_TEMPORARY_FAILURE");
        }
        if (status != 200) return result(Outcome.FAILED, userId, "AUTH_CONTACT_REJECTED");
        try {
            JsonNode root = reader.readTree(response.body());
            JsonNode data = root == null ? null : root.get("data");
            if (root == null || !root.path("success").isBoolean() || !root.path("success").booleanValue()
                    || data == null || !data.isObject() || !data.path("userId").isString()
                    || !data.path("status").isString()) {
                return result(Outcome.FAILED, userId, "AUTH_CONTACT_INVALID_RESPONSE");
            }
            String returnedId = data.path("userId").asString();
            if (returnedId.length() != 36 || !UUID.fromString(returnedId).equals(userId)) {
                return result(Outcome.FAILED, userId, "AUTH_CONTACT_IDENTITY_MISMATCH");
            }
            String accountStatus = data.path("status").asString();
            if (Set.of("PENDING_VERIFICATION", "SUSPENDED").contains(accountStatus)) {
                return result(Outcome.SKIPPED, userId, "ACCOUNT_NOT_ELIGIBLE");
            }
            if (!accountStatus.equals("ACTIVE")) return result(Outcome.FAILED, userId, "AUTH_CONTACT_INVALID_RESPONSE");
            JsonNode email = data.get("email");
            if (email == null || !email.isString() || !validEmail(email.asString())) {
                return result(Outcome.FAILED, userId, "INVALID_EMAIL");
            }
            return new ContactResolution(Outcome.AVAILABLE, userId, email.asString(), "CONTACT_AVAILABLE");
        } catch (JacksonException | IllegalArgumentException ex) {
            return result(Outcome.FAILED, userId, "AUTH_CONTACT_INVALID_RESPONSE");
        }
    }

    private static ContactResolution result(Outcome outcome, UUID userId, String reason) {
        return new ContactResolution(outcome, userId, null, reason);
    }

    private static boolean validEmail(String email) {
        if (email.isBlank() || email.length() > 320 || email.indexOf('@') <= 0
                || email.contains("\r") || email.contains("\n")) return false;
        try {
            var address = new InternetAddress(email, true);
            address.validate();
            return address.getPersonal() == null && email.equals(address.getAddress());
        } catch (AddressException ex) {
            return false;
        }
    }

    private static void requireBounded(Duration timeout) {
        if (timeout == null || timeout.toMillis() < 1 || timeout.toMillis() > 30000) {
            throw new IllegalArgumentException("Auth contact timeouts must be between 1 and 30000 milliseconds");
        }
    }
}
