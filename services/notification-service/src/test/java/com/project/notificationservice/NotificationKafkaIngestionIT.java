package com.project.notificationservice;

import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.consumer.NotificationEventListener;
import com.project.notificationservice.consumer.NotificationEventValidator;
import com.project.notificationservice.service.NotificationIngestionService;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.AcknowledgingMessageListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.project.notificationservice.EventFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

/** Real broker offsets, real Spring listener/transaction proxy and real PostgreSQL failures. */
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = NotificationServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"notification.consumer.enabled=true", "notification.consumer.retry-delay=10ms", "debug=false",
                "logging.level.org.apache.kafka=ERROR", "logging.level.org.springframework.kafka=ERROR",
                // These unsafe Boot overrides must not override the focused factory's safety settings.
                "spring.kafka.consumer.enable-auto-commit=true",
                "spring.kafka.consumer.key-deserializer=org.apache.kafka.common.serialization.StringDeserializer"})
class NotificationKafkaIngestionIT {
    private static final String GROUP = "notification-phase2-integration";
    private static final String BOOKING = "booking.events.v1";
    private static final String PAYMENT = "payment.events.v1";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("notification_db").withUsername("test").withPassword("test");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.2.1")
            .withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
            .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("notification.consumer.group-id", () -> GROUP);
        registry.add("spring.mail.port", () -> "1"); // No SMTP service required or used.
    }

    @BeforeAll
    static void createActualTopics() throws Exception {
        try (var admin = adminClient()) {
            admin.createTopics(List.of(new NewTopic(BOOKING, 3, (short) 1), new NewTopic(PAYMENT, 3, (short) 1)))
                    .all().get(15, TimeUnit.SECONDS);
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired NotificationProperties properties;
    @Autowired NotificationIngestionService ingestion;
    @Autowired NotificationEventValidator validator;
    @Autowired KafkaListenerEndpointRegistry registry;
    @Autowired DefaultErrorHandler notificationKafkaErrorHandler;
    @Autowired ConcurrentKafkaListenerContainerFactory<byte[], byte[]> notificationKafkaListenerContainerFactory;
    @MockitoSpyBean NotificationEventListener observedListener;

    private AdminClient admin;
    private KafkaProducer<byte[], byte[]> producer;
    private MessageListenerContainer main;
    private final AtomicInteger failedAttempts = new AtomicInteger();
    private final List<ConcurrentMessageListenerContainer<byte[], byte[]>> extraContainers = new ArrayList<>();

    @BeforeEach
    void prepareIsolatedRecordsAndOffsets() throws Exception {
        main = registry.getListenerContainer("notification-events");
        main.stop();
        reset(observedListener);
        admin = adminClient();
        producer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "key.serializer", ByteArraySerializer.class, "value.serializer", ByteArraySerializer.class,
                "acks", "all", "max.block.ms", 5000, "request.timeout.ms", 5000, "delivery.timeout.ms", 15000));
        jdbc.execute("DROP TRIGGER IF EXISTS test_kafka_failure ON email_notifications");
        jdbc.execute("DROP TRIGGER IF EXISTS test_kafka_failure ON rejected_messages");
        jdbc.execute("DROP FUNCTION IF EXISTS test_kafka_failure()");
        jdbc.execute("TRUNCATE email_notifications, consumed_events, rejected_messages RESTART IDENTITY");
        // Test-only reset in a disposable broker, while the group is stopped. Runtime never resets offsets.
        resetGroupToEnd(GROUP, List.of(BOOKING, PAYMENT));
        failedAttempts.set(0);
        notificationKafkaErrorHandler.setRetryListeners((record, exception, attempt) -> failedAttempts.incrementAndGet());
    }

    @AfterEach
    void close() {
        extraContainers.forEach(MessageListenerContainer::stop);
        extraContainers.clear();
        if (main != null) main.stop();
        if (producer != null) producer.close(Duration.ofSeconds(5));
        if (admin != null) admin.close(Duration.ofSeconds(5));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BookingConfirmed", "BookingExpired", "BookingCancelled", "PaymentSucceeded", "PaymentRefunded"})
    void enabledConsumerPersistsEachActualContractBeforeCommittingItsBrokerOffset(String type) throws Exception {
        var event = event(mapper, type);
        var input = record(mapper, event, 0);
        var metadata = publish(input.topic(), 0, input.key(), input.value());
        main.start();
        awaitCommitted(GROUP, metadata);
        assertThat(count("consumed_events")).isEqualTo(1);
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(count("rejected_messages")).isZero();
        var row = jdbc.queryForMap("SELECT * FROM consumed_events");
        assertThat(row.get("event_id").toString()).isEqualTo(event.path("eventId").asString());
        assertThat(row.get("event_type")).isEqualTo(type);
        assertThat(row.get("topic")).isEqualTo(input.topic());
        assertThat(((Number) row.get("offset_value")).longValue()).isEqualTo(metadata.offset());
        assertThat(mapper.readTree(row.get("payload").toString())).isEqualTo(event.path("payload"));
        var intent = jdbc.queryForMap("SELECT * FROM email_notifications");
        assertThat(intent.get("status")).isEqualTo("PENDING");
        assertThat(intent.get("prepared_at")).isNull();
        assertThat(intent.get("recipient_email")).isNull();
        assertThat(intent.get("destination_id")).isEqualTo("local-mailpit");
        assertThat(properties.delivery().enabled()).isFalse();
    }

    @Test
    void malformedRawRecordsAreQuarantinedAndDoNotBlockFollowingValidRecord() throws Exception {
        byte[] invalidUtf8 = {(byte) 0xC3, 0x28};
        publish(BOOKING, 0, null, invalidUtf8);
        publish(BOOKING, 0, null, bytes("{"));
        publish(BOOKING, 0, null, null);
        var unknown = event(mapper, "BookingCancelled");
        unknown.put("schemaVersion", 2);
        var unknownRecord = record(mapper, unknown, 0);
        publish(BOOKING, 0, unknownRecord.key(), unknownRecord.value());
        var valid = record(mapper, event(mapper, "BookingCancelled"), 0);
        var last = publish(BOOKING, 0, valid.key(), valid.value());
        main.start();
        awaitCommitted(GROUP, last);
        assertThat(count("rejected_messages")).isEqualTo(4);
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT raw_value FROM rejected_messages WHERE reason_code='INVALID_UTF8'", byte[].class))
                .isEqualTo(invalidUtf8);
    }

    @Test
    void distinctOffsetsForSameEventCannotCreateAnotherIntentAndConflictsAreQuarantined() throws Exception {
        var event = event(mapper, "PaymentSucceeded");
        var first = record(mapper, event, 0);
        publish(PAYMENT, 0, first.key(), first.value());
        publish(PAYMENT, 0, first.key(), first.value());
        var conflict = event.deepCopy();
        ((ObjectNode) conflict.path("payload")).put("amount", "999.00");
        var last = publish(PAYMENT, 0, first.key(), bytes(mapper.writeValueAsString(conflict)));
        main.start();
        awaitCommitted(GROUP, last);
        assertThat(count("consumed_events")).isEqualTo(1);
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT reason_code FROM rejected_messages", String.class)).isEqualTo("EVENT_ID_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT payload->>'amount' FROM consumed_events", String.class)).isEqualTo("125.00");
    }

    @Test
    void postgresInsertFailureNeverSkipsEvenBeyondDefaultRecoveryThreshold() throws Exception {
        proveDatabaseFailureDoesNotAdvanceOffset("email_notifications", false, 12);
    }

    @Test
    void quarantinePersistenceFailureNeverSkipsEvenBeyondDefaultRecoveryThreshold() throws Exception {
        proveDatabaseFailureDoesNotAdvanceOffset("rejected_messages", false, 12);
    }

    @Test
    void deferredPostgresCommitFailureCannotCommitTheKafkaOffset() throws Exception {
        proveDatabaseFailureDoesNotAdvanceOffset("email_notifications", true, 3);
    }

    @Test
    void restartResumesCommittedOffsetsAndDeduplicatesProducerReplay() throws Exception {
        var first = record(mapper, event(mapper, "BookingCancelled"), 0);
        var firstMetadata = publish(BOOKING, 0, first.key(), first.value());
        main.start();
        awaitCommitted(GROUP, firstMetadata);
        String originalMessageId = jdbc.queryForObject("SELECT message_id FROM email_notifications", String.class);
        main.stop();
        publish(BOOKING, 0, first.key(), first.value());
        var second = record(mapper, event(mapper, "BookingExpired"), 0);
        var last = publish(BOOKING, 0, second.key(), second.value());
        main.start();
        awaitCommitted(GROUP, last);
        assertThat(count("consumed_events")).isEqualTo(2);
        assertThat(count("email_notifications")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT message_id FROM email_notifications", String.class)).contains(originalMessageId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void committedDatabaseWorkIsReplayedAfterStopBeforeAcknowledgementWithoutDuplicatingRows(boolean quarantine) throws Exception {
        var input = record(mapper, event(mapper, "PaymentRefunded"), 0);
        var metadata = publish(PAYMENT, 0, input.key(), quarantine ? bytes("{") : input.value());
        var committedBeforeAck = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var ackHadDatabaseTransaction = new AtomicBoolean(true);
        var realListener = new NotificationEventListener(validator, ingestion);
        doAnswer(invocation -> {
            ConsumerRecord<byte[], byte[]> record = invocation.getArgument(0);
            realListener.onMessage(record, () -> {
                ackHadDatabaseTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
                committedBeforeAck.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Test ACK barrier timed out");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("Controlled stop before Kafka offset acknowledgement");
            });
            return null;
        }).when(observedListener).onMessage(any(), any());
        try {
            main.start();
            assertThat(committedBeforeAck.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(ackHadDatabaseTransaction).isFalse();
            String table = quarantine ? "rejected_messages" : "email_notifications";
            String identity = quarantine ? "rejection_id::text" : "message_id";
            assertThat(count(table)).isEqualTo(1); // Committed state on a separate connection.
            assertThat(committedOffset(GROUP, metadata.topic(), metadata.partition())).isLessThanOrEqualTo(metadata.offset());
            String durableId = jdbc.queryForObject("SELECT " + identity + " FROM " + table, String.class);
            var stopped = CompletableFuture.runAsync(main::stop);
            await().atMost(Duration.ofSeconds(10)).until(() -> !main.isRunning());
            release.countDown();
            stopped.get(15, TimeUnit.SECONDS);
            assertThat(committedOffset(GROUP, metadata.topic(), metadata.partition())).isLessThanOrEqualTo(metadata.offset());
            reset(observedListener);
            main.start();
            awaitCommitted(GROUP, metadata);
            assertThat(count(table)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT " + identity + " FROM " + table, String.class)).isEqualTo(durableId);
            if (quarantine) assertThat(count("email_notifications")).isZero();
        } finally {
            release.countDown();
        }
    }

    @Test
    void twoActualConsumersCanRaceOnDuplicateIdentityWithoutDuplicateIntents() throws Exception {
        String group = "notification-two-instance-test";
        resetGroupToEnd(group, List.of(BOOKING));
        var arrived = new CountDownLatch(2);
        var realListener = new NotificationEventListener(validator, ingestion);
        doAnswer(invocation -> {
            arrived.countDown();
            if (!arrived.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent listener barrier timed out");
            realListener.onMessage(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(observedListener).onMessage(any(), any());
        var a = additionalConsumer(group, "instance-a");
        var b = additionalConsumer(group, "instance-b");
        a.start();
        b.start();
        await().atMost(Duration.ofSeconds(20)).until(() -> assigned(a) > 0 && assigned(b) > 0
                && admin.describeConsumerGroups(List.of(group)).all().get(5, TimeUnit.SECONDS).get(group).members().size() == 2);
        var partitionA = a.getAssignedPartitions().iterator().next();
        var partitionB = b.getAssignedPartitions().iterator().next();
        var input = record(mapper, event(mapper, "BookingConfirmed"), 0);
        var first = publish(BOOKING, partitionA.partition(), input.key(), input.value());
        var second = publish(BOOKING, partitionB.partition(), input.key(), input.value());
        awaitCommitted(group, first);
        awaitCommitted(group, second);
        assertThat(arrived.getCount()).isZero();
        assertThat(count("consumed_events")).isEqualTo(1);
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(count("rejected_messages")).isZero();
    }

    @Test
    void factoryPinsSafeRawConsumptionAndAckSettingsDespiteUnsafeBootOverrides() {
        var config = notificationKafkaListenerContainerFactory.getConsumerFactory().getConfigurationProperties();
        assertThat(config.get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG)).isEqualTo(false);
        assertThat(config.get(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG)).isEqualTo(ByteArrayDeserializer.class);
        assertThat(config.get(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG)).isEqualTo(ByteArrayDeserializer.class);
        assertThat(config.get(ConsumerConfig.MAX_POLL_RECORDS_CONFIG)).isEqualTo(1);
        assertThat(config.get(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG)).isEqualTo("earliest");
        var container = notificationKafkaListenerContainerFactory.getContainerProperties();
        assertThat(container.getAckMode()).isEqualTo(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        assertThat(container.isAsyncAcks()).isFalse();
        assertThat(container.getAssignmentCommitOption()).isEqualTo(ContainerProperties.AssignmentCommitOption.NEVER);
        assertThat(notificationKafkaErrorHandler.isAckAfterHandle()).isFalse();
        assertThat(notificationKafkaErrorHandler.isSeekAfterError()).isTrue();
    }

    private void proveDatabaseFailureDoesNotAdvanceOffset(String table, boolean atCommit, int attempts) throws Exception {
        jdbc.execute("CREATE FUNCTION test_kafka_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'controlled database failure'; END; $$");
        jdbc.execute(atCommit
                ? "CREATE CONSTRAINT TRIGGER test_kafka_failure AFTER INSERT ON " + table + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION test_kafka_failure()"
                : "CREATE TRIGGER test_kafka_failure BEFORE INSERT ON " + table + " FOR EACH ROW EXECUTE FUNCTION test_kafka_failure()");
        var head = record(mapper, event(mapper, "BookingConfirmed"), 0);
        var blocked = publish(BOOKING, 0, head.key(), table.equals("rejected_messages") ? bytes("{") : head.value());
        var following = record(mapper, event(mapper, "BookingCancelled"), 0);
        var last = publish(BOOKING, 0, following.key(), following.value());
        main.start();
        await().atMost(Duration.ofSeconds(25)).until(() -> failedAttempts.get() >= attempts);
        assertThat(committedOffset(GROUP, BOOKING, 0)).isLessThanOrEqualTo(blocked.offset());
        assertThat(count("consumed_events")).isZero();
        assertThat(count("email_notifications")).isZero();
        assertThat(count("rejected_messages")).isZero();
        jdbc.execute("DROP TRIGGER test_kafka_failure ON " + table);
        awaitCommitted(GROUP, last);
        assertThat(count("email_notifications")).isEqualTo(table.equals("rejected_messages") ? 1 : 2);
        assertThat(count("rejected_messages")).isEqualTo(table.equals("rejected_messages") ? 1 : 0);
    }

    private ConcurrentMessageListenerContainer<byte[], byte[]> additionalConsumer(String group, String name) {
        var container = notificationKafkaListenerContainerFactory.createContainer(BOOKING);
        container.setBeanName(name);
        container.getContainerProperties().setGroupId(group);
        container.setupMessageListener((AcknowledgingMessageListener<byte[], byte[]>) observedListener::onMessage);
        extraContainers.add(container);
        return container;
    }

    private void resetGroupToEnd(String group, List<String> topics) throws Exception {
        var request = new HashMap<TopicPartition, OffsetSpec>();
        for (String topic : topics) for (int i = 0; i < 3; i++) request.put(new TopicPartition(topic, i), OffsetSpec.latest());
        var offsets = new HashMap<TopicPartition, OffsetAndMetadata>();
        admin.listOffsets(request).all().get(10, TimeUnit.SECONDS)
                .forEach((partition, info) -> offsets.put(partition, new OffsetAndMetadata(info.offset())));
        admin.alterConsumerGroupOffsets(group, offsets).all().get(10, TimeUnit.SECONDS);
    }

    private RecordMetadata publish(String topic, int partition, byte[] key, byte[] value) throws Exception {
        return producer.send(new ProducerRecord<>(topic, partition, key, value)).get(15, TimeUnit.SECONDS);
    }

    private long committedOffset(String group, String topic, int partition) throws Exception {
        var offset = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS)
                .get(new TopicPartition(topic, partition));
        return offset == null ? -1 : offset.offset();
    }

    private void awaitCommitted(String group, RecordMetadata metadata) {
        await().atMost(Duration.ofSeconds(25)).pollInterval(Duration.ofMillis(50))
                .until(() -> committedOffset(group, metadata.topic(), metadata.partition()) >= metadata.offset() + 1);
    }

    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }

    private static int assigned(MessageListenerContainer container) {
        return container.getAssignedPartitions() == null ? 0 : container.getAssignedPartitions().size();
    }

    private static AdminClient adminClient() {
        return AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "default.api.timeout.ms", 10000, "request.timeout.ms", 10000));
    }
}
