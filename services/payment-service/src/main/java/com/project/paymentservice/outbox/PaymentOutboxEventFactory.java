package com.project.paymentservice.outbox;

import com.project.paymentservice.entity.Payment;
import com.project.paymentservice.enums.PaymentStatus;
import com.project.paymentservice.enums.RefundStatus;
import com.project.paymentservice.outbox.event.PaymentRefundedPayload;
import com.project.paymentservice.outbox.event.PaymentSucceededPayload;
import com.project.paymentservice.outbox.writer.OutboxAppendRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

/** Builds financial facts from flushed, refreshed snapshots; never reads the clock. */
@Component
public class PaymentOutboxEventFactory {
    private final ObjectMapper mapper;
    private final String producer;

    public PaymentOutboxEventFactory(ObjectMapper mapper, @Value("${spring.application.name}") String producer) {
        this.mapper = mapper;
        this.producer = producer;
    }

    public OutboxAppendRequest paymentSucceeded(Payment payment) {
        requireSucceeded(payment);
        Instant occurredAt = Objects.requireNonNull(payment.getSucceededAt()).toInstant(ZoneOffset.UTC);
        return request(payment, "PaymentSucceeded", "payment-succeeded:", occurredAt,
                new PaymentSucceededPayload(payment.getId(), payment.getBookingId(), payment.getUserId(),
                        Objects.requireNonNull(payment.getAmount()).toPlainString(),
                        Objects.requireNonNull(payment.getCurrency()), occurredAt));
    }

    public OutboxAppendRequest paymentRefunded(Payment payment) {
        requireSucceeded(payment);
        if (payment.getRefundStatus() != RefundStatus.SUCCEEDED) {
            throw new IllegalStateException("Refund must be verified SUCCEEDED");
        }
        Instant occurredAt = Objects.requireNonNull(payment.getRefundedAt()).toInstant(ZoneOffset.UTC);
        return request(payment, "PaymentRefunded", "payment-refunded:", occurredAt,
                new PaymentRefundedPayload(payment.getId(), payment.getBookingId(), payment.getUserId(),
                        Objects.requireNonNull(payment.getProviderRefundId()), occurredAt));
    }

    private void requireSucceeded(Payment payment) {
        Objects.requireNonNull(payment.getId());
        Objects.requireNonNull(payment.getBookingId());
        Objects.requireNonNull(payment.getUserId());
        Objects.requireNonNull(payment.getSucceededAttemptId());
        if (payment.getStatus() != PaymentStatus.SUCCEEDED) {
            throw new IllegalStateException("Payment must be financially SUCCEEDED");
        }
    }

    private OutboxAppendRequest request(Payment payment, String type, String dedupPrefix,
                                        Instant occurredAt, Object payload) {
        final String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Cannot serialize " + type, ex);
        }
        return new OutboxAppendRequest(UUID.randomUUID(), type, 1, producer, "PAYMENT", payment.getId(),
                dedupPrefix + payment.getId(), "payment.events.v1", payment.getId().toString(), json, occurredAt);
    }
}
