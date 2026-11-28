package com.project.paymentservice.outbox.publisher;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** Immutable bounds for a manually invoked batch; no scheduling is configured here. */
@ConfigurationProperties("payment.outbox.publisher")
public record OutboxPublisherProperties(
        @DefaultValue("5") int batchSize,
        @DefaultValue("300s") Duration lease,
        @DefaultValue("35s") Duration ackTimeout,
        @DefaultValue("30s") Duration leaseMargin,
        @DefaultValue("1s") Duration retryBase,
        @DefaultValue("60s") Duration retryMax
) {
    // Matches the existing Store's transaction timeout; allow this for claim and each result write.
    private static final Duration STORE_BUDGET = Duration.ofSeconds(5);

    public OutboxPublisherProperties {
        if (batchSize < 1 || batchSize > 100) {
            throw new IllegalArgumentException("publisher batchSize must be between 1 and 100");
        }
        positiveMillis(lease, "lease");
        positiveMillis(ackTimeout, "ackTimeout");
        positiveMillis(leaseMargin, "leaseMargin");
        positiveMillis(retryBase, "retryBase");
        positiveMillis(retryMax, "retryMax");
        if (retryBase.compareTo(retryMax) > 0) {
            throw new IllegalArgumentException("retryBase must not exceed retryMax");
        }
    }

    /** Validate against the actual ProducerFactory settings, including environment overrides. */
    void validateProducerTimeouts(long maxBlockMillis, int deliveryMillis, int requestMillis, long lingerMillis) {
        if (maxBlockMillis < 0 || deliveryMillis < 1 || requestMillis < 1 || lingerMillis < 0
                || deliveryMillis < Math.addExact((long) requestMillis, lingerMillis)) {
            throw new IllegalArgumentException("Kafka delivery timeout must cover request timeout + linger");
        }
        if (ackTimeout.toMillis() <= deliveryMillis) {
            throw new IllegalArgumentException("ackTimeout must exceed Kafka delivery.timeout.ms");
        }
        Duration required = STORE_BUDGET.plus(attemptBudget(maxBlockMillis).multipliedBy(batchSize))
                .plus(leaseMargin);
        if (lease.compareTo(required) <= 0) {
            throw new IllegalArgumentException("lease must exceed the entire sequential batch budget plus margin");
        }
        // The worker measures elapsed technical time with System.nanoTime, not an event clock.
        lease.toNanos();
    }

    Duration attemptBudget(long maxBlockMillis) {
        return Duration.ofMillis(maxBlockMillis).plus(ackTimeout).plus(STORE_BUDGET);
    }

    private static void positiveMillis(Duration value, String name) {
        if (value == null || value.isNegative() || value.toMillis() < 1
                || !value.equals(Duration.ofMillis(value.toMillis()))) {
            throw new IllegalArgumentException(name + " must be a positive whole-millisecond duration");
        }
    }
}
