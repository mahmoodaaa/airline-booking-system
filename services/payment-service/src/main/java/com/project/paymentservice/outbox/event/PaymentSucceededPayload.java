package com.project.paymentservice.outbox.event;

import java.time.Instant;
import java.util.UUID;

public record PaymentSucceededPayload(UUID paymentId, UUID bookingId, UUID userId,
                                      String amount, String currency, Instant succeededAt) {}
