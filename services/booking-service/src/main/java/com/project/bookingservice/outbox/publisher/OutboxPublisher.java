package com.project.bookingservice.outbox.publisher;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * One manually invoked, bounded batch. The Store owns all SQL and short transactions;
 * this worker rejects ambient DB transactions and performs Kafka I/O on the calling thread.
 * No scheduler, consumer, Kafka transaction, or database callback runs here.
 *
 * <p>Database tokens fence outcomes, not Kafka requests already in flight. Retries reuse
 * durable event identity; at-least-once delivery permits delayed duplicates.
 */
@Slf4j
@Component
@EnableConfigurationProperties(OutboxPublisherProperties.class)
public class OutboxPublisher {

    private final JdbcOutboxPublisherStore store;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;
    private final OutboxPublisherProperties properties;
    private final LongSupplier nanoTime;
    private final long sendBudgetNanos;
    private final String instanceId = "booking-" + UUID.randomUUID();
    private final Object lifecycle = new Object();
    private Thread activeThread;
    private volatile boolean stopping;

    @Autowired
    public OutboxPublisher(JdbcOutboxPublisherStore store, KafkaTemplate<String, String> kafka,
                           ObjectMapper mapper, OutboxPublisherProperties properties) {
        this(store, kafka, mapper, properties, System::nanoTime);
    }

    // Technical monotonic timer is injectable for deterministic lease-budget unit tests.
    OutboxPublisher(JdbcOutboxPublisherStore store, KafkaTemplate<String, String> kafka,
                    ObjectMapper mapper, OutboxPublisherProperties properties, LongSupplier nanoTime) {
        this.store = store;
        this.kafka = kafka;
        this.mapper = mapper;
        this.properties = properties;
        this.nanoTime = nanoTime;
        var factory = kafka.getProducerFactory();
        ProducerConfig config = new ProducerConfig(factory.getConfigurationProperties());
        if (factory.transactionCapable()
                || config.getString(ProducerConfig.TRANSACTIONAL_ID_CONFIG) != null
                || !config.getBoolean(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)
                || !("all".equals(config.getString(ProducerConfig.ACKS_CONFIG))
                     || "-1".equals(config.getString(ProducerConfig.ACKS_CONFIG)))
                || config.getInt(ProducerConfig.RETRIES_CONFIG) < 1
                || config.getInt(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION) > 5
                || config.getClass(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG) != StringSerializer.class
                || config.getClass(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG) != StringSerializer.class) {
            throw new IllegalArgumentException("Publisher requires nontransactional, idempotent Kafka with acks=all and String serializers");
        }
        long maxBlock = config.getLong(ProducerConfig.MAX_BLOCK_MS_CONFIG);
        properties.validateProducerTimeouts(maxBlock, config.getInt(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG),
                config.getInt(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG), config.getLong(ProducerConfig.LINGER_MS_CONFIG));
        sendBudgetNanos = properties.attemptBudget(maxBlock).plus(properties.leaseMargin()).toNanos();
    }

    public void publishBatch() {
        requireNoDatabaseTransaction();
        Thread current = Thread.currentThread();
        synchronized (lifecycle) {
            if (shouldStop() || activeThread != null) return;
            activeThread = current;
        }
        try {
            if (shouldStop()) return;
            store.recoverExpired(properties.batchSize());
            if (shouldStop()) return;
            // Start before claim: its transaction/commit time consumes the lease budget too.
            long started = nanoTime.getAsLong();
            var claims = store.claim(properties.batchSize(), properties.lease(), instanceId);
            for (ClaimedOutboxEvent claim : claims) {
                if (shouldStop() || !hasSendBudget(started)) return;
                if (!publishOne(claim, started)) return;
            }
        } finally {
            synchronized (lifecycle) {
                activeThread = null;
            }
        }
    }

    private boolean publishOne(ClaimedOutboxEvent claim, long started) {
        String envelope;
        try {
            envelope = envelope(claim);
        } catch (JacksonException | IllegalArgumentException failure) {
            log.warn("Cannot serialize persisted outbox envelope. eventId={} sequence={} errorType={}",
                    claim.event().eventId(), claim.sequence(), failure.getClass().getSimpleName());
            recordRetry(claim, "ENVELOPE_SERIALIZATION_FAILED");
            return !shouldStop();
        }
        if (shouldStop() || !hasSendBudget(started)) return false;
        requireNoDatabaseTransaction();
        try {
            SendResult<String, String> ack = kafka.send(claim.event().topic(), claim.event().messageKey(), envelope)
                    .get(properties.ackTimeout().toMillis(), TimeUnit.MILLISECONDS);
            if (ack == null || ack.getRecordMetadata() == null || !ack.getRecordMetadata().hasOffset()) {
                throw new IllegalStateException("Kafka did not return acknowledged record metadata");
            }
        } catch (InterruptedException | InterruptException interrupted) {
            Thread.currentThread().interrupt();
            return false; // No database call on the interrupted path; lease recovery handles remaining rows.
        } catch (TimeoutException timeout) {
            // A local timeout is ambiguous, and cancelling the future would not unsend a record.
            recordRetry(claim, "KAFKA_ACK_TIMEOUT");
            return !shouldStop();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof InterruptedException || failure.getCause() instanceof InterruptException) {
                Thread.currentThread().interrupt();
                return false;
            }
            recordRetry(claim, "KAFKA_SEND_FAILED");
            return !shouldStop();
        } catch (RuntimeException failure) {
            recordRetry(claim, "KAFKA_SEND_FAILED");
            return !shouldStop();
        }

        if (shouldStop()) return false;
        // Intentionally outside the send failure handler. A failed/ambiguous DB commit after
        // ACK must never be mistaken for a broker failure or trigger an immediate resend.
        try {
            if (!store.markPublished(claim.sequence(), claim.lockToken())) {
                log.info("Ignoring ACK for revoked/completed outbox claim. eventId={} sequence={}",
                        claim.event().eventId(), claim.sequence());
            }
        } catch (RuntimeException failure) {
            log.error("Kafka ACK received but DB outcome unrecorded/unknown; leaving recovery to Store. eventId={} sequence={} errorType={}",
                    claim.event().eventId(), claim.sequence(), failure.getClass().getSimpleName());
        }
        return !shouldStop();
    }

    private String envelope(ClaimedOutboxEvent claim) {
        var event = claim.event();
        JsonNode payload = mapper.readTree(event.payloadJson());
        if (payload == null || !payload.isObject()) {
            throw new IllegalArgumentException("Persisted outbox payload must be an object");
        }
        var envelope = mapper.createObjectNode();
        envelope.put("eventId", event.eventId().toString());
        envelope.put("eventType", event.eventType());
        envelope.put("schemaVersion", event.schemaVersion());
        envelope.put("producer", event.producer());
        envelope.put("aggregateType", event.aggregateType());
        envelope.put("aggregateId", event.aggregateId().toString());
        envelope.put("occurredAt", DateTimeFormatter.ISO_INSTANT.format(event.occurredAt()));
        envelope.set("payload", payload);
        return mapper.writeValueAsString(envelope);
    }

    private void recordRetry(ClaimedOutboxEvent claim, String errorCode) {
        if (shouldStop()) return;
        try {
            if (!store.retry(claim.sequence(), claim.lockToken(), retryDelay(claim.attemptCount()), errorCode)) {
                log.info("Ignoring failure for revoked/completed outbox claim. eventId={} sequence={}",
                        claim.event().eventId(), claim.sequence());
            }
        } catch (RuntimeException failure) {
            log.error("Could not record outbox retry; leaving recovery to Store. eventId={} sequence={} errorCode={} errorType={}",
                    claim.event().eventId(), claim.sequence(), errorCode, failure.getClass().getSimpleName());
        }
    }

    private Duration retryDelay(int attemptCount) {
        long base = properties.retryBase().toMillis();
        long cap = properties.retryMax().toMillis();
        long delay = base;
        for (int attempt = 1; attempt < attemptCount && delay < cap; attempt++) {
            delay = delay > cap / 2 ? cap : delay * 2;
        }
        long jittered = (long) Math.min(cap, delay * ThreadLocalRandom.current().nextDouble(0.8, 1.2));
        return Duration.ofMillis(Math.max(base, jittered));
    }

    private boolean hasSendBudget(long started) {
        return nanoTime.getAsLong() - started < properties.lease().toNanos() - sendBudgetNanos;
    }

    private boolean shouldStop() {
        return stopping || Thread.currentThread().isInterrupted();
    }

    private static void requireNoDatabaseTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox Publisher must run outside a database transaction");
        }
    }

    @PreDestroy
    public void stop() {
        // Synchronize with the owner's finally block so shutdown cannot interrupt a thread
        // that has already returned this batch and been reused for unrelated work.
        synchronized (lifecycle) {
            stopping = true;
            if (activeThread != null) activeThread.interrupt();
        }
        // Spring owns KafkaTemplate and its producer lifecycle; do not close it here.
    }
}
