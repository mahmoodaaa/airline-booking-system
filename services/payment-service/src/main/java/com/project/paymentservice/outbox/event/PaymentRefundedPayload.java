package com.project.paymentservice.outbox.event;

import java.time.Instant;
import java.util.UUID;

public record PaymentRefundedPayload(UUID paymentId, UUID bookingId, UUID userId,
                                     String providerRefundId, Instant refundedAt) {}
