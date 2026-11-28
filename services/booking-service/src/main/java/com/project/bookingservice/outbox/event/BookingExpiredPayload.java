package com.project.bookingservice.outbox.event;

import java.time.Instant;
import java.util.UUID;

public record BookingExpiredPayload(
        UUID bookingId,
        UUID userId,
        Instant expiresAt
) {}