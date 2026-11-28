package com.project.bookingservice.outbox.event;

import java.util.UUID;

public record BookingCancelledPayload(
        UUID bookingId,
        UUID userId
) {}