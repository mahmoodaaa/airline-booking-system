package com.project.bookingservice.service;

import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.event.PreparedBookingExpiredPayload;
import com.project.bookingservice.outbox.event.PreparedBookingCancelledPayload;

import java.time.LocalDateTime;
import java.util.UUID;

public interface BookingTransactionService {

    /**
     * Persists the initial IN_PROGRESS claim in its own committed TX.
     * After this returns, the idempotency row exists in the DB —
     * any concurrent duplicate will hit the unique constraint.
     */
    Booking createClaim(Booking booking);

    /**
     * Persists the finalized PENDING booking (with snapshot + passengers)
     * in its own committed TX.
     */
    Booking finalizeBooking(Booking booking);

    /**
     * Deletes the IN_PROGRESS claim if the reserve step fails.
     * Compensation — must be its own TX so it commits independently.
     */
    void deleteClaim(UUID bookingId);

    /**
     * Atomic state transition: UPDATE WHERE status = expectedStatus.
     * Returns true if exactly one row was updated (we "own" the transition).
     * CONFIRMED, EXPIRED and CANCELLED require their dedicated semantic methods.
     */
    boolean transitionStatus(UUID bookingId, BookingStatus expectedStatus, BookingStatus newStatus);

    /**
     * Atomically confirms a financially successful payment and appends
     * {@code BookingConfirmed} to the outbox in the same transaction.
     * <p>
     * Rules:
     * - current status must be PAYMENT_PENDING
     * - effective expiresAt must still be > now
     * - paymentId is still null
     * - sets paymentId + confirmedAt
     * - CAS win + outbox insert commit together; unexpected duplicate outbox
     *   after a CAS win rolls the transaction back
     */
    boolean confirmPayment(UUID bookingId, UUID paymentId, LocalDateTime now);

    /**
     * After successful Flight release, atomically transitions EXPIRING -> EXPIRED
     * and appends BookingExpired using the payload serialized before the claim.
     * A payload mismatch or outbox failure rolls back the final transition.
     */
    boolean completeExpiry(UUID bookingId, PreparedBookingExpiredPayload preparedPayload);

    /**
     * After successful Flight release, atomically transitions CANCELLING -> CANCELLED
     * and appends BookingCancelled using the payload serialized before the claim.
     * A payload mismatch or outbox failure rolls back the final transition.
     */
    boolean completeCancellation(UUID bookingId, PreparedBookingCancelledPayload preparedPayload);

    /**
     * Atomically starts the protected payment window.
     * <p>
     * PENDING -> PAYMENT_PENDING
     * <p>
     * Rules:
     * - booking belongs to userId
     * - status is PENDING
     * - current expiresAt > now
     * - replaces expiresAt with newExpiresAt exactly once
     * <p>
     * Already PAYMENT_PENDING is handled by BookingService
     * as an idempotent replay and MUST NOT extend expiresAt.
     */
    boolean startPaymentWindow(UUID bookingId, UUID userId, LocalDateTime newExpiresAt, LocalDateTime now);



}
