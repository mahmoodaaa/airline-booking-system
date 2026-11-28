package com.project.bookingservice.outbox;

import com.project.bookingservice.BookingServiceApplication;
import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.outbox.writer.OutboxAppendResult;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import com.project.bookingservice.repository.BookingRepository;
import com.project.bookingservice.service.BookingTransactionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 4 — BookingConfirmed atomicity on real PostgreSQL.
 *
 * Proves that {@code confirmPayment} CAS and the outbox insert share one
 * {@code REQUIRES_NEW} transaction via JPA + JdbcTemplate.
 */
@Testcontainers
@SpringBootTest(
        classes = BookingServiceApplication.class,
        webEnvironment = WebEnvironment.NONE
)
class ConfirmPaymentOutboxIT {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("booking_db_test")
                    .withUsername("test")
                    .withPassword("test");

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.baseline-on-migrate", () -> "false");
        registry.add("flight-service.url", () -> "http://localhost:9999");
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
    }

    @Autowired BookingTransactionService bookingTransactionService;
    @Autowired BookingRepository bookingRepository;
    @Autowired OutboxWriter outboxWriter;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;
    @Autowired PlatformTransactionManager txManager;

    private TransactionTemplate txTemplate;

    @BeforeEach
    void setUp() {
        txTemplate = new TransactionTemplate(txManager);
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM booking_passengers");
        jdbc.update("DELETE FROM bookings");
    }

    @Test
    @DisplayName("CAS success persists CONFIRMED and exactly one BookingConfirmed outbox row")
    void casSuccess_confirmsBookingAndInsertsOneOutboxRow() {
        Booking booking = persistPaymentPendingBooking();
        UUID paymentId = UUID.randomUUID();
        LocalDateTime now = utcNow();

        boolean won = bookingTransactionService.confirmPayment(booking.getId(), paymentId, now);

        assertThat(won).isTrue();

        Booking confirmed = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(confirmed.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(confirmed.getPaymentId()).isEqualTo(paymentId);
        assertThat(confirmed.getConfirmedAt()).isEqualTo(now);
        Instant persistedConfirmedAt = confirmed.getConfirmedAt().toInstant(ZoneOffset.UTC);

        assertThat(countOutboxRows(booking.getId())).isEqualTo(1);
        jdbc.query(
                "SELECT event_type, producer, aggregate_type, aggregate_id, deduplication_key, topic, message_key, payload, occurred_at, status FROM outbox_events WHERE aggregate_id = ?",
                rs -> {
                    assertThat(rs.getString("event_type")).isEqualTo("BookingConfirmed");
                    assertThat(rs.getString("producer")).isEqualTo("booking-service");
                    assertThat(rs.getString("aggregate_type")).isEqualTo("BOOKING");
                    assertThat(rs.getObject("aggregate_id", UUID.class)).isEqualTo(booking.getId());
                    assertThat(rs.getString("deduplication_key"))
                            .isEqualTo("booking-confirmed:" + booking.getId());
                    assertThat(rs.getString("topic")).isEqualTo("booking.events.v1");
                    assertThat(rs.getString("message_key")).isEqualTo(booking.getId().toString());
                    assertThat(rs.getString("status")).isEqualTo("PENDING");

                    JsonNode payload = objectMapper.readTree(rs.getString("payload"));
                    assertThat(payload.get("bookingId").asText()).isEqualTo(booking.getId().toString());
                    assertThat(payload.get("userId").asText()).isEqualTo(booking.getUserId().toString());
                    assertThat(payload.get("paymentId").asText()).isEqualTo(paymentId.toString());
                    assertThat(payload.get("confirmedAt").isTextual()).isTrue();
                    assertThat(payload.get("confirmedAt").asText()).endsWith("Z");
                    Instant payloadConfirmedAt = Instant.parse(payload.get("confirmedAt").asText());
                    Instant outboxOccurredAt = rs.getObject("occurred_at", OffsetDateTime.class).toInstant();

                    assertThat(payloadConfirmedAt).isEqualTo(persistedConfirmedAt);
                    assertThat(outboxOccurredAt)
                            .isEqualTo(persistedConfirmedAt)
                            .isEqualTo(payloadConfirmedAt);
                },
                booking.getId()
        );
    }

    @Test
    @DisplayName("second confirmPayment after success loses CAS and does not insert another outbox row")
    void samePaymentReplay_doesNotInsertSecondOutboxRow() {
        Booking booking = persistPaymentPendingBooking();
        UUID paymentId = UUID.randomUUID();
        LocalDateTime now = utcNow();

        assertThat(bookingTransactionService.confirmPayment(booking.getId(), paymentId, now)).isTrue();
        assertThat(bookingTransactionService.confirmPayment(booking.getId(), paymentId, now)).isFalse();

        Booking confirmed = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(confirmed.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        assertThat(countOutboxRows(booking.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("CAS lose leaves booking unchanged and writes no outbox row")
    void casLose_writesNoOutboxRow() {
        Booking booking = persistPaymentPendingBooking();
        booking.setStatus(BookingStatus.PENDING);
        bookingRepository.saveAndFlush(booking);

        UUID paymentId = UUID.randomUUID();
        LocalDateTime now = utcNow();

        boolean won = bookingTransactionService.confirmPayment(booking.getId(), paymentId, now);

        assertThat(won).isFalse();
        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(current.getPaymentId()).isNull();
        assertThat(countOutboxRows(booking.getId())).isZero();
    }

    @Test
    @DisplayName("ALREADY_EXISTS after CAS win rolls back CONFIRMED so booking and outbox stay consistent")
    void alreadyExistsAfterCasWin_rollsBackConfirmation() {
        Booking booking = persistPaymentPendingBooking();
        UUID paymentId = UUID.randomUUID();
        LocalDateTime now = utcNow();

        OutboxAppendRequest preInserted = new OutboxAppendRequest(
                UUID.randomUUID(),
                "BookingConfirmed",
                1,
                "booking-service",
                "BOOKING",
                booking.getId(),
                BookingOutboxEventFactory.deduplicationKey(booking.getId()),
                "booking.events.v1",
                booking.getId().toString(),
                """
                {"bookingId":"%s","userId":"%s","paymentId":"%s","confirmedAt":"2026-01-01T00:00:00Z"}
                """.formatted(booking.getId(), booking.getUserId(), paymentId),
                Instant.parse("2026-01-01T00:00:00Z")
        );

        OutboxAppendResult preInsertResult = txTemplate.execute(status ->
                outboxWriter.append(preInserted));
        assertThat(preInsertResult).isEqualTo(OutboxAppendResult.INSERTED);

        assertThatThrownBy(() ->
                bookingTransactionService.confirmPayment(booking.getId(), paymentId, now))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Outbox event already exists after confirmation CAS win");

        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus())
                .as("CAS update must roll back with the unexpected duplicate outbox")
                .isEqualTo(BookingStatus.PAYMENT_PENDING);
        assertThat(current.getPaymentId()).isNull();
        assertThat(current.getConfirmedAt()).isNull();
        assertThat(countOutboxRows(booking.getId())).isEqualTo(1);
    }

    private static LocalDateTime utcNow() {
        // PostgreSQL timestamps have microsecond precision; compare persisted values exactly.
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    private Booking persistPaymentPendingBooking() {
        LocalDateTime now = utcNow();
        Booking booking = Booking.builder()
                .userId(UUID.randomUUID())
                .flightId(UUID.randomUUID())
                .fareClassId(UUID.randomUUID())
                .status(BookingStatus.PAYMENT_PENDING)
                .expiresAt(now.plusMinutes(30))
                .passengerCount(1)
                .idempotencyKey("test-idem-" + UUID.randomUUID())
                .requestHash("a".repeat(64))
                .createdAt(now)
                .updatedAt(now)
                .build();
        return bookingRepository.saveAndFlush(booking);
    }

    private int countOutboxRows(UUID aggregateId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?",
                Integer.class,
                aggregateId
        );
        return count != null ? count : 0;
    }
}
