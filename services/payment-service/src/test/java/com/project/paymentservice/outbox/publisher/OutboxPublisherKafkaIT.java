package com.project.paymentservice.outbox.publisher;

import com.project.paymentservice.PaymentServiceApplication;
import com.project.paymentservice.entity.Payment;
import com.project.paymentservice.enums.PaymentStatus;
import com.project.paymentservice.enums.RefundStatus;
import com.project.paymentservice.enums.BookingConfirmationStatus;
import com.project.paymentservice.enums.PaymentAttemptStatus;
import com.project.paymentservice.enums.PaymentProvider;
import com.project.paymentservice.enums.PaymentMethodType;
import com.project.paymentservice.entity.PaymentAttempt;
import com.project.paymentservice.repository.PaymentRepository;
import com.project.paymentservice.repository.PaymentAttemptRepository;
import com.project.paymentservice.service.StripeWebhookService;
import com.project.paymentservice.client.BookingClient;
import com.project.paymentservice.client.exception.BookingConfirmationRejectedException;
import com.project.paymentservice.gateway.stripe.StripeRefundClient;
import com.project.paymentservice.gateway.exception.GatewayAmbiguousException;
import com.stripe.model.Refund;
import com.project.paymentservice.outbox.PaymentOutboxEventFactory;
import com.project.paymentservice.outbox.writer.OutboxAppendRequest;
import com.project.paymentservice.outbox.writer.OutboxAppendResult;
import com.project.paymentservice.outbox.writer.OutboxWriter;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real Kafka, PostgreSQL, Store and Worker; no production consumer or scheduler enabled. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = PaymentServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "payment.outbox.publisher.enabled=false")
class OutboxPublisherKafkaIT {

    private static final String TOPIC = "payment.events.v1";
    private static final Instant OCCURRED = Instant.parse("2026-10-10T10:15:30.123456Z");

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("publisher_kafka_test").withUsername("test").withPassword("test");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.1")
            .withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.baseline-on-migrate", () -> "false");
        registry.add("stripe.secret-key", () -> "sk_test_disposable_not_real");
        registry.add("stripe.webhook-secret", () -> "whsec_disposable_not_real");
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.kafka.producer.properties[max.block.ms]", () -> "1000");
        registry.add("spring.kafka.producer.properties[request.timeout.ms]", () -> "1000");
        registry.add("spring.kafka.producer.properties[delivery.timeout.ms]", () -> "3000");
        registry.add("spring.kafka.producer.properties[linger.ms]", () -> "0");
        registry.add("payment.outbox.publisher.batch-size", () -> "1");
        registry.add("payment.outbox.publisher.lease", () -> "120s");
        registry.add("payment.outbox.publisher.ack-timeout", () -> "5s");
        registry.add("payment.outbox.publisher.lease-margin", () -> "1s");
        registry.add("payment.outbox.publisher.retry-base", () -> "30s");
        registry.add("payment.outbox.publisher.retry-max", () -> "30s");
    }

    @Autowired OutboxPublisher publisher;
    @Autowired JdbcOutboxPublisherStore store;
    @Autowired OutboxWriter writer;
    @Autowired PaymentOutboxEventFactory eventFactory;
    @Autowired OutboxPublisherProperties properties;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ObjectMapper mapper;
    @Autowired PaymentRepository payments;
    @Autowired PaymentAttemptRepository paymentAttempts;
    @Autowired StripeWebhookService webhooks;
    @MockitoBean BookingClient bookingClient;
    @MockitoBean StripeRefundClient stripeRefunds;
    // Spy only adds synchronization/observations before a REAL Kafka send; no fake ACKs.
    // Boot declares KafkaTemplate<Object, Object>; wildcard matching preserves that bean definition.
    @MockitoSpyBean(name = "kafkaTemplate") KafkaTemplate<?, ?> observedKafka;
    @Autowired KafkaTemplate<String, String> kafka;

    private KafkaConsumer<String, String> consumer;
    private final List<ConsumerRecord<String, String>> received = new ArrayList<>();

    @BeforeEach
    void prepare() throws Exception {
        jdbc.execute("DROP TRIGGER IF EXISTS publisher_reject_ack ON outbox_events");
        jdbc.execute("DROP FUNCTION IF EXISTS publisher_reject_ack()");
        jdbc.execute("TRUNCATE outbox_events, stripe_webhook_events, payment_idempotency_records, payment_attempts, payments CASCADE");
        try (AdminClient admin = admin()) {
            if (!admin.listTopics().names().get(10, TimeUnit.SECONDS).contains(TOPIC)) {
                admin.createTopics(List.of(new NewTopic(TOPIC, 3, (short) 1))).all().get(10, TimeUnit.SECONDS);
            }
        }
        consumer = new KafkaConsumer<>(Map.of(
                "bootstrap.servers", KAFKA.getBootstrapServers(),
                "group.id", "publisher-test-" + UUID.randomUUID(),
                "enable.auto.commit", false,
                "key.deserializer", StringDeserializer.class,
                "value.deserializer", StringDeserializer.class,
                "default.api.timeout.ms", 10000));
        List<TopicPartition> partitions = List.of(new TopicPartition(TOPIC, 0),
                new TopicPartition(TOPIC, 1), new TopicPartition(TOPIC, 2));
        consumer.assign(partitions);
        consumer.seekToEnd(partitions);
        for (TopicPartition partition : partitions) consumer.position(partition, Duration.ofSeconds(10));
        received.clear();
    }

    @AfterEach
    void closeConsumer() {
        if (consumer != null) consumer.close(Duration.ofSeconds(3));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PaymentSucceeded", "PaymentRefunded"})
    void durableEvent_reachesKafkaWithOriginalContract_andCommitsPublishedAfterAck(String eventType) {
        OutboxAppendRequest event = domainEvent(eventType);
        persist(event);
        assertThat(state(event)).isEqualTo("PENDING");
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(state(event)).isEqualTo("PROCESSING");
            assertThat(jdbc.queryForObject("SELECT published_at FROM outbox_events WHERE event_id = ?",
                    Object.class, event.eventId())).isNull();
            return invocation.callRealMethod();
        }).when(kafka).send(eq(TOPIC), eq(event.messageKey()), anyString());

        publisher.publishBatch();

        assertThat(state(event)).isEqualTo("PUBLISHED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_id = ?",
                Integer.class, event.eventId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT lock_token FROM outbox_events WHERE event_id = ?",
                Object.class, event.eventId())).isNull();
        ConsumerRecord<String, String> record = records(event.eventId(), 1).get(0);
        assertEnvelope(record, event);
        Instant storedOccurrence = jdbc.queryForObject("SELECT occurred_at FROM outbox_events WHERE event_id = ?",
                (rs, row) -> rs.getObject(1, OffsetDateTime.class).toInstant(), event.eventId());
        assertThat(storedOccurrence).isEqualTo(event.occurredAt());
    }

    @Test
    void brokerOutage_preservesPendingEvent_andRestoredBrokerDeliversSameIdentity() {
        OutboxAppendRequest event = domainEvent("PaymentRefunded");
        persist(event);
        // Warm producer metadata while healthy, then stop broker execution without deleting data.
        kafka.partitionsFor(TOPIC);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            publisher.publishBatch();
            assertThat(state(event)).isEqualTo("PENDING");
            assertThat(attempts(event)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT next_attempt_at > statement_timestamp() FROM outbox_events WHERE event_id = ?",
                    Boolean.class, event.eventId())).isTrue();
            assertThat(jdbc.queryForObject("SELECT payload::text FROM outbox_events WHERE event_id = ?",
                    String.class, event.eventId())).contains(event.aggregateId().toString());
        } finally {
            docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            try (AdminClient admin = admin()) {
                assertThat(admin.describeCluster().nodes().get(3, TimeUnit.SECONDS)).hasSize(1);
            }
        });
        makeDue(event);
        publisher.publishBatch();
        assertThat(state(event)).isEqualTo("PUBLISHED");
        assertThat(attempts(event)).isEqualTo(2);
        assertEnvelope(records(event.eventId(), 1).get(0), event);
    }

    @Test
    void realDatabaseFailureAfterKafkaAck_causesSafeRedeliveryWithSameEventId() {
        OutboxAppendRequest event = domainEvent("PaymentSucceeded");
        persist(event);
        jdbc.execute("""
                CREATE FUNCTION publisher_reject_ack() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.status = 'PUBLISHED' THEN
                        RAISE EXCEPTION 'test-only ACK persistence failure';
                    END IF;
                    RETURN NEW;
                END $$
                """);
        jdbc.execute("CREATE TRIGGER publisher_reject_ack BEFORE UPDATE ON outbox_events FOR EACH ROW EXECUTE FUNCTION publisher_reject_ack()");
        publisher.publishBatch();
        assertThat(state(event)).isEqualTo("PROCESSING");
        assertThat(attempts(event)).isEqualTo(1);
        ConsumerRecord<String, String> first = records(event.eventId(), 1).get(0);
        assertEnvelope(first, event);
        // The row remains leased: another poll cannot blindly resend after ACK persistence failure.
        publisher.publishBatch();
        assertThat(attempts(event)).isEqualTo(1);
        jdbc.execute("DROP TRIGGER publisher_reject_ack ON outbox_events");
        expire(event);
        publisher.publishBatch();
        assertThat(state(event)).isEqualTo("PUBLISHED");
        assertThat(attempts(event)).isEqualTo(2);
        List<ConsumerRecord<String, String>> copies = records(event.eventId(), 2);
        assertEnvelope(copies.get(1), event);
        assertThat(copies.get(1).partition()).isEqualTo(first.partition());
        assertThat(copies.get(1).offset()).isGreaterThan(first.offset());
        assertThat(mapper.readTree(copies.get(1).value())).isEqualTo(mapper.readTree(first.value()));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events", Integer.class)).isEqualTo(1);
    }

    @Test
    void twoPublisherInstances_holdDistinctAggregateClaims_andPublishEachHeadOnly() throws Exception {
        UUID aggregateA = UUID.randomUUID();
        UUID aggregateB = UUID.randomUUID();
        OutboxAppendRequest a1 = orderingEvent(aggregateA, "First");
        OutboxAppendRequest a2 = orderingEvent(aggregateA, "Second");
        OutboxAppendRequest b1 = orderingEvent(aggregateB, "First");
        OutboxAppendRequest b2 = orderingEvent(aggregateB, "Second");
        persist(a1); persist(a2); persist(b1); persist(b2);
        OutboxPublisher second = new OutboxPublisher(store, kafka, mapper, properties);
        CountDownLatch sending = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            sending.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(kafka).send(eq(TOPIC), anyString(), anyString());
        var workers = Executors.newFixedThreadPool(2);
        try {
            var firstRun = workers.submit(publisher::publishBatch);
            var secondRun = workers.submit(second::publishBatch);
            try {
                assertThat(sending.await(10, TimeUnit.SECONDS)).isTrue();
                var rows = jdbc.queryForList("SELECT aggregate_id, locked_by, lock_token, event_id FROM outbox_events WHERE status = 'PROCESSING'");
                assertThat(rows).hasSize(2);
                assertThat(rows).extracting(row -> row.get("aggregate_id")).doesNotHaveDuplicates();
                assertThat(rows).extracting(row -> row.get("locked_by")).doesNotHaveDuplicates();
                assertThat(rows).extracting(row -> row.get("lock_token")).doesNotHaveDuplicates();
                assertThat(rows).extracting(row -> row.get("event_id")).containsExactlyInAnyOrder(a1.eventId(), b1.eventId());
                assertThat(state(a2)).isEqualTo("PENDING");
                assertThat(state(b2)).isEqualTo("PENDING");
            } finally {
                release.countDown();
            }
            firstRun.get(15, TimeUnit.SECONDS);
            secondRun.get(15, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        assertThat(state(a1)).isEqualTo("PUBLISHED");
        assertThat(state(b1)).isEqualTo("PUBLISHED");
        assertThat(attempts(a1)).isEqualTo(1);
        assertThat(attempts(b1)).isEqualTo(1);
        assertEnvelope(records(a1.eventId(), 1).get(0), a1);
        assertEnvelope(records(b1.eventId(), 1).get(0), b1);
    }

    @Test
    void retryDelayedOlderEvent_blocksNewerUntilOriginalIsPublished() {
        UUID aggregate = UUID.randomUUID();
        OutboxAppendRequest older = orderingEvent(aggregate, "First");
        OutboxAppendRequest newer = orderingEvent(aggregate, "Second");
        persist(older); persist(newer);
        jdbc.update("UPDATE outbox_events SET next_attempt_at = statement_timestamp() + INTERVAL '1 hour' WHERE event_id = ?", older.eventId());
        publisher.publishBatch();
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        assertThat(state(newer)).isEqualTo("PENDING");
        makeDue(older);
        publisher.publishBatch();
        assertThat(state(older)).isEqualTo("PUBLISHED");
        assertThat(state(newer)).isEqualTo("PENDING");
        publisher.publishBatch();
        ConsumerRecord<String, String> first = records(older.eventId(), 1).get(0);
        ConsumerRecord<String, String> next = records(newer.eventId(), 1).get(0);
        assertThat(next.key()).isEqualTo(first.key());
        assertThat(next.partition()).isEqualTo(first.partition());
        assertThat(next.offset()).isGreaterThan(first.offset());
    }

    @Test
    void expiredClaim_isRecoveredWithNewToken_andOldAckOrFailureCannotOverwriteIt() {
        UUID aggregate = UUID.randomUUID();
        OutboxAppendRequest older = orderingEvent(aggregate, "First");
        OutboxAppendRequest newer = orderingEvent(aggregate, "Second");
        persist(older); persist(newer);
        ClaimedOutboxEvent abandoned = store.claim(1, properties.lease(), "abandoned-instance").get(0);
        publisher.publishBatch();
        verify(kafka, never()).send(anyString(), anyString(), anyString());
        AtomicReference<UUID> recoveredToken = new AtomicReference<>();
        doAnswer(invocation -> {
            recoveredToken.set(jdbc.queryForObject("SELECT lock_token FROM outbox_events WHERE event_id = ?",
                    UUID.class, older.eventId()));
            return invocation.callRealMethod();
        }).when(kafka).send(eq(TOPIC), eq(older.messageKey()), anyString());
        expire(older);
        publisher.publishBatch();
        assertThat(recoveredToken.get()).isNotNull().isNotEqualTo(abandoned.lockToken());
        assertThat(state(older)).isEqualTo("PUBLISHED");
        assertThat(attempts(older)).isEqualTo(2);
        assertThat(state(newer)).isEqualTo("PENDING");
        assertThat(store.markPublished(abandoned.sequence(), abandoned.lockToken())).isFalse();
        assertThat(store.retry(abandoned.sequence(), abandoned.lockToken(), Duration.ZERO, "STALE_FAILURE")).isFalse();
        assertThat(state(older)).isEqualTo("PUBLISHED");
        assertEnvelope(records(older.eventId(), 1).get(0), older);
    }

    @Test
    void verifiedWebhookPendingRefundAndReplayPublishBothFinancialFactsWithoutAnotherRefund() throws Exception {
        Payment payment = payments.saveAndFlush(Payment.builder().bookingId(UUID.randomUUID()).userId(UUID.randomUUID())
                .amount(new BigDecimal("240.120")).currency("USD").status(PaymentStatus.PENDING)
                .bookingConfirmationStatus(BookingConfirmationStatus.NOT_STARTED).refundStatus(RefundStatus.NOT_STARTED).build());
        PaymentAttempt attempt = paymentAttempts.saveAndFlush(PaymentAttempt.builder().payment(payment)
                .provider(PaymentProvider.STRIPE).paymentMethod(PaymentMethodType.CARD)
                .providerIdempotencyKey(UUID.randomUUID().toString()).providerCheckoutId("cs_" + UUID.randomUUID())
                .providerPaymentId("pi_" + UUID.randomUUID()).status(PaymentAttemptStatus.OPEN).build());
        doThrow(new BookingConfirmationRejectedException("Expired", org.springframework.http.HttpStatus.CONFLICT))
                .when(bookingClient).confirmBooking(payment.getBookingId(), payment.getId());
        Refund pending = new Refund(); pending.setId("re_kafka_test"); pending.setPaymentIntent(attempt.getProviderPaymentId());
        pending.setStatus("pending");
        when(stripeRefunds.createRefund(any(), any())).thenReturn(pending);
        String payload = """
                {"id":"evt_financial_kafka","object":"event","type":"checkout.session.completed","api_version":"%s",
                 "created":1795169725,"data":{"object":{"id":"%s","object":"checkout.session",
                 "mode":"payment","payment_status":"paid","payment_intent":"%s","amount_total":24012,"currency":"usd",
                 "metadata":{"payment_id":"%s","attempt_id":"%s","booking_id":"%s"}}}}
                """.formatted(com.stripe.Stripe.API_VERSION, attempt.getProviderCheckoutId(), attempt.getProviderPaymentId(),
                payment.getId(), attempt.getId(), payment.getBookingId());
        assertThatThrownBy(() -> deliverWebhook(payload)).isInstanceOf(GatewayAmbiguousException.class);
        assertThat(payments.findById(payment.getId()).orElseThrow().getRefundStatus()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(1);
        OutboxAppendRequest succeeded = storedEvent("PaymentSucceeded");
        publisher.publishBatch();
        assertEnvelope(records(succeeded.eventId(), 1).get(0), succeeded);
        assertThat(state(succeeded)).isEqualTo("PUBLISHED");
        Refund refunded = new Refund(); refunded.setId("re_kafka_test"); refunded.setPaymentIntent(attempt.getProviderPaymentId());
        refunded.setStatus("succeeded");
        when(stripeRefunds.retrieveRefund("re_kafka_test")).thenReturn(refunded);
        deliverWebhook(payload); deliverWebhook(payload);
        assertThat(payments.findById(payment.getId()).orElseThrow().getRefundStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(jdbc.queryForObject("SELECT processing_status FROM stripe_webhook_events", String.class)).isEqualTo("PROCESSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isEqualTo(2);
        OutboxAppendRequest refundEvent = storedEvent("PaymentRefunded");
        publisher.publishBatch();
        var first = records(succeeded.eventId(), 1).get(0);
        var second = records(refundEvent.eventId(), 1).get(0);
        assertEnvelope(second, refundEvent);
        assertThat(second.partition()).isEqualTo(first.partition());
        assertThat(second.offset()).isGreaterThan(first.offset());
        assertThat(state(refundEvent)).isEqualTo("PUBLISHED");
        verify(stripeRefunds, times(1)).createRefund(any(), any());
        verify(stripeRefunds, times(1)).retrieveRefund("re_kafka_test");
    }

    private OutboxAppendRequest storedEvent(String type) {
        return jdbc.queryForObject("SELECT * FROM outbox_events WHERE event_type=?", (rs, row) ->
                new OutboxAppendRequest(rs.getObject("event_id", UUID.class), type, rs.getInt("schema_version"),
                        rs.getString("producer"), rs.getString("aggregate_type"), rs.getObject("aggregate_id", UUID.class),
                        rs.getString("deduplication_key"), rs.getString("topic"), rs.getString("message_key"),
                        rs.getString("payload"), rs.getObject("occurred_at", OffsetDateTime.class).toInstant()), type);
    }

    private void deliverWebhook(String payload) throws Exception {
        long timestamp = Instant.now().getEpochSecond(); Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_disposable_not_real".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = HexFormat.of().formatHex(mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8)));
        webhooks.processWebhook(payload.getBytes(StandardCharsets.UTF_8), "t=" + timestamp + ",v1=" + signature);
    }

    private OutboxAppendRequest domainEvent(String type) {
        Payment payment = Payment.builder().id(UUID.randomUUID()).bookingId(UUID.randomUUID()).userId(UUID.randomUUID())
                .amount(new java.math.BigDecimal("240.120")).currency("USD").status(PaymentStatus.SUCCEEDED)
                .succeededAttemptId(UUID.randomUUID()).succeededAt(LocalDateTime.ofInstant(OCCURRED, ZoneOffset.UTC))
                .refundStatus(RefundStatus.SUCCEEDED).providerRefundId("re_publisher_test")
                .refundedAt(LocalDateTime.ofInstant(OCCURRED, ZoneOffset.UTC)).build();
        return switch (type) {
            case "PaymentSucceeded" -> eventFactory.paymentSucceeded(payment);
            case "PaymentRefunded" -> eventFactory.paymentRefunded(payment);
            default -> throw new IllegalArgumentException(type);
        };
    }

    private OutboxAppendRequest orderingEvent(UUID aggregateId, String type) {
        var original = domainEvent(type.equals("First") ? "PaymentSucceeded" : "PaymentRefunded");
        var payload = mapper.readTree(original.payloadJson()).deepCopy();
        ((tools.jackson.databind.node.ObjectNode) payload).put("paymentId", aggregateId.toString());
        return new OutboxAppendRequest(original.eventId(), original.eventType(), 1, "payment-service", "PAYMENT", aggregateId,
                original.eventType() + ":" + aggregateId, TOPIC, aggregateId.toString(), mapper.writeValueAsString(payload), OCCURRED);
    }
    private void persist(OutboxAppendRequest event) {
        OutboxAppendResult result = new TransactionTemplate(txManager).execute(status -> writer.append(event));
        assertThat(result).isEqualTo(OutboxAppendResult.INSERTED);
    }

    private String state(OutboxAppendRequest event) {
        return jdbc.queryForObject("SELECT status FROM outbox_events WHERE event_id = ?", String.class, event.eventId());
    }

    private int attempts(OutboxAppendRequest event) {
        return jdbc.queryForObject("SELECT attempt_count FROM outbox_events WHERE event_id = ?", Integer.class, event.eventId());
    }

    private void expire(OutboxAppendRequest event) {
        jdbc.update("UPDATE outbox_events SET locked_until = statement_timestamp() - INTERVAL '1 second' WHERE event_id = ?", event.eventId());
    }

    private void makeDue(OutboxAppendRequest event) {
        jdbc.update("UPDATE outbox_events SET next_attempt_at = statement_timestamp() - INTERVAL '1 second' WHERE event_id = ?", event.eventId());
    }

    private AdminClient admin() {
        return AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "request.timeout.ms", "2000", "default.api.timeout.ms", "5000"));
    }

    private List<ConsumerRecord<String, String>> records(UUID eventId, int count) {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            consumer.poll(Duration.ofMillis(100)).forEach(received::add);
            assertThat(matching(eventId)).hasSizeGreaterThanOrEqualTo(count);
        });
        return matching(eventId);
    }

    private List<ConsumerRecord<String, String>> matching(UUID eventId) {
        return received.stream().filter(record -> mapper.readTree(record.value()).get("eventId").asText()
                .equals(eventId.toString())).toList();
    }

    private void assertEnvelope(ConsumerRecord<String, String> record, OutboxAppendRequest event) {
        assertThat(record.topic()).isEqualTo(event.topic());
        assertThat(record.key()).isEqualTo(event.messageKey());
        var json = mapper.readTree(record.value());
        assertThat(json.size()).isEqualTo(8);
        assertThat(json.get("eventId").asText()).isEqualTo(event.eventId().toString());
        assertThat(json.get("eventType").asText()).isEqualTo(event.eventType());
        assertThat(json.get("schemaVersion").asInt()).isEqualTo(event.schemaVersion());
        assertThat(json.get("producer").asText()).isEqualTo(event.producer());
        assertThat(json.get("aggregateType").asText()).isEqualTo(event.aggregateType());
        assertThat(json.get("aggregateId").asText()).isEqualTo(event.aggregateId().toString());
        assertThat(json.get("occurredAt").asText()).endsWith("Z");
        assertThat(Instant.parse(json.get("occurredAt").asText())).isEqualTo(event.occurredAt());
        assertThat(json.get("payload").isObject()).isTrue();
        assertThat(json.get("payload")).isEqualTo(mapper.readTree(event.payloadJson()));
    }
}
