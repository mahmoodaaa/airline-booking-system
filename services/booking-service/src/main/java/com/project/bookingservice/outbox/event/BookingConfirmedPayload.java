package com.project.bookingservice.outbox.event;

import java.time.Instant;
import java.util.UUID;

public record BookingConfirmedPayload(
        UUID bookingId,
        UUID userId,
        UUID paymentId,
        Instant confirmedAt
) {}