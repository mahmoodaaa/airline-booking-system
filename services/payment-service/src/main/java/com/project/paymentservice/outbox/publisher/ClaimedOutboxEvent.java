package com.project.paymentservice.outbox.publisher;

import com.project.paymentservice.outbox.writer.OutboxAppendRequest;

import java.time.Instant;
import java.util.UUID;

/** Durable event data and the ownership token returned by a committed claim. */
public record ClaimedOutboxEvent(
        long sequence,
        OutboxAppendRequest event,
        int attemptCount,
        String lockedBy,
        UUID lockToken,
        Instant lockedUntil
) {}
