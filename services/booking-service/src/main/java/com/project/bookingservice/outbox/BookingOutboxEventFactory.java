package com.project.bookingservice.outbox;

import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.outbox.event.BookingCancelledPayload;
import com.project.bookingservice.outbox.event.BookingConfirmedPayload;
import com.project.bookingservice.outbox.event.BookingExpiredPayload;
import com.project.bookingservice.outbox.event.PreparedBookingExpiredPayload;
import com.project.bookingservice.outbox.event.PreparedBookingCancelledPayload;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;

/**
 * Builds Booking-side Outbox event contracts.
 *
 * <p>Responsible only for event metadata and payload serialization.
 * Does not touch the clock, the database, or {@code OutboxWriter}.
 */
@Component
public class BookingOutboxEventFactory {

    public static final String EVENT_TYPE_BOOKING_CONFIRMED = "BookingConfirmed";
    public static final String EVENT_TYPE_BOOKING_EXPIRED = "BookingExpired";
    public static final String EVENT_TYPE_BOOKING_CANCELLED = "BookingCancelled";
    public static final int SCHEMA_VERSION = 1;
    public static final String AGGREGATE_TYPE_BOOKING = "BOOKING";
    public static final String TOPIC_BOOKING_EVENTS = "booking.events.v1";

    private final ObjectMapper objectMapper;
    private final String producer;

    public BookingOutboxEventFactory(
            ObjectMapper objectMapper,
            @Value("${spring.application.name}") String producer
    ) {
        this.objectMapper = objectMapper;
        this.producer = producer;
    }

    /**
     * Builds a {@code BookingConfirmed} outbox request from a post-CAS snapshot.
     *
     * <p>{@code occurredAt} and {@code payload.confirmedAt} both come from
     * {@code booking.confirmedAt} — never from {@code Instant.now()}.
     */
    public OutboxAppendRequest bookingConfirmed(Booking booking) {
        Objects.requireNonNull(booking, "booking must not be null");

        UUID bookingId = require(booking.getId(), "booking.id");
        UUID userId = require(booking.getUserId(), "booking.userId");
        UUID paymentId = require(booking.getPaymentId(), "booking.paymentId");
        var confirmedAt = require(booking.getConfirmedAt(), "booking.confirmedAt");

        Instant occurredAt = confirmedAt.toInstant(ZoneOffset.UTC);
        String payloadJson = serialize(new BookingConfirmedPayload(
                bookingId,
                userId,
                paymentId,
                occurredAt
        ));

        return new OutboxAppendRequest(
                UUID.randomUUID(),
                EVENT_TYPE_BOOKING_CONFIRMED,
                SCHEMA_VERSION,
                producer,
                AGGREGATE_TYPE_BOOKING,
                bookingId,
                deduplicationKey(bookingId),
                TOPIC_BOOKING_EVENTS,
                bookingId.toString(),
                payloadJson,
                occurredAt
        );
    }

    public static String deduplicationKey(UUID bookingId) {
        return "booking-confirmed:" + bookingId;
    }

    public PreparedBookingExpiredPayload prepareBookingExpired(Booking booking) {
        BookingExpiredPayload payload = expiryPayload(booking);
        return new PreparedBookingExpiredPayload(payload, serialize(payload));
    }

    /** Reuses the prepared JSON; occurrence time comes from the final persisted transition. */
    public OutboxAppendRequest bookingExpired(Booking booking, PreparedBookingExpiredPayload prepared) {
        Objects.requireNonNull(prepared, "prepared payload must not be null");
        BookingExpiredPayload finalPayload = expiryPayload(booking);
        if (!finalPayload.equals(prepared.payload())) {
            throw new IllegalStateException(
                    "Prepared BookingExpired payload does not match final Booking snapshot. bookingId="
                            + booking.getId());
        }

        Instant occurredAt = require(booking.getUpdatedAt(), "booking.updatedAt").toInstant(ZoneOffset.UTC);
        UUID bookingId = finalPayload.bookingId();
        return new OutboxAppendRequest(
                UUID.randomUUID(), EVENT_TYPE_BOOKING_EXPIRED, SCHEMA_VERSION, producer,
                AGGREGATE_TYPE_BOOKING, bookingId, expiryDeduplicationKey(bookingId),
                TOPIC_BOOKING_EVENTS, bookingId.toString(), prepared.payloadJson(), occurredAt
        );
    }

    public static String expiryDeduplicationKey(UUID bookingId) {
        return "booking-expired:" + bookingId;
    }

    private BookingExpiredPayload expiryPayload(Booking booking) {
        Objects.requireNonNull(booking, "booking must not be null");
        return new BookingExpiredPayload(
                require(booking.getId(), "booking.id"),
                require(booking.getUserId(), "booking.userId"),
                require(booking.getExpiresAt(), "booking.expiresAt").toInstant(ZoneOffset.UTC)
        );
    }

    public PreparedBookingCancelledPayload prepareBookingCancelled(Booking booking) {
        BookingCancelledPayload payload = cancellationPayload(booking);
        return new PreparedBookingCancelledPayload(payload, serialize(payload));
    }

    /** Reuses prepared JSON and derives occurrence time from the final persisted transition. */
    public OutboxAppendRequest bookingCancelled(Booking booking, PreparedBookingCancelledPayload prepared) {
        Objects.requireNonNull(prepared, "prepared payload must not be null");
        BookingCancelledPayload finalPayload = cancellationPayload(booking);
        if (!finalPayload.equals(prepared.payload())) {
            throw new IllegalStateException(
                    "Prepared BookingCancelled payload does not match final Booking snapshot. bookingId="
                            + booking.getId());
        }

        Instant occurredAt = require(booking.getUpdatedAt(), "booking.updatedAt").toInstant(ZoneOffset.UTC);
        UUID bookingId = finalPayload.bookingId();
        return new OutboxAppendRequest(
                UUID.randomUUID(), EVENT_TYPE_BOOKING_CANCELLED, SCHEMA_VERSION, producer,
                AGGREGATE_TYPE_BOOKING, bookingId, cancellationDeduplicationKey(bookingId),
                TOPIC_BOOKING_EVENTS, bookingId.toString(), prepared.payloadJson(), occurredAt
        );
    }

    public static String cancellationDeduplicationKey(UUID bookingId) {
        return "booking-cancelled:" + bookingId;
    }

    private BookingCancelledPayload cancellationPayload(Booking booking) {
        Objects.requireNonNull(booking, "booking must not be null");
        return new BookingCancelledPayload(
                require(booking.getId(), "booking.id"), require(booking.getUserId(), "booking.userId"));
    }

    private String serialize(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize booking outbox payload", ex);
        }
    }

    private static <T> T require(T value, String field) {
        return Objects.requireNonNull(value, field + " must not be null");
    }
}
