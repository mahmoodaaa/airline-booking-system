package com.project.bookingservice.outbox;

import com.project.bookingservice.BookingServiceApplication;
import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.repository.BookingRepository;
import com.project.bookingservice.service.BookingTransactionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Proves that serialization and PostgreSQL outbox insert failures after a confirmation
 * CAS win roll back the {@code REQUIRES_NEW} transaction: Booking stays
 * {@code PAYMENT_PENDING} and no outbox row is committed.
 *
 * <p>The factory is replaced so the Spring transactional proxy around
 * {@code confirmPayment} remains in place. Constructing the service implementation
 * manually would drop {@code @Transactional} and invalidate the test.
 */
@Testcontainers
@SpringBootTest(
        classes = BookingServiceApplication.class,
        webEnvironment = WebEnvironment.NONE
)
class ConfirmPaymentOutboxSerializationIT {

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

    @MockitoBean
    BookingOutboxEventFactory bookingOutboxEventFactory;

    @Autowired BookingTransactionService bookingTransactionService;
    @Autowired BookingRepository bookingRepository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM booking_passengers");
        jdbc.update("DELETE FROM bookings");
    }

    @Test
    @DisplayName("serialization failure after CAS win rolls back CONFIRMED and writes no outbox row")
    void serializationFailure_rollsBackConfirmation() {
        when(bookingOutboxEventFactory.bookingConfirmed(any(Booking.class)))
                .thenThrow(new IllegalStateException("Failed to serialize booking outbox payload"));

        Booking booking = persistPaymentPendingBooking();
        UUID paymentId = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        assertThatThrownBy(() ->
                bookingTransactionService.confirmPayment(booking.getId(), paymentId, now))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Failed to serialize booking outbox payload");

        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.PAYMENT_PENDING);
        assertThat(current.getPaymentId()).isNull();
        assertThat(current.getConfirmedAt()).isNull();
        assertThat(countOutboxRows(booking.getId())).isZero();
    }

    @Test
    @DisplayName("PostgreSQL outbox insert failure rolls back CONFIRMED and commits no event")
    void outboxInsertFailure_rollsBackConfirmation() {
        Booking booking = persistPaymentPendingBooking();
        UUID paymentId = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        // The real writer must hit PostgreSQL's existing payload-object CHECK constraint.
        when(bookingOutboxEventFactory.bookingConfirmed(any(Booking.class)))
                .thenReturn(new OutboxAppendRequest(
                        UUID.randomUUID(), "BookingConfirmed", 1, "booking-service",
                        "BOOKING", booking.getId(),
                        BookingOutboxEventFactory.deduplicationKey(booking.getId()),
                        "booking.events.v1", booking.getId().toString(),
                        "[]", now.toInstant(ZoneOffset.UTC)
                ));

        assertThatThrownBy(() ->
                bookingTransactionService.confirmPayment(booking.getId(), paymentId, now))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_outbox_payload_object");

        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.PAYMENT_PENDING);
        assertThat(current.getPaymentId()).isNull();
        assertThat(current.getConfirmedAt()).isNull();
        assertThat(countOutboxRows(booking.getId())).isZero();
    }

    private Booking persistPaymentPendingBooking() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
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
