package com.project.paymentservice.outbox.publisher;

import com.project.paymentservice.outbox.writer.OutboxAppendRequest;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Unit boundaries: controlled Kafka futures and Store outcomes, real JSON and producer validation. */
@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {

    @Mock JdbcOutboxPublisherStore store;
    @Mock KafkaTemplate<String, String> kafka;
    @Mock ProducerFactory<String, String> factory;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong nanos = new AtomicLong();
    private final AtomicLong sequences = new AtomicLong();
    private Map<String, Object> producerConfig;
    private OutboxPublisherProperties properties;
    private OutboxPublisher publisher;

    @BeforeEach
    void setUp() {
        producerConfig = new HashMap<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:1",
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 1L,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 1,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1,
                ProducerConfig.LINGER_MS_CONFIG, 0L));
        when(kafka.getProducerFactory()).thenReturn(factory);
        when(factory.getConfigurationProperties()).thenReturn(producerConfig);
        properties = new OutboxPublisherProperties(5, Duration.ofMinutes(5), Duration.ofMillis(10),
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(60));
        publisher = new OutboxPublisher(store, kafka, mapper, properties, nanos::get);
    }

    @AfterEach
    void clearThreadState() {
        Thread.interrupted();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PaymentSucceeded", "PaymentRefunded"})
    void acknowledgedEvent_usesPersistedContractAndFencedCompletion(String eventType) {
        ClaimedOutboxEvent claim = claim(eventType, 1);
        batch(claim);
        when(kafka.send(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            verify(store, never()).markPublished(anyLong(), any());
            return CompletableFuture.completedFuture(ack(claim));
        });
        when(store.markPublished(claim.sequence(), claim.lockToken())).thenReturn(true);

        publisher.publishBatch();

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        var order = inOrder(store, kafka);
        order.verify(store).recoverExpired(properties.batchSize());
        order.verify(store).claim(eq(properties.batchSize()), eq(properties.lease()), anyString());
        order.verify(kafka).send(eq(claim.event().topic()), eq(claim.event().messageKey()), json.capture());
        order.verify(store).markPublished(claim.sequence(), claim.lockToken());
        var envelope = mapper.readTree(json.getValue());
        assertThat(envelope.size()).isEqualTo(8);
        assertThat(envelope.get("eventId").asText()).isEqualTo(claim.event().eventId().toString());
        assertThat(envelope.get("eventType").asText()).isEqualTo(eventType);
        assertThat(envelope.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(envelope.get("producer").asText()).isEqualTo("persisted-payment-producer");
        assertThat(envelope.get("aggregateType").asText()).isEqualTo("PAYMENT");
        assertThat(envelope.get("aggregateId").asText()).isEqualTo(claim.event().aggregateId().toString());
        assertThat(envelope.get("occurredAt").asText()).isEqualTo("2026-10-10T10:15:30.123456Z");
        assertThat(envelope.get("payload").isObject()).isTrue();
        assertThat(envelope.get("payload")).isEqualTo(mapper.readTree(claim.event().payloadJson()));
        verify(store, never()).retry(anyLong(), any(), any(), anyString());
    }

    @Test
    void databaseCannotBeMarkedBeforeFutureConfirmsAck() {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim);
        CompletableFuture<SendResult<String, String>> future = new CompletableFuture<>() {
            @Override
            public SendResult<String, String> get(long timeout, TimeUnit unit) {
                assertThat(timeout).isEqualTo(properties.ackTimeout().toMillis());
                assertThat(unit).isEqualTo(TimeUnit.MILLISECONDS);
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                verify(store, never()).markPublished(anyLong(), any());
                complete(ack(claim));
                return join();
            }
        };
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(future);
        when(store.markPublished(claim.sequence(), claim.lockToken())).thenReturn(true);
        publisher.publishBatch();
        verify(store).markPublished(claim.sequence(), claim.lockToken());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void synchronousOrAsynchronousBrokerFailure_isDurablyRetried(boolean synchronous) {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 2);
        batch(claim);
        if (synchronous) {
            when(kafka.send(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("broker unavailable"));
        } else {
            when(kafka.send(anyString(), anyString(), anyString()))
                    .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")));
        }
        when(store.retry(eq(claim.sequence()), eq(claim.lockToken()), any(), eq("KAFKA_SEND_FAILED"))).thenReturn(true);
        publisher.publishBatch();
        ArgumentCaptor<Duration> delay = ArgumentCaptor.forClass(Duration.class);
        verify(store).retry(eq(claim.sequence()), eq(claim.lockToken()), delay.capture(), eq("KAFKA_SEND_FAILED"));
        assertThat(delay.getValue().toMillis()).isBetween(1600L, 2400L);
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        verify(store, never()).markPublished(anyLong(), any());
    }

    @Test
    void timeoutIsAmbiguous_lateAckDoesNotOverwriteRetryOrTriggerAnotherSend() {
        ClaimedOutboxEvent claim = claim("PaymentSucceeded", 1);
        batch(claim);
        CompletableFuture<SendResult<String, String>> future = new CompletableFuture<>();
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(future);
        when(store.retry(eq(claim.sequence()), eq(claim.lockToken()), any(), eq("KAFKA_ACK_TIMEOUT"))).thenReturn(true);
        publisher.publishBatch();
        verify(store).retry(eq(claim.sequence()), eq(claim.lockToken()), any(), eq("KAFKA_ACK_TIMEOUT"));
        assertThat(future.isCancelled()).isFalse();
        future.complete(ack(claim));
        verify(store, never()).markPublished(anyLong(), any());
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void serializationFailure_retriesWithoutSending() {
        ObjectMapper failingMapper = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws JacksonException {
                throw new JacksonException("forced envelope serialization failure") {};
            }
        };
        publisher = new OutboxPublisher(store, kafka, failingMapper, properties, nanos::get);
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim);
        when(store.retry(eq(claim.sequence()), eq(claim.lockToken()), any(), eq("ENVELOPE_SERIALIZATION_FAILED")))
                .thenReturn(true);
        publisher.publishBatch();
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        verify(store).retry(eq(claim.sequence()), eq(claim.lockToken()), any(), eq("ENVELOPE_SERIALIZATION_FAILED"));
        verify(store, never()).markPublished(anyLong(), any());
    }

    @Test
    void unexpectedEnvelopeBug_isNotMisclassifiedAsSerializationOrBrokerFailure() {
        ObjectMapper brokenMapper = new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) {
                throw new IllegalStateException("unexpected mapper bug");
            }
        };
        publisher = new OutboxPublisher(store, kafka, brokenMapper, properties, nanos::get);
        batch(claim("PaymentRefunded", 1));
        assertThatThrownBy(publisher::publishBatch).isInstanceOf(IllegalStateException.class)
                .hasMessage("unexpected mapper bug");
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        verify(store, never()).retry(anyLong(), any(), any(), anyString());
        verify(store, never()).markPublished(anyLong(), any());
    }

    @Test
    void databaseFailureAfterAck_doesNotBecomeSendFailureOrImmediateResend() {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim);
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(ack(claim)));
        when(store.markPublished(claim.sequence(), claim.lockToken()))
                .thenThrow(new DataAccessResourceFailureException("commit outcome unknown"));
        publisher.publishBatch();
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        verify(store, never()).retry(anyLong(), any(), any(), anyString());
        verify(store, times(1)).claim(anyInt(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void revokedOwnership_doesNotForceAnUpdateOrResend(boolean acknowledged) {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim);
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(acknowledged
                ? CompletableFuture.completedFuture(ack(claim))
                : CompletableFuture.failedFuture(new IllegalStateException("failure")));
        // Default false from the Store represents a revoked token.
        publisher.publishBatch();
        if (acknowledged) {
            verify(store).markPublished(claim.sequence(), claim.lockToken());
            verify(store, never()).retry(anyLong(), any(), any(), anyString());
        } else {
            verify(store).retry(eq(claim.sequence()), eq(claim.lockToken()), any(), eq("KAFKA_SEND_FAILED"));
            verify(store, never()).markPublished(anyLong(), any());
        }
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void nextDurableClaim_reusesOriginalEnvelopeTopicAndKeyWithNewToken() {
        ClaimedOutboxEvent original = claim("PaymentSucceeded", 1);
        ClaimedOutboxEvent retry = new ClaimedOutboxEvent(original.sequence(), original.event(), 2,
                "next-owner", UUID.randomUUID(), original.lockedUntil());
        when(store.claim(anyInt(), any(), anyString())).thenReturn(List.of(original), List.of(retry));
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(
                CompletableFuture.failedFuture(new IllegalStateException("first send failed")),
                CompletableFuture.completedFuture(ack(retry)));
        when(store.retry(eq(original.sequence()), eq(original.lockToken()), any(), anyString())).thenReturn(true);
        when(store.markPublished(retry.sequence(), retry.lockToken())).thenReturn(true);
        publisher.publishBatch();
        publisher.publishBatch(); // Store models a later eligible claim, not an in-memory resend loop.
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(kafka, times(2)).send(eq(original.event().topic()), eq(original.event().messageKey()), json.capture());
        assertThat(json.getAllValues().get(1)).isEqualTo(json.getAllValues().get(0));
        verify(store).markPublished(retry.sequence(), retry.lockToken());
    }

    @Test
    void failedRetryWrite_leavesLeaseRecoveryWithoutAnotherSend() {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim);
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")));
        when(store.retry(eq(claim.sequence()), eq(claim.lockToken()), any(), anyString()))
                .thenThrow(new DataAccessResourceFailureException("database unavailable"));
        publisher.publishBatch();
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        verify(store, never()).markPublished(anyLong(), any());
    }

    @Test
    void failedOrAmbiguousClaimCommit_doesNotSendAnything() {
        when(store.claim(anyInt(), any(), anyString()))
                .thenThrow(new DataAccessResourceFailureException("claim commit outcome unknown"));
        assertThatThrownBy(publisher::publishBatch).isInstanceOf(DataAccessResourceFailureException.class);
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        verify(store, never()).retry(anyLong(), any(), any(), anyString());
    }

    @Test
    void missingAcknowledgedMetadata_cannotMarkPublished() {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim);
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        publisher.publishBatch();
        verify(store, never()).markPublished(anyLong(), any());
        verify(store).retry(eq(claim.sequence()), eq(claim.lockToken()), any(), eq("KAFKA_SEND_FAILED"));
    }

    @Test
    void existingDatabaseTransaction_isRejectedBeforeClaimOrNetwork() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThatThrownBy(publisher::publishBatch).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("outside a database transaction");
        verifyNoInteractions(store);
        verify(kafka, never()).send(anyString(), anyString(), anyString());
    }

    @Test
    void transactionUnexpectedlyLeftActiveAfterClaim_blocksNetwork() {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        when(store.claim(anyInt(), any(), anyString())).thenAnswer(invocation -> {
            TransactionSynchronizationManager.setActualTransactionActive(true);
            return List.of(claim);
        });
        assertThatThrownBy(publisher::publishBatch).isInstanceOf(IllegalStateException.class);
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        verify(store, never()).retry(anyLong(), any(), any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedWaitOrSynchronousKafkaInterruption_stopsBatchAndPreservesFlag(boolean synchronous) {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim, claim("PaymentRefunded", 1));
        if (synchronous) {
            when(kafka.send(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
                throw new InterruptException(new InterruptedException());
            });
        } else {
            CompletableFuture<SendResult<String, String>> interrupted = new CompletableFuture<>() {
                @Override
                public SendResult<String, String> get(long timeout, TimeUnit unit) throws InterruptedException {
                    throw new InterruptedException();
                }
            };
            when(kafka.send(anyString(), anyString(), anyString())).thenReturn(interrupted);
        }
        publisher.publishBatch();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        verify(store, never()).markPublished(anyLong(), any());
        verify(store, never()).retry(anyLong(), any(), any(), anyString());
    }

    @Test
    void shutdownInterruptsWaitingWorker_andLeavesUnsentClaimsForRecovery() throws Exception {
        publisher = new OutboxPublisher(store, kafka, mapper,
                new OutboxPublisherProperties(5, Duration.ofMinutes(5), Duration.ofSeconds(1),
                        Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(60)), nanos::get);
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim, claim("PaymentRefunded", 1));
        CountDownLatch waiting = new CountDownLatch(1);
        CompletableFuture<SendResult<String, String>> pending = new CompletableFuture<>() {
            @Override
            public SendResult<String, String> get(long timeout, TimeUnit unit)
                    throws InterruptedException, ExecutionException, java.util.concurrent.TimeoutException {
                waiting.countDown();
                return super.get(timeout, unit);
            }
        };
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(pending);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var finished = executor.submit(() -> { publisher.publishBatch(); return Thread.currentThread().isInterrupted(); });
            assertThat(waiting.await(3, TimeUnit.SECONDS)).isTrue();
            publisher.stop();
            assertThat(finished.get(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        verify(store, never()).markPublished(anyLong(), any());
        verify(store, never()).retry(anyLong(), any(), any(), anyString());
        assertThat(pending.isCancelled()).isFalse();
    }

    @Test
    void stoppedOrAlreadyInterruptedWorker_doesNotClaim() {
        publisher.stop();
        publisher.publishBatch();
        verifyNoInteractions(store);
        publisher = new OutboxPublisher(store, kafka, mapper, properties, nanos::get);
        Thread.currentThread().interrupt();
        publisher.publishBatch();
        verifyNoInteractions(store);
    }

    @Test
    void shutdownAfterBatchReturns_doesNotInterruptItsFormerCaller() {
        when(store.claim(anyInt(), any(), anyString())).thenReturn(List.of());
        publisher.publishBatch();
        publisher.stop();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void exhaustedLeaseBudget_stopsBeforeSendingRemainder() {
        ClaimedOutboxEvent first = claim("PaymentSucceeded", 1);
        batch(first, claim("PaymentRefunded", 1));
        when(kafka.send(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
            nanos.set(properties.lease().toNanos());
            return CompletableFuture.completedFuture(ack(first));
        });
        when(store.markPublished(first.sequence(), first.lockToken())).thenReturn(true);
        publisher.publishBatch();
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        verify(store, times(1)).markPublished(anyLong(), any());
    }

    @Test
    void slowClaimConsumesLeaseBudget_beforeAnyNetworkCall() {
        when(store.claim(anyInt(), any(), anyString())).thenAnswer(invocation -> {
            nanos.set(properties.lease().toNanos());
            return List.of(claim("PaymentRefunded", 1));
        });
        publisher.publishBatch();
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        verify(store, never()).markPublished(anyLong(), any());
    }

    @Test
    void overlappingInvocation_doesNotClaimAnotherBatch() {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", 1);
        batch(claim);
        when(kafka.send(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
            publisher.publishBatch();
            return CompletableFuture.completedFuture(ack(claim));
        });
        publisher.publishBatch();
        verify(store, times(1)).claim(anyInt(), any(), anyString());
        verify(kafka, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void backoffIsCappedEvenForVeryLargeAttemptCount() {
        ClaimedOutboxEvent claim = claim("PaymentRefunded", Integer.MAX_VALUE);
        batch(claim);
        when(kafka.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("failed")));
        ArgumentCaptor<Duration> delay = ArgumentCaptor.forClass(Duration.class);
        publisher.publishBatch();
        verify(store).retry(eq(claim.sequence()), eq(claim.lockToken()), delay.capture(), eq("KAFKA_SEND_FAILED"));
        assertThat(delay.getValue().toMillis()).isBetween(48000L, 60000L);
    }

    @Test
    void actualProducerTimeoutOverride_isValidatedAgainstAckWait() {
        producerConfig.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 20);
        assertThatThrownBy(() -> new OutboxPublisher(store, kafka, mapper, properties, nanos::get))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ackTimeout");
    }

    @Test
    void kafkaTransactionsAreRejected() {
        producerConfig.put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, "not-allowed");
        assertThatThrownBy(() -> new OutboxPublisher(store, kafka, mapper, properties, nanos::get))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nontransactional");
    }

    private void batch(ClaimedOutboxEvent... claims) {
        when(store.claim(anyInt(), any(), anyString())).thenReturn(List.of(claims));
    }

    private ClaimedOutboxEvent claim(String type, int attempt) {
        UUID paymentId = UUID.randomUUID();
        String payload = "{\"paymentId\":\"" + paymentId + "\",\"bookingId\":\"" + UUID.randomUUID()
                + "\",\"userId\":\"" + UUID.randomUUID() + "\"";
        if (type.equals("PaymentSucceeded")) payload += ",\"amount\":\"240.120\",\"currency\":\"USD\",\"succeededAt\":\"2026-10-10T10:15:30.123456Z\"";
        if (type.equals("PaymentRefunded")) payload += ",\"providerRefundId\":\"re_test\",\"refundedAt\":\"2026-10-10T10:15:30.123456Z\"";
        payload += "}";
        OutboxAppendRequest event = new OutboxAppendRequest(UUID.randomUUID(), type, 1,
                "persisted-payment-producer", "PAYMENT", paymentId, "dedup:" + paymentId,
                "persisted.payment.events.v1", "persisted-key:" + paymentId, payload,
                Instant.parse("2026-10-10T10:15:30.123456Z"));
        return new ClaimedOutboxEvent(sequences.incrementAndGet(), event, attempt, "owner", UUID.randomUUID(), Instant.now().plusSeconds(300));
    }

    private SendResult<String, String> ack(ClaimedOutboxEvent claim) {
        return new SendResult<>(new ProducerRecord<>(claim.event().topic(), claim.event().messageKey(), "sent"),
                new RecordMetadata(new TopicPartition(claim.event().topic(), 2), 42L, 0, 0L, 10, 10));
    }
}
