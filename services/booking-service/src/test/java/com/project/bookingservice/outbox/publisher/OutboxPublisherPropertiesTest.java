package com.project.bookingservice.outbox.publisher;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboxPublisherPropertiesTest {

    @Test
    void defaultBudgetCoversClaimEntireSequentialBatchAndMargin() {
        properties(5, Duration.ofSeconds(300), Duration.ofSeconds(35))
                .validateProducerTimeouts(5000, 30000, 10000, 5);
    }

    @Test
    void leaseMustStrictlyExceedCalculatedWholeBatchBudget() {
        // 5s claim + 5 * (5s max.block + 35s ACK wait + 5s result DB) + 30s margin = 260s.
        assertThatThrownBy(() -> properties(5, Duration.ofSeconds(260), Duration.ofSeconds(35))
                .validateProducerTimeouts(5000, 30000, 10000, 5))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("entire sequential batch");
        properties(5, Duration.ofMillis(260001), Duration.ofSeconds(35))
                .validateProducerTimeouts(5000, 30000, 10000, 5);
    }

    @Test
    void increasedBatchOrProducerBlockingBudgetRequiresLongerLease() {
        assertThatThrownBy(() -> properties(10, Duration.ofSeconds(300), Duration.ofSeconds(35))
                .validateProducerTimeouts(5000, 30000, 10000, 5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(5, Duration.ofSeconds(300), Duration.ofSeconds(35))
                .validateProducerTimeouts(60000, 30000, 10000, 5)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ackWaitMustExceedDeliveryDeadlineAndDeliveryMustCoverRequestAndLinger() {
        assertThatThrownBy(() -> properties(5, Duration.ofSeconds(300), Duration.ofSeconds(30))
                .validateProducerTimeouts(5000, 30000, 10000, 5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(5, Duration.ofSeconds(300), Duration.ofSeconds(35))
                .validateProducerTimeouts(5000, 10000, 10000, 5)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void invalidBatchFailsBeforeAnyClaim(int batch) {
        assertThatThrownBy(() -> properties(batch, Duration.ofSeconds(300), Duration.ofSeconds(35)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidDurationsOrBackoffBoundsAreRejected() {
        assertThatThrownBy(() -> properties(5, Duration.ZERO, Duration.ofSeconds(35)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(5, Duration.ofSeconds(300), Duration.ofNanos(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OutboxPublisherProperties(5, Duration.ofSeconds(300), Duration.ofSeconds(35),
                Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private OutboxPublisherProperties properties(int batch, Duration lease, Duration ack) {
        return new OutboxPublisherProperties(batch, lease, ack, Duration.ofSeconds(30),
                Duration.ofSeconds(1), Duration.ofSeconds(60));
    }
}
