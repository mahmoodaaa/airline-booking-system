package com.project.notificationservice;

import com.project.notificationservice.consumer.NotificationEventListener;
import com.project.notificationservice.consumer.NotificationEventValidator;
import com.project.notificationservice.service.NotificationIngestionService;
import com.project.notificationservice.service.impl.NotificationIngestionServiceImpl;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static com.project.notificationservice.EventFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes = NotificationServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"debug=false", "notification.consumer.enabled=false"})
class NotificationIngestionIT {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("notification_db").withUsername("test").withPassword("test");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired NotificationEventValidator validator;
    @Autowired NotificationIngestionService ingestion;
    private NotificationEventListener listener;

    @BeforeEach
    void setup() {
        jdbc.execute("DROP TRIGGER IF EXISTS test_ingest_failure ON email_notifications");
        jdbc.execute("DROP FUNCTION IF EXISTS test_ingest_failure()");
        jdbc.execute("TRUNCATE email_notifications, consumed_events, rejected_messages RESTART IDENTITY");
        listener = new NotificationEventListener(validator, ingestion); // The service is the REAL Spring TX proxy.
    }

    @Test
    void acknowledgedStateIsCommittedAndAcknowledgementHasNoActiveDatabaseTransaction() {
        assertThat(AopUtils.isAopProxy(ingestion)).isTrue();
        assertThat(AopUtils.getTargetClass(ingestion)).isEqualTo(NotificationIngestionServiceImpl.class);
        var event = event(mapper, "PaymentRefunded");
        listener.onMessage(record(mapper, event, 0), () -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(count("consumed_events")).isEqualTo(1);
            assertThat(count("email_notifications")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM email_notifications", String.class)).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT prepared_at FROM email_notifications", Object.class)).isNull();
        });
    }

    @Test
    void intentInsertionFailureRollsBackInboxAndLeavesReplaySafe() {
        injectFailure(false);
        var input = record(mapper, event(mapper, "BookingConfirmed"), 0);
        var acks = new AtomicInteger();
        assertThatThrownBy(() -> listener.onMessage(input, acks::incrementAndGet)).hasMessage("NOTIFICATION_DATABASE_FAILURE");
        assertThat(acks).hasValue(0);
        assertThat(count("consumed_events")).isZero();
        assertThat(count("email_notifications")).isZero();
        assertThat(count("rejected_messages")).isZero();
        jdbc.execute("DROP TRIGGER test_ingest_failure ON email_notifications");
        listener.onMessage(input, acks::incrementAndGet);
        listener.onMessage(input, acks::incrementAndGet);
        assertThat(acks).hasValue(2);
        assertThat(count("consumed_events")).isEqualTo(1);
        assertThat(count("email_notifications")).isEqualTo(1);
    }

    @Test
    void deferredCommitFailureCannotBeAcknowledged() {
        injectFailure(true);
        var acks = new AtomicInteger();
        var input = record(mapper, event(mapper, "PaymentSucceeded"), 0);
        assertThatThrownBy(() -> listener.onMessage(input, acks::incrementAndGet)).hasMessage("NOTIFICATION_DATABASE_FAILURE");
        assertThat(acks).hasValue(0);
        assertThat(count("consumed_events")).isZero();
        assertThat(count("email_notifications")).isZero();
        jdbc.execute("DROP TRIGGER test_ingest_failure ON email_notifications");
        listener.onMessage(input, acks::incrementAndGet);
        assertThat(acks).hasValue(1);
    }

    @Test
    void concurrentExactReplaysCreateOneLogicalIntent() throws Exception {
        var event = event(mapper, "BookingCancelled");
        concurrently(8, index -> listener.onMessage(record(mapper, event, index), () -> {}));
        assertThat(count("consumed_events")).isEqualTo(1);
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(count("rejected_messages")).isZero();
    }

    @Test
    void concurrentConflictingEventsKeepOneWinnerAndQuarantineTheOther() throws Exception {
        var first = event(mapper, "BookingCancelled");
        var second = first.deepCopy();
        ((ObjectNode) second.path("payload")).put("userId", UUID.randomUUID().toString());
        concurrently(2, index -> listener.onMessage(record(mapper, index == 0 ? first : second, index), () -> {}));
        assertThat(count("consumed_events")).isEqualTo(1);
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(count("rejected_messages")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT e.user_id::text = c.payload->>'userId' FROM email_notifications e JOIN consumed_events c USING(event_id)", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT reason_code FROM rejected_messages", String.class)).isEqualTo("EVENT_ID_CONFLICT");
    }

    @Test
    void concurrentInvalidRecordReplaysPersistOneQuarantineAndPreserveItsBytes() throws Exception {
        byte[] raw = {(byte) 0xC3, 0x28};
        var input = new ConsumerRecord<byte[], byte[]>("booking.events.v1", 0, 17, null, raw);
        concurrently(8, index -> listener.onMessage(input, () -> {}));
        assertThat(count("rejected_messages")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT raw_value FROM rejected_messages", byte[].class)).isEqualTo(raw);
        assertThat(count("consumed_events")).isZero();
    }

    @Test
    void semanticReplayIgnoresOrderingAndEquivalentTimestampAndAmountFormatting() {
        var first = event(mapper, "PaymentSucceeded");
        var second = first.deepCopy();
        second.put("occurredAt", TIME.replace("Z", "+00:00"));
        ((ObjectNode) second.path("payload")).put("succeededAt", TIME.replace("Z", "+00:00"));
        ((ObjectNode) second.path("payload")).put("amount", "125.000");
        // Reverse envelope property order; JSONB equality must be semantic rather than string equality.
        var reversed = mapper.createObjectNode();
        var names = new ArrayList<>(second.propertyNames());
        java.util.Collections.reverse(names);
        names.forEach(name -> reversed.set(name, second.get(name)));
        listener.onMessage(record(mapper, first, 0), () -> {});
        String messageId = jdbc.queryForObject("SELECT message_id FROM email_notifications", String.class);
        listener.onMessage(record(mapper, reversed, 1), () -> {});
        assertThat(count("rejected_messages")).isZero();
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT message_id FROM email_notifications", String.class)).isEqualTo(messageId);
        assertThat(jdbc.queryForObject("SELECT payload->>'amount' FROM consumed_events", String.class)).isEqualTo("125.00");
    }

    @Test
    void subMicrosecondOccurrenceChangesAreStillConflicts() {
        var first = event(mapper, "PaymentSucceeded");
        first.put("occurredAt", "2026-11-28T12:13:14.123456100Z");
        ((ObjectNode) first.path("payload")).put("succeededAt", first.path("occurredAt").asString());
        var second = first.deepCopy();
        second.put("occurredAt", "2026-11-28T12:13:14.123456200Z");
        ((ObjectNode) second.path("payload")).put("succeededAt", second.path("occurredAt").asString());
        listener.onMessage(record(mapper, first, 0), () -> {});
        listener.onMessage(record(mapper, second, 1), () -> {});
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(count("rejected_messages")).isEqualTo(1);
    }

    @Test
    void legacyUnverifiableInboxCannotCreateAnotherIntent() {
        var event = event(mapper, "BookingCancelled");
        listener.onMessage(record(mapper, event, 0), () -> {});
        jdbc.update("UPDATE consumed_events SET semantic_envelope=NULL");
        listener.onMessage(record(mapper, event, 1), () -> {});
        assertThat(count("email_notifications")).isEqualTo(1);
        assertThat(count("rejected_messages")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT reason_code FROM rejected_messages", String.class)).isEqualTo("LEGACY_INBOX_UNVERIFIABLE");
    }

    @Test
    void upgradingV1ToCurrentPreservesExistingRowsWithoutInventingComparisonEvidence() {
        jdbc.execute("CREATE SCHEMA v1_upgrade_fixture");
        var v1 = flywayForSchema("v1_upgrade_fixture", "1");
        v1.migrate();
        UUID eventId = UUID.randomUUID();
        jdbc.update("INSERT INTO v1_upgrade_fixture.consumed_events(event_id, event_type, schema_version, producer, aggregate_type, aggregate_id, occurred_at, payload, topic, partition_id, offset_value) VALUES (?, 'BookingCancelled', 1, 'booking-service', 'BOOKING', ?, clock_timestamp(), '{}'::jsonb, 'booking.events.v1', 0, 0)", eventId, UUID.randomUUID());
        UUID notificationId = UUID.randomUUID();
        jdbc.update("INSERT INTO v1_upgrade_fixture.email_notifications(notification_id, event_id, user_id, template_code, destination_id, message_id) VALUES (?, ?, ?, 'BookingCancelled', 'local-mailpit', '<v1-fixture@airline.invalid>')", notificationId, eventId, UUID.randomUUID());
        flywayForSchema("v1_upgrade_fixture", "3").migrate();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM v1_upgrade_fixture.consumed_events WHERE event_id=?", Integer.class, eventId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM v1_upgrade_fixture.email_notifications WHERE notification_id=?", String.class, notificationId)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT semantic_envelope FROM v1_upgrade_fixture.consumed_events WHERE event_id=?", String.class, eventId)).isNull();
        assertThat(jdbc.queryForList("SELECT version || ':' || type FROM v1_upgrade_fixture.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank", String.class))
                .containsExactly("1:SQL", "2:SQL", "3:SQL");
    }

    private org.flywaydb.core.Flyway flywayForSchema(String schema, String target) {
        return org.flywaydb.core.Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema).defaultSchema(schema).baselineOnMigrate(false).cleanDisabled(true).target(target).load();
    }

    @Test
    void aDifferentRecordAtExistingQuarantineCoordinatesCannotOverwriteEvidenceOrAcknowledge() {
        var first = new ConsumerRecord<byte[], byte[]>("booking.events.v1", 0, 10, null, bytes("{"));
        var changed = new ConsumerRecord<byte[], byte[]>("booking.events.v1", 0, 10, null, bytes("["));
        listener.onMessage(first, () -> {});
        var acks = new AtomicInteger();
        assertThatThrownBy(() -> listener.onMessage(changed, acks::incrementAndGet)).hasMessage("QUARANTINE_COORDINATE_CONFLICT");
        assertThat(acks).hasValue(0);
        assertThat(jdbc.queryForObject("SELECT raw_value FROM rejected_messages", byte[].class)).isEqualTo(first.value());
    }

    private int count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class); }

    private void injectFailure(boolean atCommit) {
        jdbc.execute("CREATE FUNCTION test_ingest_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'controlled ingestion failure'; END; $$");
        jdbc.execute(atCommit
                ? "CREATE CONSTRAINT TRIGGER test_ingest_failure AFTER INSERT ON email_notifications DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION test_ingest_failure()"
                : "CREATE TRIGGER test_ingest_failure BEFORE INSERT ON email_notifications FOR EACH ROW EXECUTE FUNCTION test_ingest_failure()");
    }

    private void concurrently(int threads, IntConsumer action) throws Exception {
        var executor = Executors.newFixedThreadPool(threads);
        var ready = new CountDownLatch(threads);
        var go = new CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        if (!go.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test start latch timed out");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Test interrupted");
                    }
                    action.accept(index);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (var future : futures) future.get(20, TimeUnit.SECONDS);
        } finally {
            go.countDown();
            executor.shutdownNow();
        }
    }
}
