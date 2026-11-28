package com.project.bookingservice.outbox.event;

import java.util.Objects;

/** Immutable payload and its JSON, prepared together before claiming expiry. */
public record PreparedBookingExpiredPayload(BookingExpiredPayload payload, String payloadJson) {

    public PreparedBookingExpiredPayload {
        Objects.requireNonNull(payload, "payload must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
    }
}
