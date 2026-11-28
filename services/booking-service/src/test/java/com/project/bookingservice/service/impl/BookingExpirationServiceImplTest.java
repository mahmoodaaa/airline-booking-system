package com.project.bookingservice.service.impl;

import com.project.bookingservice.client.FlightClient;
import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.BookingOutboxEventFactory;
import com.project.bookingservice.outbox.event.PreparedBookingExpiredPayload;
import com.project.bookingservice.repository.BookingRepository;
import com.project.bookingservice.service.BookingTransactionService;
import com.project.common.exception.ServiceUnavailableException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for BookingExpirationServiceImpl.
 *
 * Verifies the scheduler's expiry logic:
 *  - PENDING / PAYMENT_PENDING → EXPIRING → EXPIRED (happy path)
 *  - Skip if transition already taken (cancel/confirm won the race)
 *  - Leave in EXPIRING if release fails (manual reconciliation)
 *  - Error in one booking does not stop processing others
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BookingExpirationServiceImpl Unit Tests")
class BookingExpirationServiceImplTest {

    @Mock BookingRepository bookingRepository;
    @Mock BookingTransactionService bookingTransactionService;
    @Mock FlightClient flightClient;
    @Spy BookingOutboxEventFactory bookingOutboxEventFactory =
            new BookingOutboxEventFactory(new ObjectMapper(), "booking-service");

    @InjectMocks BookingExpirationServiceImpl expirationService;

    static final UUID BOOKING_ID    = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee");
    static final UUID USER_ID       = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    static final UUID FLIGHT_ID     = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    static final UUID FARE_CLASS_ID = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    private Booking aBooking(BookingStatus status) {
        return Booking.builder()
                .id(BOOKING_ID)
                .userId(USER_ID)
                .flightId(FLIGHT_ID)
                .fareClassId(FARE_CLASS_ID)
                .status(status)
                .passengerCount(2)
                .expiresAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5))
                .build();
    }

    @Test
    @DisplayName("happy path — PENDING → EXPIRING → release → EXPIRED")
    void whenPendingBookingExpired_shouldTransitionToExpired() {
        Booking booking = aBooking(BookingStatus.PENDING);

        when(bookingRepository.findDueBookings(
                any(LocalDateTime.class), any(PageRequest.class)))
                .thenReturn(List.of(booking));
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        doNothing().when(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
        when(bookingTransactionService.completeExpiry(eq(BOOKING_ID), any(PreparedBookingExpiredPayload.class)))
                .thenReturn(true);

        expirationService.expireDueBookings();

        var order = inOrder(bookingOutboxEventFactory, bookingTransactionService, flightClient);
        order.verify(bookingOutboxEventFactory).prepareBookingExpired(booking);
        order.verify(bookingTransactionService).transitionStatus(
                BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING);
        order.verify(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
        order.verify(bookingTransactionService).completeExpiry(eq(BOOKING_ID), argThat(prepared ->
                prepared.payload().bookingId().equals(BOOKING_ID)
                        && prepared.payload().userId().equals(USER_ID)
                        && prepared.payload().expiresAt().equals(booking.getExpiresAt().toInstant(ZoneOffset.UTC))));
    }

    @Test
    @DisplayName("happy path — PAYMENT_PENDING → EXPIRING → release → EXPIRED")
    void whenPaymentPendingBookingExpired_shouldTransitionToExpired() {
        Booking booking = aBooking(BookingStatus.PAYMENT_PENDING);

        when(bookingRepository.findDueBookings(
                any(LocalDateTime.class), any(PageRequest.class)))
                .thenReturn(List.of(booking));
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PAYMENT_PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        doNothing().when(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
        when(bookingTransactionService.completeExpiry(eq(BOOKING_ID), any(PreparedBookingExpiredPayload.class)))
                .thenReturn(true);

        expirationService.expireDueBookings();

        var order = inOrder(bookingOutboxEventFactory, bookingTransactionService, flightClient);
        order.verify(bookingOutboxEventFactory).prepareBookingExpired(booking);
        order.verify(bookingTransactionService).transitionStatus(
                BOOKING_ID, BookingStatus.PAYMENT_PENDING, BookingStatus.EXPIRING);
        order.verify(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
        order.verify(bookingTransactionService).completeExpiry(eq(BOOKING_ID), any(PreparedBookingExpiredPayload.class));
    }

    @Test
    @DisplayName("another transition won the race → skip expiry (no release, no EXPIRING transition)")
    void whenConcurrentTransitionAlreadyWon_shouldSkipWithoutRelease() {
        Booking booking = aBooking(BookingStatus.PENDING);

        when(bookingRepository.findDueBookings(
                any(), any()))
                .thenReturn(List.of(booking));
        // CAS failed
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING))
                .thenReturn(false);

        expirationService.expireDueBookings();

        verify(flightClient, never()).releaseSeats(any(), any(), anyInt());
        verify(bookingTransactionService, never()).completeExpiry(any(), any());
    }

    @Test
    @DisplayName("release fails during expiry → leave in EXPIRING state (manual reconciliation), EXPIRED NOT set")
    void whenReleaseFails_shouldLeaveInExpiringState() {
        Booking booking = aBooking(BookingStatus.PAYMENT_PENDING);

        when(bookingRepository.findDueBookings(
                any(), any()))
                .thenReturn(List.of(booking));
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PAYMENT_PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        doThrow(new RuntimeException("flight service down"))
                .when(flightClient).releaseSeats(any(), any(), anyInt());

        expirationService.expireDueBookings();

        // Must NOT transition to EXPIRED — leave in EXPIRING for manual reconciliation
        verify(bookingTransactionService, never()).completeExpiry(any(), any());
        verify(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
    }

    @Test
    @DisplayName("error in one booking → other bookings in same batch still processed")
    void whenOneBookingFails_shouldContinueProcessingOthers() {
        UUID bookingId2 = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
        Booking failing = aBooking(BookingStatus.PENDING);
        Booking other = Booking.builder()
                .id(bookingId2)
                .userId(USER_ID)
                .flightId(FLIGHT_ID)
                .fareClassId(FARE_CLASS_ID)
                .status(BookingStatus.PAYMENT_PENDING)
                .passengerCount(1)
                .expiresAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1))
                .build();

        when(bookingRepository.findDueBookings(
                any(), any()))
                .thenReturn(List.of(failing, other));

        // First booking: transition OK, but release throws
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        doThrow(new RuntimeException("flight down for first"))
                .when(flightClient).releaseSeats(eq(FLIGHT_ID), eq(FARE_CLASS_ID), eq(2));

        // Second booking: happy path
        when(bookingTransactionService.transitionStatus(bookingId2, BookingStatus.PAYMENT_PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        doNothing().when(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 1);
        when(bookingTransactionService.completeExpiry(eq(bookingId2), any(PreparedBookingExpiredPayload.class)))
                .thenReturn(true);

        expirationService.expireDueBookings();

        // Second booking was processed successfully despite first failing
        verify(bookingTransactionService)
                .completeExpiry(eq(bookingId2), any(PreparedBookingExpiredPayload.class));
    }

    @Test
    void whenPayloadSerializationFails_shouldNotClaimOrRelease() {
        Booking booking = aBooking(BookingStatus.PENDING);
        when(bookingRepository.findDueBookings(any(), any())).thenReturn(List.of(booking));
        doThrow(new IllegalStateException("Failed to serialize booking outbox payload"))
                .when(bookingOutboxEventFactory).prepareBookingExpired(booking);

        expirationService.expireDueBookings();

        verifyNoInteractions(bookingTransactionService, flightClient);
    }

    @Test
    void whenReleaseTimesOut_shouldNotCompleteOrRetryRelease() {
        Booking booking = aBooking(BookingStatus.PENDING);
        when(bookingRepository.findDueBookings(any(), any())).thenReturn(List.of(booking));
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        doThrow(new ServiceUnavailableException("Flight release timed out"))
                .when(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);

        expirationService.expireDueBookings();

        verify(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
        verify(bookingTransactionService, never()).completeExpiry(any(), any());
    }

    @Test
    void whenFinalCasLoses_shouldNotRetryRelease() {
        Booking booking = aBooking(BookingStatus.PENDING);
        when(bookingRepository.findDueBookings(any(), any())).thenReturn(List.of(booking));
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        when(bookingTransactionService.completeExpiry(eq(BOOKING_ID), any(PreparedBookingExpiredPayload.class)))
                .thenReturn(false);

        expirationService.expireDueBookings();

        var order = inOrder(flightClient, bookingTransactionService);
        order.verify(bookingTransactionService).transitionStatus(
                BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING);
        order.verify(flightClient).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
        order.verify(bookingTransactionService).completeExpiry(eq(BOOKING_ID), any(PreparedBookingExpiredPayload.class));
        verify(flightClient, times(1)).releaseSeats(any(), any(), anyInt());
    }

    @Test
    void whenCompletionThrowsAfterRelease_shouldNotRetryRelease() {
        Booking booking = aBooking(BookingStatus.PENDING);
        when(bookingRepository.findDueBookings(any(), any())).thenReturn(List.of(booking));
        when(bookingTransactionService.transitionStatus(BOOKING_ID, BookingStatus.PENDING, BookingStatus.EXPIRING))
                .thenReturn(true);
        when(bookingTransactionService.completeExpiry(eq(BOOKING_ID), any(PreparedBookingExpiredPayload.class)))
                .thenThrow(new IllegalStateException("Outbox insert failed"));

        expirationService.expireDueBookings();

        verify(flightClient, times(1)).releaseSeats(FLIGHT_ID, FARE_CLASS_ID, 2);
        verify(bookingTransactionService, times(1))
                .completeExpiry(eq(BOOKING_ID), any(PreparedBookingExpiredPayload.class));
    }

    @Test
    @DisplayName("no expired bookings → no releases, no transitions")
    void whenNoExpiredBookings_shouldDoNothing() {
        when(bookingRepository.findDueBookings(
                any(), any()))
                .thenReturn(List.of());

        expirationService.expireDueBookings();

        verifyNoInteractions(bookingOutboxEventFactory, bookingTransactionService, flightClient);
    }
}
