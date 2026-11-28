package com.project.bookingservice.service.impl;

import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.BookingOutboxEventFactory;
import com.project.bookingservice.outbox.event.PreparedBookingExpiredPayload;
import com.project.bookingservice.outbox.event.PreparedBookingCancelledPayload;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.outbox.writer.OutboxAppendResult;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import com.project.bookingservice.repository.BookingRepository;
import com.project.bookingservice.service.BookingTransactionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Each method runs in its own REQUIRES_NEW transaction so DB commits
 * happen immediately — before any external (REST) calls.
 *
 * This is the key pattern that lets BookingServiceImpl keep REST calls
 * outside @Transactional boundaries.
 */
@Service
@RequiredArgsConstructor
public class BookingTransactionServiceImpl implements BookingTransactionService {

    private final BookingRepository bookingRepository;
    private final BookingOutboxEventFactory bookingOutboxEventFactory;
    private final OutboxWriter outboxWriter;

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Booking createClaim(Booking booking) {
        return bookingRepository.saveAndFlush(booking);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Booking finalizeBooking(Booking booking) {
        return bookingRepository.saveAndFlush(booking);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deleteClaim(UUID bookingId) {
        bookingRepository.deleteById(bookingId);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean transitionStatus(UUID bookingId, BookingStatus expectedStatus, BookingStatus newStatus) {

        if (newStatus == BookingStatus.CONFIRMED) {
            throw new IllegalArgumentException(
                    "CONFIRMED must be reached through confirmPayment() with its BookingConfirmed outbox event");
        }
        if (newStatus == BookingStatus.EXPIRED) {
            throw new IllegalArgumentException(
                    "EXPIRED must be reached through completeExpiry() with its BookingExpired outbox event");
        }
        if (newStatus == BookingStatus.CANCELLED) {
            throw new IllegalArgumentException(
                    "CANCELLED must be reached through completeCancellation() with its BookingCancelled outbox event");
        }

        int updatedRows = bookingRepository.transitionStatus(
                bookingId,
                expectedStatus,
                newStatus,
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)
        );

        return updatedRows == 1;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean confirmPayment(UUID bookingId, UUID paymentId, LocalDateTime now) {

        int updatedRows = bookingRepository.confirmPayment(
                bookingId,
                paymentId,
                BookingStatus.PAYMENT_PENDING,
                BookingStatus.CONFIRMED,
                now
        );

        if (updatedRows != 1) {
            return false;
        }

        Booking snapshot = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalStateException(
                        "Booking missing after successful confirmation CAS. bookingId=" + bookingId));

        OutboxAppendRequest request = bookingOutboxEventFactory.bookingConfirmed(snapshot);
        OutboxAppendResult result = outboxWriter.append(request);

        if (result != OutboxAppendResult.INSERTED) {
            throw new IllegalStateException(
                    "Outbox event already exists after confirmation CAS win. bookingId="
                            + bookingId + " deduplicationKey=" + request.deduplicationKey());
        }

        return true;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean completeExpiry(UUID bookingId, PreparedBookingExpiredPayload preparedPayload) {
        int updatedRows = bookingRepository.transitionStatus(
                bookingId, BookingStatus.EXPIRING, BookingStatus.EXPIRED,
                LocalDateTime.now(ZoneOffset.UTC)
        );
        if (updatedRows != 1) {
            return false;
        }

        Booking snapshot = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalStateException(
                        "Booking missing after successful expiry CAS. bookingId=" + bookingId));
        OutboxAppendRequest request = bookingOutboxEventFactory.bookingExpired(snapshot, preparedPayload);
        OutboxAppendResult result = outboxWriter.append(request);
        if (result != OutboxAppendResult.INSERTED) {
            throw new IllegalStateException(
                    "Outbox event already exists after expiry CAS win. bookingId="
                            + bookingId + " deduplicationKey=" + request.deduplicationKey());
        }
        return true;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean completeCancellation(UUID bookingId, PreparedBookingCancelledPayload preparedPayload) {
        int updatedRows = bookingRepository.transitionStatus(
                bookingId, BookingStatus.CANCELLING, BookingStatus.CANCELLED,
                LocalDateTime.now(ZoneOffset.UTC)
        );
        if (updatedRows != 1) {
            return false;
        }

        Booking snapshot = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new IllegalStateException(
                        "Booking missing after successful cancellation CAS. bookingId=" + bookingId));
        OutboxAppendRequest request = bookingOutboxEventFactory.bookingCancelled(snapshot, preparedPayload);
        OutboxAppendResult result = outboxWriter.append(request);
        if (result != OutboxAppendResult.INSERTED) {
            throw new IllegalStateException(
                    "Outbox event already exists after cancellation CAS win. bookingId="
                            + bookingId + " deduplicationKey=" + request.deduplicationKey());
        }
        return true;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean startPaymentWindow(UUID bookingId, UUID userId, LocalDateTime newExpiresAt, LocalDateTime now) {

        int updatedRows = bookingRepository.startPaymentWindow(
                bookingId,
                userId,
                BookingStatus.PENDING,
                BookingStatus.PAYMENT_PENDING,
                newExpiresAt,
                now
        );

        return updatedRows == 1;
    }
}
