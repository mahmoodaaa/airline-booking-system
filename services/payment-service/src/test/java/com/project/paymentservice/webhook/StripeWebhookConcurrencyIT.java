package com.project.paymentservice.webhook;

import com.project.paymentservice.PaymentServiceApplication;
import com.project.paymentservice.client.BookingClient;
import com.project.paymentservice.client.exception.BookingConfirmationRejectedException;
import com.project.paymentservice.client.exception.BookingIntegrationAmbiguousException;
import com.project.paymentservice.entity.Payment;
import com.project.paymentservice.entity.PaymentAttempt;
import com.project.paymentservice.enums.*;
import com.project.paymentservice.gateway.stripe.StripeRefundClient;
import com.project.paymentservice.repository.PaymentAttemptRepository;
import com.project.paymentservice.repository.PaymentRepository;
import com.stripe.model.Refund;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Actual HTTP/security/advice and PostgreSQL inbox; only external clients are replaced. */
@Testcontainers
@Timeout(90)
@SpringBootTest(classes = PaymentServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StripeWebhookConcurrencyIT {
    private static final String SIGNING_SECRET = "whsec_disposable_not_real";
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("stripe.secret-key", () -> "sk_test_disposable_not_real");
        registry.add("stripe.webhook-secret", () -> SIGNING_SECRET);
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
        registry.add("spring.jpa.show-sql", () -> "false");
    }

    @Value("${local.server.port}") int port;
    @Autowired PaymentRepository payments;
    @Autowired PaymentAttemptRepository attempts;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @MockitoBean BookingClient booking;
    @MockitoBean StripeRefundClient stripe;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach void cleanDisposableDatabase() {
        jdbc.execute("TRUNCATE outbox_events, stripe_webhook_events, payment_idempotency_records, payment_attempts, payments CASCADE");
    }

    @Test void concurrentDuplicateGets503ThenFailedOwnerCanRetryWithoutAnotherPaymentEvent() throws Exception {
        PaymentAttempt attempt = pending();
        String eventId = "evt_concurrent_confirmation";
        String payload = payload(attempt, eventId);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger confirmations = new AtomicInteger();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (confirmations.incrementAndGet() == 1) {
                entered.countDown();
                if (!release.await(30, TimeUnit.SECONDS)) throw new AssertionError("Owner was not released");
                throw new BookingIntegrationAmbiguousException("Controlled confirmation failure");
            }
            return null;
        }).when(booking).confirmBooking(attempt.getPayment().getBookingId(), attempt.getPayment().getId());

        HttpResponse<String> failed = duplicateDuringOwnedRequest(payload, eventId, entered, release, () -> {
            assertThat(confirmations.get()).isEqualTo(1);
            assertThat(eventCount("PaymentSucceeded")).isEqualTo(1);
            assertThat(eventCount("PaymentRefunded")).isZero();
            verifyNoInteractions(stripe);
        });
        assertThat(failed.statusCode()).isEqualTo(500);
        assertInbox(eventId, "FAILED");
        assertThat(payment(attempt).getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(payment(attempt).getBookingConfirmationStatus()).isEqualTo(BookingConfirmationStatus.PENDING);
        UUID originalEventId = jdbc.queryForObject("SELECT event_id FROM outbox_events", UUID.class);

        assertThat(post(payload).statusCode()).isEqualTo(200);
        assertInbox(eventId, "PROCESSED");
        assertThat(payment(attempt).getBookingConfirmationStatus()).isEqualTo(BookingConfirmationStatus.CONFIRMED);
        assertThat(eventCount("PaymentSucceeded")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT event_id FROM outbox_events", UUID.class)).isEqualTo(originalEventId);
        assertThat(post(payload).statusCode()).isEqualTo(200);
        assertInbox(eventId, "PROCESSED");
        assertThat(confirmations.get()).isEqualTo(2);
        verify(booking, times(2)).confirmBooking(any(), any());
        verifyNoInteractions(stripe);
    }

    @Test void concurrentDuplicateCannotCreateAnotherRefundAndLaterRetryReadsExistingRefund() throws Exception {
        PaymentAttempt attempt = pending();
        String eventId = "evt_concurrent_refund";
        String payload = payload(attempt, eventId);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger creations = new AtomicInteger();
        doThrow(new BookingConfirmationRejectedException("Booking expired", HttpStatus.CONFLICT))
                .when(booking).confirmBooking(any(), any());
        when(stripe.createRefund(any(), any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            creations.incrementAndGet(); entered.countDown();
            if (!release.await(30, TimeUnit.SECONDS)) throw new AssertionError("Owner was not released");
            return refund(attempt, "pending");
        });

        HttpResponse<String> failed = duplicateDuringOwnedRequest(payload, eventId, entered, release, () -> {
            assertThat(creations.get()).isEqualTo(1);
            assertThat(payment(attempt).getRefundStatus()).isEqualTo(RefundStatus.PENDING);
            assertThat(eventCount("PaymentSucceeded")).isEqualTo(1);
            assertThat(eventCount("PaymentRefunded")).isZero();
            verify(booking, times(1)).confirmBooking(any(), any());
        });
        assertThat(failed.statusCode()).isEqualTo(500);
        assertInbox(eventId, "FAILED");
        assertThat(payment(attempt).getRefundStatus()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(payment(attempt).getProviderRefundId()).isEqualTo("re_http_test");
        assertThat(eventCount("PaymentRefunded")).isZero();
        verify(stripe, never()).retrieveRefund(any());
        verify(stripe, never()).listRefunds(any());
        when(stripe.retrieveRefund("re_http_test")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return refund(attempt, "succeeded");
        });

        assertThat(post(payload).statusCode()).isEqualTo(200);
        assertInbox(eventId, "PROCESSED");
        assertThat(payment(attempt).getRefundStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(eventCount("PaymentSucceeded")).isEqualTo(1);
        assertThat(eventCount("PaymentRefunded")).isEqualTo(1);
        String completedInbox = inboxSnapshot(eventId);
        assertThat(post(payload).statusCode()).isEqualTo(200);
        assertThat(inboxSnapshot(eventId)).isEqualTo(completedInbox);
        assertThat(eventCount("PaymentSucceeded")).isEqualTo(1);
        assertThat(eventCount("PaymentRefunded")).isEqualTo(1);
        verify(stripe, times(1)).createRefund(any(), any());
        verify(stripe, times(1)).retrieveRefund("re_http_test");
        verify(stripe, never()).listRefunds(any());
        verify(booking, times(2)).confirmBooking(any(), any());
    }

    @Test void invalidSignatureStillReturns400WithoutInboxOrFinancialEffects() throws Exception {
        var request = HttpRequest.newBuilder(endpoint()).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header("Stripe-Signature", "invalid")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stripe_webhook_events", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
        verifyNoInteractions(booking, stripe);
    }

    private HttpResponse<String> duplicateDuringOwnedRequest(String payload, String eventId,
            CountDownLatch entered, CountDownLatch release, Runnable checkEffects) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var owner = executor.submit(() -> post(payload));
        try {
            assertThat(entered.await(15, TimeUnit.SECONDS)).as("Owner reached controlled network boundary").isTrue();
            assertInbox(eventId, "PROCESSING");
            String ownedInbox = inboxSnapshot(eventId);
            HttpResponse<String> duplicate = post(payload);
            assertThat(duplicate.statusCode()).isEqualTo(503);
            var error = mapper.readTree(duplicate.body());
            assertThat(error.isObject()).isTrue();
            assertThat(error.size()).isEqualTo(1);
            assertThat(error.path("message").asText()).isEqualTo("Webhook processing is in progress. Please retry.");
            assertThat(owner.isDone()).isFalse();
            assertThat(inboxSnapshot(eventId)).as("Duplicate must not change any committed owner field").isEqualTo(ownedInbox);
            checkEffects.run();
            release.countDown();
            return owner.get(15, TimeUnit.SECONDS);
        } finally {
            release.countDown(); executor.shutdown();
            if (!executor.awaitTermination(15, TimeUnit.SECONDS)) executor.shutdownNow();
        }
    }

    private PaymentAttempt pending() {
        Payment payment = payments.saveAndFlush(Payment.builder().bookingId(UUID.randomUUID()).userId(UUID.randomUUID())
                .amount(new BigDecimal("240.120")).currency("USD").status(PaymentStatus.PENDING)
                .bookingConfirmationStatus(BookingConfirmationStatus.NOT_STARTED).refundStatus(RefundStatus.NOT_STARTED).build());
        return attempts.saveAndFlush(PaymentAttempt.builder().payment(payment).provider(PaymentProvider.STRIPE)
                .paymentMethod(PaymentMethodType.CARD).providerIdempotencyKey(UUID.randomUUID().toString())
                .providerCheckoutId("cs_" + UUID.randomUUID()).providerPaymentId("pi_" + UUID.randomUUID())
                .status(PaymentAttemptStatus.OPEN).build());
    }
    private Payment payment(PaymentAttempt attempt) {
        return payments.findById(attempt.getPayment().getId()).orElseThrow();
    }
    private int eventCount(String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type=?", Integer.class, type);
    }
    private void assertInbox(String eventId, String state) {
        assertThat(jdbc.queryForObject("SELECT processing_status FROM stripe_webhook_events WHERE stripe_event_id=?", String.class, eventId))
                .isEqualTo(state);
    }
    private String inboxSnapshot(String eventId) {
        return jdbc.queryForObject("SELECT to_jsonb(e)::text FROM stripe_webhook_events e WHERE stripe_event_id=?", String.class, eventId);
    }
    private Refund refund(PaymentAttempt attempt, String status) {
        Refund refund = new Refund(); refund.setId("re_http_test"); refund.setStatus(status);
        refund.setPaymentIntent(attempt.getProviderPaymentId()); return refund;
    }
    private URI endpoint() { return URI.create("http://localhost:" + port + "/api/webhooks/stripe"); }
    private HttpResponse<String> post(String payload) throws Exception {
        long timestamp = Instant.now().getEpochSecond(); Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SIGNING_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8)));
        var request = HttpRequest.newBuilder(endpoint()).timeout(Duration.ofSeconds(45))
                .header("Content-Type", "application/json").header("Stripe-Signature", "t=" + timestamp + ",v1=" + signature)
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
    private String payload(PaymentAttempt attempt, String eventId) {
        return """
                {"id":"%s","object":"event","type":"checkout.session.completed","api_version":"%s",
                 "created":1795169725,"data":{"object":{"id":"%s","object":"checkout.session",
                 "mode":"payment","payment_status":"paid","payment_intent":"%s","amount_total":24012,"currency":"usd",
                 "metadata":{"payment_id":"%s","attempt_id":"%s","booking_id":"%s"}}}}
                """.formatted(eventId, com.stripe.Stripe.API_VERSION, attempt.getProviderCheckoutId(), attempt.getProviderPaymentId(),
                attempt.getPayment().getId(), attempt.getId(), attempt.getPayment().getBookingId());
    }
}
