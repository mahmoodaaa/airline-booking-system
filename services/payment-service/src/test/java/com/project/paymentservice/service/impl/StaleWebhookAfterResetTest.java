package com.project.paymentservice.service.impl;

import com.project.common.exception.RecordNotFoundException;
import com.project.paymentservice.repository.PaymentRepository;
import com.project.paymentservice.repository.PaymentAttemptRepository;
import com.project.paymentservice.repository.PaymentIdempotencyRecordRepository;
import com.project.paymentservice.gateway.stripe.StripeAmountConverter;
import com.project.paymentservice.outbox.PaymentOutboxEventFactory;
import com.project.paymentservice.outbox.writer.OutboxWriter;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Existing financial invariants when an old signed event refers to discarded local test records. */
@ExtendWith(MockitoExtension.class)
class StaleWebhookAfterResetTest {
    @Mock PaymentRepository payments;
    @Mock PaymentAttemptRepository attempts;
    @Mock PaymentIdempotencyRecordRepository idempotency;
    @Mock StripeAmountConverter amounts;
    @Mock PaymentOutboxEventFactory events;
    @Mock OutboxWriter outbox;
    @Mock EntityManager entityManager;
    @InjectMocks PaymentTransactionServiceImpl service;

    @Test void oldCompletionCannotRecreateMissingPaymentOrPublishSuccess() {
        UUID payment = UUID.randomUUID();
        when(payments.findByIdForUpdate(payment)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.markPaymentSucceededFromWebhook(payment, UUID.randomUUID(), UUID.randomUUID(),
                "cs_test_retired", "pi_retired", 15000L, "usd", LocalDateTime.now(ZoneOffset.UTC)))
                .isInstanceOf(RecordNotFoundException.class);
        verify(payments).findByIdForUpdate(payment);
        verifyNoMoreInteractions(payments);
        verifyNoInteractions(attempts, idempotency, amounts, events, outbox, entityManager);
    }

    @Test void oldExpiryCannotCreateAnAttemptOrAlterANewPayment() {
        UUID attempt = UUID.randomUUID();
        when(attempts.findById(attempt)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.markAttemptExpiredFromWebhook(attempt, "cs_test_retired", LocalDateTime.now(ZoneOffset.UTC)))
                .isInstanceOf(RecordNotFoundException.class);
        verify(attempts).findById(attempt);
        verifyNoMoreInteractions(attempts);
        verifyNoInteractions(payments, idempotency, amounts, events, outbox, entityManager);
    }
}
