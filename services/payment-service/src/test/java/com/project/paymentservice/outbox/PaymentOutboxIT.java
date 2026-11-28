package com.project.paymentservice.outbox;

import com.project.paymentservice.PaymentServiceApplication;
import com.project.paymentservice.entity.Payment;
import com.project.paymentservice.entity.PaymentAttempt;
import com.project.paymentservice.enums.*;
import com.project.paymentservice.outbox.event.PaymentSucceededPayload;
import com.project.paymentservice.outbox.event.PaymentRefundedPayload;
import com.project.paymentservice.outbox.writer.OutboxWriter;
import com.project.paymentservice.repository.PaymentAttemptRepository;
import com.project.paymentservice.repository.PaymentRepository;
import com.project.paymentservice.service.PaymentTransactionService;
import com.project.paymentservice.service.StripeWebhookService;
import com.project.paymentservice.service.impl.BookingRejectedRefundService;
import com.project.paymentservice.gateway.stripe.StripeRefundClient;
import com.project.paymentservice.gateway.exception.GatewayAmbiguousException;
import com.project.paymentservice.client.BookingClient;
import com.project.paymentservice.client.exception.BookingIntegrationAmbiguousException;
import com.project.paymentservice.client.exception.BookingConfirmationRejectedException;
import com.project.common.exception.ConflictException;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import com.stripe.exception.ApiConnectionException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.HexFormat;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Testcontainers
@SpringBootTest(classes = PaymentServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class PaymentOutboxIT {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("stripe.secret-key", () -> "sk_test_disposable_not_real");
        registry.add("stripe.webhook-secret", () -> "whsec_disposable_not_real");
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
        registry.add("spring.jpa.show-sql", () -> "false");
    }
    @Autowired PaymentTransactionService transactions;
    @Autowired PaymentRepository payments;
    @Autowired PaymentAttemptRepository attempts;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired OutboxWriter writer;
    @Autowired PaymentOutboxEventFactory factory;
    @MockitoSpyBean ObjectMapper mapper;
    @MockitoBean StripeRefundClient stripeRefunds;
    @MockitoBean BookingClient bookingClient;
    @Autowired BookingRejectedRefundService refunds;
    @Autowired StripeWebhookService webhooks;
    private static final LocalDateTime SUCCESS_TIME = LocalDateTime.of(2026, 11, 20, 10, 15, 25, 123456789);

    @BeforeEach void clean() {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_outbox ON outbox_events");
        jdbc.execute("TRUNCATE outbox_events, stripe_webhook_events, payment_idempotency_records, payment_attempts, payments CASCADE");
    }

    @Test void successAndCanonicalReplayProduceOneDurableEvent() {
        PaymentAttempt attempt = pending();
        assertThat(succeed(attempt).canonicalSuccess()).isTrue();
        UUID originalEventId = jdbc.queryForObject("SELECT event_id FROM outbox_events", UUID.class);
        assertThat(succeed(attempt).canonicalSuccess()).isTrue();
        assertThat(transactions.markPaymentSucceededFromWebhook(attempt.getPayment().getId(), attempt.getId(),
                attempt.getPayment().getBookingId(), attempt.getProviderCheckoutId(), attempt.getProviderPaymentId(),
                24012, "USD", SUCCESS_TIME.plusDays(1)).canonicalSuccess()).isTrue();
        assertThat(jdbc.queryForObject("SELECT event_id FROM outbox_events", UUID.class)).isEqualTo(originalEventId);
        Payment payment = payments.findById(attempt.getPayment().getId()).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(payment.getBookingConfirmationStatus()).isEqualTo(BookingConfirmationStatus.PENDING);
        assertThat(payment.getSucceededAttemptId()).isEqualTo(attempt.getId());
        assertThat(payment.getSucceededAt()).isBefore(SUCCESS_TIME.plusSeconds(1));
        assertThat(attempts.findById(attempt.getId()).orElseThrow().getStatus()).isEqualTo(PaymentAttemptStatus.SUCCEEDED);
        assertThat(count("PaymentSucceeded")).isEqualTo(1);
        assertEvent(payment, "PaymentSucceeded", "succeededAt", payment.getSucceededAt());
        assertThat(jdbc.queryForObject("SELECT payload->>'amount' FROM outbox_events", String.class)).isEqualTo("240.120");
    }

    @Test void competingFinancialSuccessesKeepOneCanonicalEventAndBothFinancialFacts() throws Exception {
        PaymentAttempt first = pending();
        PaymentAttempt second = attempt(first.getPayment());
        var results = concurrently(() -> succeed(first).canonicalSuccess(), () -> succeed(second).canonicalSuccess());
        assertThat(results).containsExactlyInAnyOrder(true, false);
        Payment payment = payments.findById(first.getPayment().getId()).orElseThrow();
        assertThat(payment.getSucceededAttemptId()).isIn(first.getId(), second.getId());
        assertThat(attempts.findAll()).allMatch(a -> a.getStatus() == PaymentAttemptStatus.SUCCEEDED);
        assertThat(count("PaymentSucceeded")).isEqualTo(1);
    }

    @Test void concurrentSameAttemptReplayProducesOneEvent() throws Exception {
        PaymentAttempt attempt = pending();
        assertThat(concurrently(() -> succeed(attempt).canonicalSuccess(), () -> succeed(attempt).canonicalSuccess()))
                .containsExactly(true, true);
        assertThat(count("PaymentSucceeded")).isEqualTo(1);
    }

    @Test void invalidAmountCurrencyOrBookingCannotCreateFinancialFact() {
        PaymentAttempt attempt = pending();
        assertThatThrownBy(() -> transactions.markPaymentSucceededFromWebhook(attempt.getPayment().getId(),
                attempt.getId(), attempt.getPayment().getBookingId(), attempt.getProviderCheckoutId(),
                attempt.getProviderPaymentId(), 1, "USD", SUCCESS_TIME)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> transactions.markPaymentSucceededFromWebhook(attempt.getPayment().getId(),
                attempt.getId(), attempt.getPayment().getBookingId(), attempt.getProviderCheckoutId(),
                attempt.getProviderPaymentId(), 24012, "EUR", SUCCESS_TIME)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> transactions.markPaymentSucceededFromWebhook(attempt.getPayment().getId(),
                attempt.getId(), UUID.randomUUID(), attempt.getProviderCheckoutId(),
                attempt.getProviderPaymentId(), 24012, "USD", SUCCESS_TIME)).isInstanceOf(RuntimeException.class);
        assertPending(attempt);
    }

    @Test void successInsertFailureRollsBackAttemptAndPayment() {
        PaymentAttempt attempt = pending();
        failInsert("PaymentSucceeded");
        assertThatThrownBy(() -> succeed(attempt)).isInstanceOf(RuntimeException.class);
        assertPending(attempt);
    }

    @Test void successSerializationFailureRollsBackAttemptAndPayment() {
        PaymentAttempt attempt = pending();
        doThrow(mock(JacksonException.class)).when(mapper).writeValueAsString(any(PaymentSucceededPayload.class));
        assertThatThrownBy(() -> succeed(attempt)).isInstanceOf(IllegalStateException.class);
        assertPending(attempt);
    }

    @Test void successDedupConflictRollsBackFinancialTransition() {
        PaymentAttempt attempt = pending();
        Payment snapshot = attempt.getPayment();
        snapshot.setStatus(PaymentStatus.SUCCEEDED);
        snapshot.setSucceededAttemptId(attempt.getId());
        snapshot.setSucceededAt(SUCCESS_TIME);
        new TransactionTemplate(txManager).executeWithoutResult(s -> writer.append(factory.paymentSucceeded(snapshot)));
        assertThatThrownBy(() -> succeed(attempt)).isInstanceOf(IllegalStateException.class);
        assertThat(payments.findById(snapshot.getId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(attempts.findById(attempt.getId()).orElseThrow().getStatus()).isEqualTo(PaymentAttemptStatus.OPEN);
        assertThat(count("PaymentSucceeded")).isEqualTo(1);
    }

    @Test void refundSuccessReplayAndOrderingAreDurable() {
        Payment payment = claimedRefund();
        transactions.recordRefundReference(payment.getId(), "re_verified");
        transactions.markRefundSucceeded(payment.getId(), "re_verified");
        transactions.markRefundSucceeded(payment.getId(), "re_verified");
        Payment fresh = payments.findById(payment.getId()).orElseThrow();
        assertThat(fresh.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(fresh.getRefundStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(fresh.getProviderRefundId()).isEqualTo("re_verified");
        assertThat(transactions.claimRejectedBookingRefund(payment.getId())).isEmpty();
        assertThat(count("PaymentRefunded")).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT event_type FROM outbox_events ORDER BY outbox_sequence", String.class))
                .containsExactly("PaymentSucceeded", "PaymentRefunded");
        assertEvent(fresh, "PaymentRefunded", "refundedAt", fresh.getRefundedAt());
        assertThatThrownBy(() -> transactions.markRefundSucceeded(payment.getId(), "re_other"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test void concurrentRefundFinalizationProducesOneEvent() throws Exception {
        Payment payment = claimedRefund();
        assertThat(concurrently(() -> transactions.markRefundSucceeded(payment.getId(), "re_same").getRefundStatus(),
                () -> transactions.markRefundSucceeded(payment.getId(), "re_same").getRefundStatus()))
                .containsExactly(RefundStatus.SUCCEEDED, RefundStatus.SUCCEEDED);
        assertThat(count("PaymentRefunded")).isEqualTo(1);
    }

    @Test void onlyOneConcurrentRefundClaimWins() throws Exception {
        PaymentAttempt attempt = pending(); succeed(attempt);
        UUID id = attempt.getPayment().getId(); transactions.markBookingRejected(id, "expired");
        assertThat(concurrently(() -> claimRefund(id), () -> claimRefund(id))).containsExactlyInAnyOrder(true, false);
    }

    @Test void refundInsertionFailureRollsBackTerminalStateButRetainsProviderReference() {
        Payment payment = claimedRefund();
        transactions.recordRefundReference(payment.getId(), "re_retained");
        failInsert("PaymentRefunded");
        assertThatThrownBy(() -> transactions.markRefundSucceeded(payment.getId(), "re_retained"))
                .isInstanceOf(RuntimeException.class);
        assertRefundPending(payment.getId(), "re_retained");
    }

    @Test void refundSerializationFailureRollsBackTerminalState() {
        Payment payment = claimedRefund();
        doThrow(mock(JacksonException.class)).when(mapper).writeValueAsString(any(PaymentRefundedPayload.class));
        assertThatThrownBy(() -> transactions.markRefundSucceeded(payment.getId(), "re_verified"))
                .isInstanceOf(IllegalStateException.class);
        assertRefundPending(payment.getId(), null);
    }

    @Test void refundDedupConflictRollsBackTerminalState() {
        Payment payment = claimedRefund();
        payment.setRefundStatus(RefundStatus.SUCCEEDED); payment.setProviderRefundId("re_verified");
        payment.setRefundedAt(SUCCESS_TIME);
        new TransactionTemplate(txManager).executeWithoutResult(s -> writer.append(factory.paymentRefunded(payment)));
        assertThatThrownBy(() -> transactions.markRefundSucceeded(payment.getId(), "re_verified"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(payments.findById(payment.getId()).orElseThrow().getRefundStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(count("PaymentRefunded")).isEqualTo(1);
    }

    @Test void unresolvedRefundIsReadOnlyOnRetryAndReferenceIsRetained() {
        Payment payment = claimedRefund();
        transactions.recordRefundReference(payment.getId(), "re_pending");
        transactions.markRefundUnknown(payment.getId(), "pending");
        var retry = transactions.claimRejectedBookingRefund(payment.getId()).orElseThrow();
        assertThat(retry.mayCreateRefund()).isFalse();
        assertThat(retry.payment().getProviderRefundId()).isEqualTo("re_pending");
        transactions.markRefundSucceeded(payment.getId(), "re_pending");
        assertThat(count("PaymentRefunded")).isEqualTo(1);
    }

    @Test void writerRequiresTransactionAndValidJsonObject() {
        PaymentAttempt attempt = pending();
        Payment snapshot = attempt.getPayment(); snapshot.setStatus(PaymentStatus.SUCCEEDED);
        snapshot.setSucceededAttemptId(attempt.getId()); snapshot.setSucceededAt(SUCCESS_TIME);
        var request = factory.paymentSucceeded(snapshot);
        assertThatThrownBy(() -> writer.append(request))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        var invalid = new com.project.paymentservice.outbox.writer.OutboxAppendRequest(request.eventId(), request.eventType(),
                1, request.producer(), request.aggregateType(), request.aggregateId(), request.deduplicationKey(),
                request.topic(), request.messageKey(), "\"double-encoded\"", request.occurredAt());
        assertThatThrownBy(() -> new TransactionTemplate(txManager).execute(s -> writer.append(invalid)))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(count("PaymentSucceeded")).isZero();
    }

    @ParameterizedTest @ValueSource(strings = {"pending", "requires_action"})
    void unresolvedStripeRefundLaterSucceedsThroughReadWithoutAnotherCreation(String status) throws Exception {
        PaymentAttempt attempt = pending(); succeed(attempt);
        UUID id = attempt.getPayment().getId(); transactions.markBookingRejected(id, "expired");
        when(stripeRefunds.createRefund(any(), any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(payments.findById(id).orElseThrow().getRefundStatus()).isEqualTo(RefundStatus.PENDING);
            return providerRefund(attempt, status);
        });
        assertThatThrownBy(() -> refunds.refund(id)).isInstanceOf(GatewayAmbiguousException.class);
        Payment unresolved = payments.findById(id).orElseThrow();
        assertThat(unresolved.getRefundStatus()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(unresolved.getProviderRefundId()).isEqualTo("re_provider");
        assertThat(unresolved.getRefundedAt()).isNull(); assertThat(count("PaymentRefunded")).isZero();
        when(stripeRefunds.retrieveRefund("re_provider")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return providerRefund(attempt, "succeeded");
        });
        refunds.refund(id); refunds.refund(id);
        assertThat(payments.findById(id).orElseThrow().getRefundStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(count("PaymentRefunded")).isEqualTo(1);
        verify(stripeRefunds, times(1)).createRefund(any(), any());
        verify(stripeRefunds, times(1)).retrieveRefund("re_provider");
    }

    @Test void lostRefundResponseRecoversByCorrelatedReadWithoutBlindPost() throws Exception {
        PaymentAttempt attempt = pending(); succeed(attempt);
        UUID id = attempt.getPayment().getId(); transactions.markBookingRejected(id, "expired");
        when(stripeRefunds.createRefund(any(), any())).thenThrow(mock(ApiConnectionException.class));
        assertThatThrownBy(() -> refunds.refund(id)).isInstanceOf(GatewayAmbiguousException.class);
        assertThat(payments.findById(id).orElseThrow().getRefundStatus()).isEqualTo(RefundStatus.UNKNOWN);
        StripeCollection<Refund> found = new StripeCollection<>(); found.setHasMore(false);
        found.setData(List.of(providerRefund(attempt, "succeeded")));
        when(stripeRefunds.listRefunds(attempt.getProviderPaymentId())).thenReturn(found);
        refunds.refund(id);
        assertThat(count("PaymentRefunded")).isEqualTo(1);
        verify(stripeRefunds, times(1)).createRefund(any(), any());
    }

    @Test void missingProviderRefundAfterTimeoutStaysUnknownWithoutAnotherPost() throws Exception {
        PaymentAttempt attempt = pending(); succeed(attempt);
        UUID id = attempt.getPayment().getId(); transactions.markBookingRejected(id, "expired");
        when(stripeRefunds.createRefund(any(), any())).thenThrow(mock(ApiConnectionException.class));
        assertThatThrownBy(() -> refunds.refund(id)).isInstanceOf(GatewayAmbiguousException.class);
        StripeCollection<Refund> missing = new StripeCollection<>(); missing.setHasMore(false); missing.setData(List.of());
        when(stripeRefunds.listRefunds(attempt.getProviderPaymentId())).thenReturn(missing);
        assertThatThrownBy(() -> refunds.refund(id)).isInstanceOf(GatewayAmbiguousException.class);
        Payment fresh = payments.findById(id).orElseThrow();
        assertThat(fresh.getRefundStatus()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(fresh.getProviderRefundId()).isNull(); assertThat(fresh.getRefundedAt()).isNull();
        assertThat(count("PaymentRefunded")).isZero();
        verify(stripeRefunds, times(1)).createRefund(any(), any());
    }

    @ParameterizedTest @ValueSource(strings = {"failed", "canceled"})
    void definitiveStripeFailureRetainsReferenceWithoutRefundEvent(String status) throws Exception {
        PaymentAttempt attempt = pending(); succeed(attempt);
        UUID id = attempt.getPayment().getId(); transactions.markBookingRejected(id, "expired");
        when(stripeRefunds.createRefund(any(), any())).thenReturn(providerRefund(attempt, status));
        refunds.refund(id); refunds.refund(id);
        Payment fresh = payments.findById(id).orElseThrow();
        assertThat(fresh.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(fresh.getRefundStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(fresh.getProviderRefundId()).isEqualTo("re_provider");
        assertThat(fresh.getRefundedAt()).isNull(); assertThat(count("PaymentRefunded")).isZero();
        verify(stripeRefunds, times(1)).createRefund(any(), any());
    }

    @Test void stripeAckThenOutboxFailureRetainsReferenceAndRetryReadsExistingRefund() throws Exception {
        PaymentAttempt attempt = pending(); succeed(attempt);
        UUID id = attempt.getPayment().getId(); transactions.markBookingRejected(id, "expired");
        when(stripeRefunds.createRefund(any(), any())).thenReturn(providerRefund(attempt, "succeeded"));
        failInsert("PaymentRefunded");
        assertThatThrownBy(() -> refunds.refund(id)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertRefundPending(id, "re_provider");
        jdbc.execute("DROP TRIGGER fail_outbox ON outbox_events");
        jdbc.update("UPDATE payments SET updated_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - INTERVAL '6 minutes' WHERE id=?", id);
        when(stripeRefunds.retrieveRefund("re_provider")).thenReturn(providerRefund(attempt, "succeeded"));
        refunds.refund(id);
        assertThat(count("PaymentRefunded")).isEqualTo(1);
        verify(stripeRefunds, times(1)).createRefund(any(), any());
        verify(stripeRefunds).retrieveRefund("re_provider");
    }

    @Test void signedWebhookReplayKeepsOneEventAndSynchronousBookingRunsAfterCommit() throws Exception {
        PaymentAttempt attempt = pending(); UUID id = attempt.getPayment().getId();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(count("PaymentSucceeded")).isEqualTo(1); return null;
        }).when(bookingClient).confirmBooking(attempt.getPayment().getBookingId(), id);
        String first = webhookPayload(attempt, "evt_first");
        deliver(first); deliver(first); deliver(webhookPayload(attempt, "evt_second"));
        assertThat(count("PaymentSucceeded")).isEqualTo(1);
        assertThat(payments.findById(id).orElseThrow().getBookingConfirmationStatus()).isEqualTo(BookingConfirmationStatus.CONFIRMED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stripe_webhook_events WHERE processing_status='PROCESSED'", Integer.class)).isEqualTo(2);
    }

    @Test void signedWebhookOutboxFailureMarksInboxFailedAndRetryCommitsExactlyOneEvent() throws Exception {
        PaymentAttempt attempt = pending(); String payload = webhookPayload(attempt, "evt_retry");
        failInsert("PaymentSucceeded");
        assertThatThrownBy(() -> deliver(payload)).isInstanceOf(RuntimeException.class);
        assertPending(attempt); verifyNoInteractions(bookingClient);
        assertThat(jdbc.queryForObject("SELECT processing_status FROM stripe_webhook_events", String.class)).isEqualTo("FAILED");
        jdbc.execute("DROP TRIGGER fail_outbox ON outbox_events"); deliver(payload);
        assertThat(count("PaymentSucceeded")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT processing_status FROM stripe_webhook_events", String.class)).isEqualTo("PROCESSED");
    }

    @Test void refundOutboxFailureCannotBeAcknowledgedByEarlyWebhookReplay() throws Exception {
        PaymentAttempt attempt = pending(); UUID id = attempt.getPayment().getId();
        String payload = webhookPayload(attempt, "evt_refund_retry");
        doThrow(new BookingConfirmationRejectedException("expired", org.springframework.http.HttpStatus.CONFLICT))
                .when(bookingClient).confirmBooking(any(), any());
        when(stripeRefunds.createRefund(any(), any())).thenReturn(providerRefund(attempt, "succeeded"));
        failInsert("PaymentRefunded");
        assertThatThrownBy(() -> deliver(payload)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertRefundPending(id, "re_provider");
        assertThatThrownBy(() -> deliver(payload)).isInstanceOf(ConflictException.class);
        assertThat(jdbc.queryForObject("SELECT processing_status FROM stripe_webhook_events", String.class)).isEqualTo("FAILED");
        assertRefundPending(id, "re_provider");
        verify(stripeRefunds, never()).retrieveRefund(any());
        jdbc.execute("DROP TRIGGER fail_outbox ON outbox_events");
        jdbc.update("UPDATE payments SET updated_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC' - INTERVAL '6 minutes' WHERE id=?", id);
        when(stripeRefunds.retrieveRefund("re_provider")).thenReturn(providerRefund(attempt, "succeeded"));
        deliver(payload);
        assertThat(jdbc.queryForObject("SELECT processing_status FROM stripe_webhook_events", String.class)).isEqualTo("PROCESSED");
        assertThat(payments.findById(id).orElseThrow().getRefundStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(count("PaymentRefunded")).isEqualTo(1);
        verify(stripeRefunds, times(1)).createRefund(any(), any()); verify(stripeRefunds).retrieveRefund("re_provider");
    }

    @Test void ambiguousBookingResultDoesNotRefundOrUndoFinancialSuccess() throws Exception {
        PaymentAttempt attempt = pending();
        doThrow(new BookingIntegrationAmbiguousException("timeout")).when(bookingClient).confirmBooking(any(), any());
        assertThatThrownBy(() -> deliver(webhookPayload(attempt, "evt_ambiguous"))).isInstanceOf(BookingIntegrationAmbiguousException.class);
        Payment fresh = payments.findById(attempt.getPayment().getId()).orElseThrow();
        assertThat(fresh.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(fresh.getBookingConfirmationStatus()).isEqualTo(BookingConfirmationStatus.PENDING);
        assertThat(fresh.getRefundStatus()).isEqualTo(RefundStatus.NOT_STARTED);
        assertThat(count("PaymentSucceeded")).isEqualTo(1); assertThat(count("PaymentRefunded")).isZero();
        verifyNoInteractions(stripeRefunds);
    }

    @Test void invalidSignatureCannotWriteInboxOrFinancialFact() {
        PaymentAttempt attempt = pending();
        assertThatThrownBy(() -> webhooks.processWebhook(webhookPayload(attempt, "evt_invalid").getBytes(StandardCharsets.UTF_8), "invalid"))
                .isInstanceOf(com.project.paymentservice.webhook.stripe.InvalidStripeWebhookException.class);
        assertPending(attempt);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stripe_webhook_events", Integer.class)).isZero();
        verifyNoInteractions(bookingClient);
    }

    private Refund providerRefund(PaymentAttempt attempt, String status) {
        Refund refund = new Refund(); refund.setId("re_provider"); refund.setStatus(status);
        refund.setPaymentIntent(attempt.getProviderPaymentId());
        refund.setMetadata(Map.of("technical_refund_key", "booking-rejected-refund:" + attempt.getPayment().getId()));
        return refund;
    }
    private String webhookPayload(PaymentAttempt attempt, String eventId) {
        return """
                {"id":"%s","object":"event","type":"checkout.session.completed","api_version":"%s",
                 "created":1795169725,"data":{"object":{"id":"%s","object":"checkout.session",
                 "mode":"payment","payment_status":"paid","payment_intent":"%s","amount_total":24012,"currency":"usd",
                 "metadata":{"payment_id":"%s","attempt_id":"%s","booking_id":"%s"}}}}
                """.formatted(eventId, com.stripe.Stripe.API_VERSION, attempt.getProviderCheckoutId(), attempt.getProviderPaymentId(),
                attempt.getPayment().getId(), attempt.getId(), attempt.getPayment().getBookingId());
    }
    private void deliver(String payload) throws Exception {
        long timestamp = Instant.now().getEpochSecond(); Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_disposable_not_real".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8)));
        webhooks.processWebhook(payload.getBytes(StandardCharsets.UTF_8), "t=" + timestamp + ",v1=" + signature);
    }

    private PaymentAttempt pending() {
        Payment payment = payments.saveAndFlush(Payment.builder().bookingId(UUID.randomUUID()).userId(UUID.randomUUID())
                .amount(new BigDecimal("240.120")).currency("USD").status(PaymentStatus.PENDING)
                .bookingConfirmationStatus(BookingConfirmationStatus.NOT_STARTED).refundStatus(RefundStatus.NOT_STARTED).build());
        return attempt(payment);
    }
    private PaymentAttempt attempt(Payment payment) {
        return attempts.saveAndFlush(PaymentAttempt.builder().payment(payment).provider(PaymentProvider.STRIPE)
                .paymentMethod(PaymentMethodType.CARD).providerIdempotencyKey(UUID.randomUUID().toString())
                .providerCheckoutId("cs_" + UUID.randomUUID()).providerPaymentId("pi_" + UUID.randomUUID())
                .status(PaymentAttemptStatus.OPEN).build());
    }
    private com.project.paymentservice.service.model.PaymentSuccessResult succeed(PaymentAttempt attempt) {
        return transactions.markPaymentSucceededFromWebhook(attempt.getPayment().getId(), attempt.getId(),
                attempt.getPayment().getBookingId(), attempt.getProviderCheckoutId(), attempt.getProviderPaymentId(),
                24012, "USD", SUCCESS_TIME);
    }
    private Payment claimedRefund() {
        PaymentAttempt attempt = pending(); succeed(attempt);
        transactions.markBookingRejected(attempt.getPayment().getId(), "Booking expired");
        var claim = transactions.claimRejectedBookingRefund(attempt.getPayment().getId()).orElseThrow();
        assertThat(claim.mayCreateRefund()).isTrue(); return claim.payment();
    }
    private int count(String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE event_type=?", Integer.class, type);
    }
    private void assertPending(PaymentAttempt attempt) {
        Payment payment = payments.findById(attempt.getPayment().getId()).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(payment.getSucceededAttemptId()).isNull(); assertThat(payment.getSucceededAt()).isNull();
        assertThat(attempts.findById(attempt.getId()).orElseThrow().getStatus()).isEqualTo(PaymentAttemptStatus.OPEN);
        assertThat(count("PaymentSucceeded")).isZero();
    }
    private void assertRefundPending(UUID id, String refundId) {
        Payment payment = payments.findById(id).orElseThrow();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(payment.getRefundStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(payment.getRefundedAt()).isNull(); assertThat(payment.getProviderRefundId()).isEqualTo(refundId);
        assertThat(count("PaymentRefunded")).isZero(); assertThat(count("PaymentSucceeded")).isEqualTo(1);
    }
    private void assertEvent(Payment payment, String type, String field, LocalDateTime businessTime) {
        jdbc.query("SELECT * FROM outbox_events WHERE event_type=?", rs -> {
            var payload = mapper.readTree(rs.getString("payload"));
            assertThat(payload.isObject()).isTrue();
            assertThat(payload.get("paymentId").asText()).isEqualTo(payment.getId().toString());
            assertThat(payload.get("bookingId").asText()).isEqualTo(payment.getBookingId().toString());
            assertThat(payload.get("userId").asText()).isEqualTo(payment.getUserId().toString());
            assertThat(payload.get(field).asText()).endsWith("Z");
            Instant occurredAt = businessTime.toInstant(ZoneOffset.UTC);
            assertThat(Instant.parse(payload.get(field).asText())).isEqualTo(occurredAt);
            assertThat(rs.getObject("occurred_at", OffsetDateTime.class).toInstant()).isEqualTo(occurredAt);
            assertThat(rs.getString("topic")).isEqualTo("payment.events.v1");
            assertThat(rs.getString("message_key")).isEqualTo(payment.getId().toString());
            assertThat(rs.getString("producer")).isEqualTo("payment-service");
            assertThat(rs.getInt("schema_version")).isEqualTo(1);
            assertThat(rs.getObject("event_id", UUID.class)).isNotNull();
            assertThat(rs.getObject("aggregate_id", UUID.class)).isEqualTo(payment.getId());
            assertThat(rs.getString("deduplication_key")).isEqualTo(
                    (type.equals("PaymentSucceeded") ? "payment-succeeded:" : "payment-refunded:") + payment.getId());
            assertThat(rs.getString("aggregate_type")).isEqualTo("PAYMENT");
            assertThat(rs.getString("status")).isEqualTo("PENDING");
        }, type);
    }
    private void failInsert(String type) {
        jdbc.execute("CREATE OR REPLACE FUNCTION reject_payment_event() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.event_type='" + type + "' THEN RAISE EXCEPTION 'injected outbox failure'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER fail_outbox BEFORE INSERT ON outbox_events FOR EACH ROW EXECUTE FUNCTION reject_payment_event()");
    }
    private <T> List<T> concurrently(Supplier<T> first, Supplier<T> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try {
            var futures = List.of(pool.submit(() -> awaitStart(ready, start, first)),
                    pool.submit(() -> awaitStart(ready, start, second)));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue(); start.countDown();
            return List.of(futures.get(0).get(20, TimeUnit.SECONDS), futures.get(1).get(20, TimeUnit.SECONDS));
        } finally { start.countDown(); pool.shutdownNow(); }
    }
    private boolean claimRefund(UUID id) {
        try { return transactions.claimRejectedBookingRefund(id).isPresent(); }
        catch (ConflictException inProgress) { return false; }
    }
    private <T> T awaitStart(CountDownLatch ready, CountDownLatch start, Supplier<T> work) throws Exception {
        ready.countDown(); if (!start.await(10, TimeUnit.SECONDS)) throw new TimeoutException(); return work.get();
    }
}
