package com.project.notificationservice;

import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.service.NotificationContactService;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(classes = NotificationServiceApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class NotificationFoundationIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("notification_db")
            .withUsername("test")
            .withPassword("test");

    @Container
    static final GenericContainer<?> MAILPIT = new GenericContainer<>("axllent/mailpit:v1.34.0")
            .withExposedPorts(1025, 8025)
            .waitingFor(Wait.forHttp("/readyz").forPort(8025))
            .withStartupTimeout(Duration.ofSeconds(60));

    @DynamicPropertySource
    static void isolatedConfiguration(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // Deliberately unavailable: disabled startup must not require Kafka or SMTP.
        registry.add("spring.kafka.bootstrap-servers", () -> "127.0.0.1:1");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> "1");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway flyway;
    @Autowired ApplicationContext context;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void cleanDisposableRows() {
        jdbc.execute("TRUNCATE email_notifications, consumed_events, rejected_messages RESTART IDENTITY");
    }

    @Test
    void startsDisabledWithoutKafkaOrSmtpAndExposesOnlyHealth() throws Exception {
        var properties = context.getBean(NotificationProperties.class);
        assertThat(properties.consumer().enabled()).isFalse();
        assertThat(properties.delivery().enabled()).isFalse();
        assertThat(context.getBeansOfType(NotificationContactService.class)).isEmpty();
        context.getBeansOfType(KafkaListenerEndpointRegistry.class).values()
                .forEach(registry -> assertThat(registry.getListenerContainers()).isEmpty());
        var port = context.getEnvironment().getRequiredProperty("local.server.port");
        var response = get("http://127.0.0.1:" + port + "/actuator/health");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(response.body()).path("status").asString()).isEqualTo("UP");
        assertThat(get("http://127.0.0.1:" + port + "/actuator/env").statusCode()).isEqualTo(404);
    }

    @Test
    void freshDatabaseRunsAllMigrationsAndCreatesOnlyOwnedTables() {
        assertThat(jdbc.queryForList("SELECT version || ':' || type FROM flyway_schema_history ORDER BY installed_rank",
                String.class)).containsExactly("1:SQL", "2:SQL", "3:SQL");
        assertThat(jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname = 'public'", String.class))
                .containsExactlyInAnyOrder("consumed_events", "email_notifications", "rejected_messages", "notification_destinations", "flyway_schema_history");
        assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
    }

    @Test
    void flywayRefusesToBaselineAnExistingSchema() {
        jdbc.execute("CREATE SCHEMA legacy_fixture");
        jdbc.execute("CREATE TABLE legacy_fixture.existing_data (id INTEGER PRIMARY KEY)");
        jdbc.execute("INSERT INTO legacy_fixture.existing_data VALUES (42)");
        var legacyFlyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("legacy_fixture").defaultSchema("legacy_fixture")
                .baselineOnMigrate(false).cleanDisabled(true).load();
        assertThatThrownBy(legacyFlyway::migrate).isInstanceOf(FlywayException.class)
                .hasMessageContaining("non-empty");
        assertThat(jdbc.queryForList("SELECT id FROM legacy_fixture.existing_data", Integer.class)).containsExactly(42);
        assertThat(jdbc.queryForObject("SELECT to_regclass('legacy_fixture.consumed_events')", String.class)).isNull();
    }

    @Test
    void destructiveFlywayCleanIsDisabled() {
        assertThatThrownBy(flyway::clean).isInstanceOf(FlywayException.class).hasMessageContaining("cleanDisabled");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM consumed_events", Integer.class)).isZero();
    }

    @Test
    void uniqueInboxAndIntentAndForeignKeyPreventLogicalDuplicates() {
        UUID eventId = insertEvent();
        insertIntent(eventId);
        assertThatThrownBy(() -> insertIntent(eventId)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertIntent(UUID.randomUUID())).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_notifications", Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO consumed_events SELECT * FROM consumed_events"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM consumed_events", Integer.class)).isEqualTo(1);
    }

    @Test
    void rawMalformedBytesAndTombstonesCanBeDurablyQuarantinedWithoutJsonParsing() {
        byte[] malformed = {(byte) 0xC3, 0x28};
        jdbc.update("INSERT INTO rejected_messages(topic, partition_id, offset_value, raw_value, reason_code) VALUES (?, 0, 5, ?, ?)",
                "booking.events.v1", malformed, "INVALID_UTF8");
        assertThat(jdbc.queryForObject("SELECT raw_value FROM rejected_messages WHERE offset_value=5", byte[].class))
                .isEqualTo(malformed);
        assertThat(jdbc.update("INSERT INTO rejected_messages(topic, partition_id, offset_value, raw_value, reason_code) VALUES (?, 0, 5, ?, ?) ON CONFLICT (topic, partition_id, offset_value) DO NOTHING",
                "booking.events.v1", malformed, "INVALID_UTF8")).isZero();
        jdbc.update("INSERT INTO rejected_messages(topic, partition_id, offset_value, reason_code) VALUES ('booking.events.v1', 0, 6, 'NULL_VALUE')");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM rejected_messages", Integer.class)).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO rejected_messages(topic, partition_id, offset_value, reason_code) VALUES ('booking.events.v1', 0, 5, 'DUPLICATE')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "status='INVALID'", "attempt_count=-1", "template_version=0",
            "status='PREPARING'", "status='SENDING'", "status='SENT'", "status='UNKNOWN'",
            "lock_token=gen_random_uuid()", "recipient_email='partial@example.invalid'",
            "reviewed_by='operator-without-audit-details'"
    })
    void rejectsInvalidDeliveryShapes(String invalidUpdate) {
        UUID notificationId = insertIntent(insertEvent());
        assertThatThrownBy(() -> jdbc.update("UPDATE email_notifications SET " + invalidUpdate + " WHERE notification_id=?", notificationId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM email_notifications WHERE notification_id=?", String.class, notificationId))
                .isEqualTo("PENDING");
    }

    @Test
    void safeRetryCanKeepItsPreparedRecipientAndContentSnapshot() {
        UUID notificationId = insertIntent(insertEvent());
        jdbc.update("UPDATE email_notifications SET recipient_email='original@example.invalid', subject='Stored subject', body_text='Stored content', prepared_at=clock_timestamp(), status='PREPARING', lock_token=gen_random_uuid(), locked_until=clock_timestamp()+interval '1 minute' WHERE notification_id=?", notificationId);
        jdbc.update("UPDATE email_notifications SET status='PENDING', lock_token=NULL, locked_until=NULL WHERE notification_id=?", notificationId);
        var snapshot = jdbc.queryForMap("SELECT recipient_email, subject, body_text, prepared_at FROM email_notifications WHERE notification_id=?", notificationId);
        assertThat(snapshot).containsEntry("recipient_email", "original@example.invalid")
                .containsEntry("subject", "Stored subject").containsEntry("body_text", "Stored content");
        assertThat(snapshot.get("prepared_at")).isNotNull();
    }

    @Test
    void ownsDueAndExpiredLeaseIndexesAndUtcCapableColumns() {
        List<String> indexes = jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname='public' AND tablename='email_notifications'", String.class);
        assertThat(indexes).contains("idx_email_due", "idx_email_expired_lease", "uq_email_event");
        assertThat(jdbc.queryForObject("SELECT data_type FROM information_schema.columns WHERE table_schema='public' AND table_name='consumed_events' AND column_name='occurred_at'", String.class))
                .isEqualTo("timestamp with time zone");
    }

    @Test
    void localMailpitCapturesATestOnlyEmail() throws Exception {
        var sender = new JavaMailSenderImpl();
        sender.setHost(MAILPIT.getHost());
        sender.setPort(MAILPIT.getMappedPort(1025));
        sender.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "5000");
        sender.getJavaMailProperties().setProperty("mail.smtp.timeout", "5000");
        sender.getJavaMailProperties().setProperty("mail.smtp.writetimeout", "5000");
        var message = new SimpleMailMessage();
        message.setFrom("foundation@airline.example.invalid");
        message.setTo("test-recipient@example.invalid");
        message.setSubject("Notification foundation smoke test");
        message.setText("Test-only SMTP connectivity. No production worker or event processing exists yet.");
        sender.send(message);
        var response = get("http://" + MAILPIT.getHost() + ":" + MAILPIT.getMappedPort(8025) + "/api/v1/messages");
        assertThat(response.statusCode()).isEqualTo(200);
        var captured = mapper.readTree(response.body()).path("messages");
        assertThat(captured.size()).isEqualTo(1);
        assertThat(captured.get(0).path("Subject").asString()).isEqualTo("Notification foundation smoke test");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM email_notifications", Integer.class)).isZero();
    }

    private UUID insertEvent() {
        UUID eventId = UUID.randomUUID();
        jdbc.update("INSERT INTO consumed_events(event_id, event_type, schema_version, producer, aggregate_type, aggregate_id, occurred_at, payload, topic, partition_id, offset_value) VALUES (?, 'BookingCancelled', 1, 'booking-service', 'Booking', ?, clock_timestamp(), '{}'::jsonb, 'booking.events.v1', 0, 1)", eventId, UUID.randomUUID());
        return eventId;
    }

    private UUID insertIntent(UUID eventId) {
        UUID notificationId = UUID.randomUUID();
        jdbc.update("INSERT INTO email_notifications(notification_id, event_id, user_id, template_code, destination_id, message_id) VALUES (?, ?, ?, 'BOOKING_CANCELLED', 'local-mailpit', ?)", notificationId, eventId, UUID.randomUUID(), "<" + notificationId + "@airline.example.invalid>");
        return notificationId;
    }

    private HttpResponse<String> get(String url) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
