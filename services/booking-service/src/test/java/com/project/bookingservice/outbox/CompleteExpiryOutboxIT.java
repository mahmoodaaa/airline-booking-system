package com.project.bookingservice.outbox;

import com.project.bookingservice.BookingServiceApplication;
import com.project.bookingservice.client.FlightClient;
import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.exception.FlightReservationRejectedException;
import com.project.bookingservice.outbox.event.PreparedBookingExpiredPayload;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.outbox.writer.OutboxAppendResult;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import com.project.bookingservice.repository.BookingRepository;
import com.project.bookingservice.scheduler.BookingCleanupJob;
import com.project.bookingservice.service.BookingExpirationService;
import com.project.bookingservice.service.BookingTransactionService;
import com.project.common.exception.ServiceUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Real PostgreSQL transactions with only the remote Flight boundary mocked. */
@Testcontainers
@SpringBootTest(classes = BookingServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CompleteExpiryOutboxIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("booking_expiry_test")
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

    @Autowired BookingRepository bookingRepository;
    @Autowired BookingTransactionService transactionService;
    @Autowired BookingExpirationService expirationService;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;
    @Autowired OutboxWriter outboxWriter;
    @Autowired PlatformTransactionManager txManager;

    @MockitoBean FlightClient flightClient;
    @MockitoBean BookingCleanupJob bookingCleanupJob;
    @MockitoSpyBean BookingOutboxEventFactory eventFactory;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM booking_passengers");
        jdbc.update("DELETE FROM bookings");
    }

    @ParameterizedTest
    @EnumSource(value = BookingStatus.class, names = {"PENDING", "PAYMENT_PENDING"})
    void successfulExpiry_commitsClaimBeforeReleaseAndOneFinalEvent(BookingStatus initialStatus) {
        Booking booking = persistBooking(initialStatus);
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            Booking claimed = bookingRepository.findById(booking.getId()).orElseThrow();
            assertThat(claimed.getStatus()).isEqualTo(BookingStatus.EXPIRING);
            assertThat(claimed.getExpiresAt()).isEqualTo(booking.getExpiresAt());
            assertThat(countEvents(booking.getId())).isZero();
            return null;
        }).when(flightClient).releaseSeats(booking.getFlightId(), booking.getFareClassId(), 1);

        expirationService.expireDueBookings();

        Booking expired = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(expired.getStatus()).isEqualTo(BookingStatus.EXPIRED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        jdbc.query("SELECT * FROM outbox_events WHERE aggregate_id = ?", rs -> {
            assertThat(rs.getString("event_type")).isEqualTo("BookingExpired");
            assertThat(rs.getInt("schema_version")).isEqualTo(1);
            assertThat(rs.getString("producer")).isEqualTo("booking-service");
            assertThat(rs.getString("aggregate_type")).isEqualTo("BOOKING");
            assertThat(rs.getString("deduplication_key")).isEqualTo("booking-expired:" + booking.getId());
            assertThat(rs.getString("topic")).isEqualTo("booking.events.v1");
            assertThat(rs.getString("message_key")).isEqualTo(booking.getId().toString());
            assertThat(rs.getString("status")).isEqualTo("PENDING");
            JsonNode payload = objectMapper.readTree(rs.getString("payload"));
            assertThat(payload.size()).isEqualTo(3);
            assertThat(payload.get("bookingId").asText()).isEqualTo(booking.getId().toString());
            assertThat(payload.get("userId").asText()).isEqualTo(booking.getUserId().toString());
            Instant deadline = booking.getExpiresAt().toInstant(ZoneOffset.UTC);
            assertThat(Instant.parse(payload.get("expiresAt").asText())).isEqualTo(deadline);
            assertThat(rs.getObject("occurred_at", OffsetDateTime.class).toInstant())
                    .isEqualTo(expired.getUpdatedAt().toInstant(ZoneOffset.UTC))
                    .isNotEqualTo(deadline);
        }, booking.getId());

        ArgumentCaptor<PreparedBookingExpiredPayload> prepared =
                ArgumentCaptor.forClass(PreparedBookingExpiredPayload.class);
        verify(eventFactory).bookingExpired(any(Booking.class), prepared.capture());
        assertThat(transactionService.completeExpiry(booking.getId(), prepared.getValue())).isFalse();
        expirationService.expireDueBookings();
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        verify(eventFactory, times(1)).bookingExpired(any(), any());
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
    }

    @Test
    void paymentWindowWins_stalePendingCandidateCannotClaimOrRelease() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        LocalDateTime newDeadline = utcNow().plusMinutes(45);
        doAnswer(invocation -> {
            PreparedBookingExpiredPayload prepared = (PreparedBookingExpiredPayload) invocation.callRealMethod();
            // Interleave an in-flight first start-payment using its pre-deadline request timestamp.
            assertThat(transactionService.startPaymentWindow(booking.getId(), booking.getUserId(),
                    newDeadline, booking.getExpiresAt().minusSeconds(1))).isTrue();
            return prepared;
        }).when(eventFactory).prepareBookingExpired(any(Booking.class));

        expirationService.expireDueBookings();

        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.PAYMENT_PENDING);
        assertThat(current.getExpiresAt()).isEqualTo(newDeadline);
        assertThat(countEvents(booking.getId())).isZero();
        verifyNoInteractions(flightClient);
        verify(eventFactory, never()).bookingExpired(any(), any());
    }

    @Test
    void expiryClaimWins_firstPaymentWindowCannotReplacePreparedDeadline() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        PreparedBookingExpiredPayload prepared = eventFactory.prepareBookingExpired(booking);

        assertThat(transactionService.transitionStatus(
                booking.getId(), BookingStatus.PENDING, BookingStatus.EXPIRING)).isTrue();
        assertThat(transactionService.startPaymentWindow(booking.getId(), booking.getUserId(),
                utcNow().plusMinutes(45), booking.getExpiresAt().minusSeconds(1))).isFalse();

        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.EXPIRING);
        assertThat(current.getExpiresAt().toInstant(ZoneOffset.UTC)).isEqualTo(prepared.payload().expiresAt());
        assertThat(countEvents(booking.getId())).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"rejected", "timeout"})
    void releaseFailure_leavesCommittedExpiringWithoutAnEventOrBlindRetry(String failure) {
        Booking booking = persistBooking(BookingStatus.PAYMENT_PENDING);
        RuntimeException exception = failure.equals("rejected")
                ? new FlightReservationRejectedException("Release rejected", HttpStatus.CONFLICT)
                : new ServiceUnavailableException("Release timed out; outcome unknown");
        doThrow(exception).when(flightClient).releaseSeats(any(), any(), anyInt());

        expirationService.expireDueBookings();
        expirationService.expireDueBookings();

        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus())
                .isEqualTo(BookingStatus.EXPIRING);
        assertThat(countEvents(booking.getId())).isZero();
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
        verify(eventFactory, never()).bookingExpired(any(), any());
    }

    @Test
    void serializationFailureBeforeClaim_leavesBookingUnchangedAndDoesNotRelease() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        doThrow(new IllegalStateException("Failed to serialize booking outbox payload"))
                .when(eventFactory).prepareBookingExpired(any(Booking.class));

        expirationService.expireDueBookings();

        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(current.getVersion()).isEqualTo(booking.getVersion());
        assertThat(countEvents(booking.getId())).isZero();
        verifyNoInteractions(flightClient);
    }

    @Test
    void finalCasLoss_doesNotBuildOrAppendAnEvent() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        PreparedBookingExpiredPayload prepared = eventFactory.prepareBookingExpired(booking);

        assertThat(transactionService.completeExpiry(booking.getId(), prepared)).isFalse();

        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus())
                .isEqualTo(BookingStatus.PENDING);
        assertThat(countEvents(booking.getId())).isZero();
        verify(eventFactory, never()).bookingExpired(any(), any());
    }

    @Test
    void outboxInsertFailure_rollsBackTerminalStateAndTimestamp() {
        Booking booking = persistBooking(BookingStatus.EXPIRING);
        PreparedBookingExpiredPayload prepared = eventFactory.prepareBookingExpired(booking);
        doAnswer(invocation -> {
            OutboxAppendRequest request = (OutboxAppendRequest) invocation.callRealMethod();
            // Exercise a real PostgreSQL CHECK failure through the real OutboxWriter.
            return new OutboxAppendRequest(request.eventId(), request.eventType(), request.schemaVersion(),
                    request.producer(), request.aggregateType(), request.aggregateId(), request.deduplicationKey(),
                    request.topic(), request.messageKey(), "[]", request.occurredAt());
        }).when(eventFactory).bookingExpired(any(Booking.class), any(PreparedBookingExpiredPayload.class));

        assertThatThrownBy(() -> transactionService.completeExpiry(booking.getId(), prepared))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_outbox_payload_object");

        assertExpiryRolledBack(booking);
        assertThat(countEvents(booking.getId())).isZero();
    }

    @Test
    void deduplicationConflictAfterCasWin_rollsBackTerminalState() {
        Booking booking = persistBooking(BookingStatus.EXPIRING);
        PreparedBookingExpiredPayload prepared = eventFactory.prepareBookingExpired(booking);
        OutboxAppendRequest existing = new OutboxAppendRequest(
                UUID.randomUUID(), "BookingExpired", 1, "booking-service", "BOOKING", booking.getId(),
                BookingOutboxEventFactory.expiryDeduplicationKey(booking.getId()), "booking.events.v1",
                booking.getId().toString(), prepared.payloadJson(), booking.getUpdatedAt().toInstant(ZoneOffset.UTC));
        OutboxAppendResult inserted = new TransactionTemplate(txManager)
                .execute(status -> outboxWriter.append(existing));
        assertThat(inserted).isEqualTo(OutboxAppendResult.INSERTED);

        assertThatThrownBy(() -> transactionService.completeExpiry(booking.getId(), prepared))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Outbox event already exists after expiry CAS win");

        assertExpiryRolledBack(booking);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bookingId", "userId", "expiresAt"})
    void preparedPayloadMismatch_rollsBackTerminalState(String changedField) {
        Booking booking = persistBooking(BookingStatus.EXPIRING);
        Booking mismatched = Booking.builder().id(booking.getId()).userId(booking.getUserId())
                .expiresAt(booking.getExpiresAt()).build();
        switch (changedField) {
            case "bookingId" -> mismatched.setId(UUID.randomUUID());
            case "userId" -> mismatched.setUserId(UUID.randomUUID());
            case "expiresAt" -> mismatched.setExpiresAt(booking.getExpiresAt().plusMinutes(1));
            default -> throw new IllegalArgumentException(changedField);
        }
        PreparedBookingExpiredPayload prepared = eventFactory.prepareBookingExpired(mismatched);

        assertThatThrownBy(() -> transactionService.completeExpiry(booking.getId(), prepared))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not match final Booking snapshot");

        assertExpiryRolledBack(booking);
        assertThat(countEvents(booking.getId())).isZero();
    }

    @Test
    void concurrentCompletion_hasOneCasWinnerAndOneEvent() throws Exception {
        Booking booking = persistBooking(BookingStatus.EXPIRING);
        PreparedBookingExpiredPayload prepared = eventFactory.prepareBookingExpired(booking);
        CountDownLatch start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return transactionService.completeExpiry(booking.getId(), prepared);
            });
            var second = workers.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return transactionService.completeExpiry(booking.getId(), prepared);
            });
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS) ^ second.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            workers.shutdownNow();
        }
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus())
                .isEqualTo(BookingStatus.EXPIRED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        verify(eventFactory, times(1)).bookingExpired(any(), any());
    }

    private void assertExpiryRolledBack(Booking before) {
        Booking current = bookingRepository.findById(before.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.EXPIRING);
        assertThat(current.getVersion()).isEqualTo(before.getVersion());
        assertThat(current.getUpdatedAt()).isEqualTo(before.getUpdatedAt());
        assertThat(current.getExpiresAt()).isEqualTo(before.getExpiresAt());
    }

    private Booking persistBooking(BookingStatus status) {
        Booking booking = bookingRepository.saveAndFlush(Booking.builder()
                .userId(UUID.randomUUID()).flightId(UUID.randomUUID()).fareClassId(UUID.randomUUID())
                .status(status).expiresAt(utcNow().minusMinutes(2)).passengerCount(1)
                .idempotencyKey("expiry-test-" + UUID.randomUUID()).requestHash("a".repeat(64)).build());
        return bookingRepository.findById(booking.getId()).orElseThrow();
    }

    private int countEvents(UUID bookingId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, bookingId);
        return count == null ? 0 : count;
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
