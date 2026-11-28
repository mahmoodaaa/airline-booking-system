package com.project.bookingservice.outbox;

import com.project.bookingservice.BookingServiceApplication;
import com.project.bookingservice.client.FlightClient;
import com.project.bookingservice.dto.response.BookingResponse;
import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.exception.BookingReconciliationException;
import com.project.bookingservice.exception.BookingStateException;
import com.project.bookingservice.exception.FlightReservationRejectedException;
import com.project.bookingservice.mapper.BookingMapper;
import com.project.bookingservice.outbox.event.PreparedBookingCancelledPayload;
import com.project.bookingservice.outbox.event.PreparedBookingExpiredPayload;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.outbox.writer.OutboxAppendResult;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import com.project.bookingservice.repository.BookingRepository;
import com.project.bookingservice.scheduler.BookingCleanupJob;
import com.project.bookingservice.service.BookingExpirationService;
import com.project.bookingservice.service.BookingService;
import com.project.bookingservice.service.BookingTransactionService;
import com.project.common.exception.ConflictException;
import com.project.common.exception.RecordNotFoundException;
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

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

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
import static org.mockito.Mockito.when;

/** Real PostgreSQL state and transactions; Flight and response mapping are test boundaries. */
@Testcontainers
@SpringBootTest(classes = BookingServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CompleteCancellationOutboxIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("booking_cancellation_test").withUsername("test").withPassword("test");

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
    @Autowired BookingService bookingService;
    @Autowired BookingTransactionService transactionService;
    @Autowired BookingExpirationService expirationService;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;
    @Autowired OutboxWriter outboxWriter;
    @Autowired PlatformTransactionManager txManager;

    @MockitoBean FlightClient flightClient;
    @MockitoBean BookingMapper bookingMapper;
    @MockitoBean BookingCleanupJob bookingCleanupJob;
    @MockitoSpyBean BookingOutboxEventFactory eventFactory;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM booking_passengers");
        jdbc.update("DELETE FROM bookings");
        // DTO/passenger mapping is outside this atomicity test; assertions read the real DB below.
        when(bookingMapper.toResponse(any(Booking.class))).thenAnswer(invocation -> {
            Booking booking = invocation.getArgument(0);
            return BookingResponse.builder().id(booking.getId()).userId(booking.getUserId())
                    .status(booking.getStatus()).build();
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulCancellation_commitsClaimBeforeReleaseAndOneEvent(boolean alreadyDue) {
        Booking booking = persistBooking(BookingStatus.PENDING,
                alreadyDue ? utcNow().minusMinutes(2) : utcNow().plusMinutes(15));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus())
                    .isEqualTo(BookingStatus.CANCELLING);
            assertThat(countEvents(booking.getId())).isZero();
            return null;
        }).when(flightClient).releaseSeats(any(), any(), anyInt());

        assertThat(bookingService.cancelBooking(booking.getId(), booking.getUserId()).getStatus())
                .isEqualTo(BookingStatus.CANCELLED);

        Booking cancelled = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(cancelled.getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        jdbc.query("SELECT * FROM outbox_events WHERE aggregate_id = ?", rs -> {
            assertThat(rs.getString("event_type")).isEqualTo("BookingCancelled");
            assertThat(rs.getInt("schema_version")).isEqualTo(1);
            assertThat(rs.getString("producer")).isEqualTo("booking-service");
            assertThat(rs.getString("aggregate_type")).isEqualTo("BOOKING");
            assertThat(rs.getString("deduplication_key")).isEqualTo("booking-cancelled:" + booking.getId());
            assertThat(rs.getString("topic")).isEqualTo("booking.events.v1");
            assertThat(rs.getString("message_key")).isEqualTo(booking.getId().toString());
            assertThat(rs.getString("status")).isEqualTo("PENDING");
            JsonNode payload = objectMapper.readTree(rs.getString("payload"));
            assertThat(payload.size()).isEqualTo(2);
            assertThat(payload.get("bookingId").asText()).isEqualTo(booking.getId().toString());
            assertThat(payload.get("userId").asText()).isEqualTo(booking.getUserId().toString());
            assertThat(rs.getObject("occurred_at", OffsetDateTime.class).toInstant())
                    .isEqualTo(cancelled.getUpdatedAt().toInstant(ZoneOffset.UTC));
        }, booking.getId());

        ArgumentCaptor<PreparedBookingCancelledPayload> prepared =
                ArgumentCaptor.forClass(PreparedBookingCancelledPayload.class);
        verify(eventFactory).bookingCancelled(any(Booking.class), prepared.capture());
        assertThat(bookingService.cancelBooking(booking.getId(), booking.getUserId()).getStatus())
                .isEqualTo(BookingStatus.CANCELLED);
        assertThat(transactionService.completeCancellation(booking.getId(), prepared.getValue())).isFalse();
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        verify(eventFactory, times(1)).prepareBookingCancelled(any());
        verify(eventFactory, times(1)).bookingCancelled(any(), any());
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
    }

    @ParameterizedTest
    @EnumSource(value = BookingStatus.class, names = {"PAYMENT_PENDING", "CONFIRMED", "EXPIRED", "CANCELLING"})
    void ineligibleState_isRejectedBeforePreparation(BookingStatus status) {
        Booking booking = persistBooking(status);
        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                .isInstanceOf(status == BookingStatus.CONFIRMED || status == BookingStatus.CANCELLING
                        ? ConflictException.class : BookingStateException.class);
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getVersion()).isEqualTo(booking.getVersion());
        assertThat(countEvents(booking.getId())).isZero();
        verify(eventFactory, never()).prepareBookingCancelled(any());
        verifyNoInteractions(flightClient);
    }

    @Test
    void wrongOwnerOrMissingBooking_cannotPrepareClaimOrRelease() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), UUID.randomUUID()))
                .isInstanceOf(RecordNotFoundException.class);
        assertThatThrownBy(() -> bookingService.cancelBooking(UUID.randomUUID(), booking.getUserId()))
                .isInstanceOf(RecordNotFoundException.class);
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(countEvents(booking.getId())).isZero();
        verify(eventFactory, never()).prepareBookingCancelled(any());
        verifyNoInteractions(flightClient);
    }

    @Test
    void serializationFailure_leavesBookingUnclaimedAndDoesNotRelease() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        doThrow(new IllegalStateException("Failed to serialize booking outbox payload"))
                .when(eventFactory).prepareBookingCancelled(any());
        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                .isInstanceOf(IllegalStateException.class);
        Booking current = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(current.getVersion()).isEqualTo(booking.getVersion());
        assertThat(countEvents(booking.getId())).isZero();
        verifyNoInteractions(flightClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rejected", "timeout"})
    void releaseFailure_leavesCancellingWithoutAnEventOrBlindRetry(String failure) {
        Booking booking = persistBooking(BookingStatus.PENDING);
        RuntimeException exception = failure.equals("rejected")
                ? new FlightReservationRejectedException("Release rejected", HttpStatus.CONFLICT)
                : new ServiceUnavailableException("Release timed out; outcome unknown");
        doThrow(exception).when(flightClient).releaseSeats(any(), any(), anyInt());
        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                .isInstanceOf(BookingReconciliationException.class);
        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                .isInstanceOf(ConflictException.class).hasMessageContaining("already in progress");
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(BookingStatus.CANCELLING);
        assertThat(countEvents(booking.getId())).isZero();
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
        verify(eventFactory, never()).bookingCancelled(any(), any());
    }

    @Test
    void finalCasLoss_doesNotBuildOrAppendAnEvent() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        PreparedBookingCancelledPayload prepared = eventFactory.prepareBookingCancelled(booking);
        assertThat(transactionService.completeCancellation(booking.getId(), prepared)).isFalse();
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(BookingStatus.PENDING);
        assertThat(countEvents(booking.getId())).isZero();
        verify(eventFactory, never()).bookingCancelled(any(), any());
    }

    @Test
    void outboxInsertFailureAfterRelease_rollsBackOnlyTerminalTransaction() {
        Booking booking = persistBooking(BookingStatus.PENDING);
        AtomicReference<Booking> committedClaim = new AtomicReference<>();
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            committedClaim.set(bookingRepository.findById(booking.getId()).orElseThrow());
            return null;
        }).when(flightClient).releaseSeats(any(), any(), anyInt());
        doAnswer(invocation -> {
            OutboxAppendRequest request = (OutboxAppendRequest) invocation.callRealMethod();
            return new OutboxAppendRequest(request.eventId(), request.eventType(), request.schemaVersion(),
                    request.producer(), request.aggregateType(), request.aggregateId(), request.deduplicationKey(),
                    request.topic(), request.messageKey(), "[]", request.occurredAt());
        }).when(eventFactory).bookingCancelled(any(), any());

        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_outbox_payload_object");
        assertThat(committedClaim.get()).isNotNull();
        assertCancellationRolledBack(committedClaim.get());
        assertThat(countEvents(booking.getId())).isZero();
        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                .isInstanceOf(ConflictException.class);
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
    }

    @Test
    void deduplicationConflictAfterCasWin_rollsBackTerminalState() {
        Booking booking = persistBooking(BookingStatus.CANCELLING);
        PreparedBookingCancelledPayload prepared = eventFactory.prepareBookingCancelled(booking);
        OutboxAppendRequest existing = new OutboxAppendRequest(
                UUID.randomUUID(), "BookingCancelled", 1, "booking-service", "BOOKING", booking.getId(),
                BookingOutboxEventFactory.cancellationDeduplicationKey(booking.getId()), "booking.events.v1",
                booking.getId().toString(), prepared.payloadJson(), booking.getUpdatedAt().toInstant(ZoneOffset.UTC));
        OutboxAppendResult inserted = new TransactionTemplate(txManager).execute(status -> outboxWriter.append(existing));
        assertThat(inserted).isEqualTo(OutboxAppendResult.INSERTED);
        assertThatThrownBy(() -> transactionService.completeCancellation(booking.getId(), prepared))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Outbox event already exists after cancellation CAS win");
        assertCancellationRolledBack(booking);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bookingId", "userId"})
    void preparedIdentityMismatch_rollsBackTerminalState(String field) {
        Booking booking = persistBooking(BookingStatus.CANCELLING);
        Booking mismatched = Booking.builder()
                .id(field.equals("bookingId") ? UUID.randomUUID() : booking.getId())
                .userId(field.equals("userId") ? UUID.randomUUID() : booking.getUserId()).build();
        PreparedBookingCancelledPayload prepared = eventFactory.prepareBookingCancelled(mismatched);
        assertThatThrownBy(() -> transactionService.completeCancellation(booking.getId(), prepared))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not match final Booking snapshot");
        assertCancellationRolledBack(booking);
        assertThat(countEvents(booking.getId())).isZero();
    }

    @Test
    void concurrentCompletion_hasOneCasWinnerAndOneEvent() throws Exception {
        Booking booking = persistBooking(BookingStatus.CANCELLING);
        PreparedBookingCancelledPayload prepared = eventFactory.prepareBookingCancelled(booking);
        assertThat(race(() -> transactionService.completeCancellation(booking.getId(), prepared),
                () -> transactionService.completeCancellation(booking.getId(), prepared)))
                .containsExactlyInAnyOrder(true, false);
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        verify(eventFactory, times(1)).bookingCancelled(any(), any());
    }

    @Test
    void concurrentCancellationRequests_releaseOnceAndCommitOneEvent() throws Exception {
        Booking booking = persistBooking(BookingStatus.PENDING);
        Callable<BookingStatus> cancel = () -> {
            try {
                return bookingService.cancelBooking(booking.getId(), booking.getUserId()).getStatus();
            } catch (ConflictException exception) {
                assertThat(exception).hasMessageContaining("already in progress");
                return BookingStatus.CANCELLING;
            }
        };
        List<BookingStatus> results = race(cancel, cancel);
        assertThat(results).contains(BookingStatus.CANCELLED);
        assertThat(results).allMatch(status -> status == BookingStatus.CANCELLED || status == BookingStatus.CANCELLING);
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationVsExpiry_claimLoserDoesNotReleaseOrAppend(boolean expiryWins) {
        Booking booking = persistBooking(BookingStatus.PENDING);
        if (expiryWins) {
            doAnswer(invocation -> {
                PreparedBookingCancelledPayload prepared = (PreparedBookingCancelledPayload) invocation.callRealMethod();
                expirationService.expireDueBookings();
                return prepared;
            }).when(eventFactory).prepareBookingCancelled(any());
            assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                    .isInstanceOf(BookingStateException.class);
        } else {
            doAnswer(invocation -> {
                PreparedBookingExpiredPayload prepared = (PreparedBookingExpiredPayload) invocation.callRealMethod();
                bookingService.cancelBooking(booking.getId(), booking.getUserId());
                return prepared;
            }).when(eventFactory).prepareBookingExpired(any());
            expirationService.expireDueBookings();
        }
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus())
                .isEqualTo(expiryWins ? BookingStatus.EXPIRED : BookingStatus.CANCELLED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        assertThat(eventType(booking.getId())).isEqualTo(expiryWins ? "BookingExpired" : "BookingCancelled");
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
    }

    @Test
    void concurrentCancellationVsExpiry_hasOneTerminalEventAndOneRelease() throws Exception {
        Booking booking = persistBooking(BookingStatus.PENDING);
        race(() -> {
            try {
                bookingService.cancelBooking(booking.getId(), booking.getUserId());
                return true;
            } catch (BookingStateException exception) {
                return false;
            }
        }, () -> {
            expirationService.expireDueBookings();
            return false;
        });
        BookingStatus status = bookingRepository.findById(booking.getId()).orElseThrow().getStatus();
        assertThat(status).isIn(BookingStatus.CANCELLED, BookingStatus.EXPIRED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
        assertThat(eventType(booking.getId())).isEqualTo(status == BookingStatus.CANCELLED ? "BookingCancelled" : "BookingExpired");
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
    }

    @Test
    void paymentWindowWins_cancellationCannotClaimOrRelease() {
        Booking booking = persistBooking(BookingStatus.PENDING, utcNow().plusMinutes(15));
        doAnswer(invocation -> {
            PreparedBookingCancelledPayload prepared = (PreparedBookingCancelledPayload) invocation.callRealMethod();
            assertThat(transactionService.startPaymentWindow(booking.getId(), booking.getUserId(),
                    utcNow().plusMinutes(45), utcNow())).isTrue();
            return prepared;
        }).when(eventFactory).prepareBookingCancelled(any());
        assertThatThrownBy(() -> bookingService.cancelBooking(booking.getId(), booking.getUserId()))
                .isInstanceOf(BookingStateException.class);
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(BookingStatus.PAYMENT_PENDING);
        assertThat(countEvents(booking.getId())).isZero();
        verifyNoInteractions(flightClient);
    }

    @Test
    void cancellationClaimWins_paymentWindowCannotStart() {
        Booking booking = persistBooking(BookingStatus.PENDING, utcNow().plusMinutes(15));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(transactionService.startPaymentWindow(booking.getId(), booking.getUserId(),
                    utcNow().plusMinutes(45), utcNow())).isFalse();
            return null;
        }).when(flightClient).releaseSeats(any(), any(), anyInt());
        bookingService.cancelBooking(booking.getId(), booking.getUserId());
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus()).isEqualTo(BookingStatus.CANCELLED);
        assertThat(countEvents(booking.getId())).isEqualTo(1);
    }

    private <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var firstResult = workers.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return first.call();
            });
            var secondResult = workers.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                return second.call();
            });
            start.countDown();
            return List.of(firstResult.get(10, TimeUnit.SECONDS), secondResult.get(10, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
    }

    private void assertCancellationRolledBack(Booking before) {
        Booking current = bookingRepository.findById(before.getId()).orElseThrow();
        assertThat(current.getStatus()).isEqualTo(BookingStatus.CANCELLING);
        assertThat(current.getVersion()).isEqualTo(before.getVersion());
        assertThat(current.getUpdatedAt()).isEqualTo(before.getUpdatedAt());
    }

    private Booking persistBooking(BookingStatus status) {
        return persistBooking(status, utcNow().minusMinutes(2));
    }

    private Booking persistBooking(BookingStatus status, LocalDateTime deadline) {
        Booking booking = bookingRepository.saveAndFlush(Booking.builder()
                .userId(UUID.randomUUID()).flightId(UUID.randomUUID()).fareClassId(UUID.randomUUID())
                .status(status).expiresAt(deadline).passengerCount(1)
                .idempotencyKey("cancel-test-" + UUID.randomUUID()).requestHash("a".repeat(64)).build());
        return bookingRepository.findById(booking.getId()).orElseThrow();
    }

    private int countEvents(UUID bookingId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?", Integer.class, bookingId);
    }

    private String eventType(UUID bookingId) {
        return jdbc.queryForObject("SELECT event_type FROM outbox_events WHERE aggregate_id = ?", String.class, bookingId);
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
