package com.project.bookingservice.outbox.event;

import java.util.Objects;

/** Immutable payload and its JSON, prepared together before claiming cancellation. */
public record PreparedBookingCancelledPayload(BookingCancelledPayload payload, String payloadJson) {

    public PreparedBookingCancelledPayload {
        Objects.requireNonNull(payload, "payload must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
    }
}
