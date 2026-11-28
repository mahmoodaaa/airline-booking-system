package com.project.bookingservice.outbox.writer;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable value object carrying all data needed to append one row to {@code outbox_events}.
 *
 * <h3>Caller responsibilities</h3>
 * <ul>
 *   <li>{@code eventId}          — generate via {@code UUID.randomUUID()} before calling append.</li>
 *   <li>{@code payloadJson}      — pre-serialized valid JSON <em>object</em> string.
 *       Not null, not a JSON array. The DB enforces {@code jsonb_typeof(payload) = 'object'}.</li>
 *   <li>{@code occurredAt}       — provided by the domain transition layer.
 *       The {@link OutboxWriter} does NOT generate this value.</li>
 *   <li>{@code deduplicationKey} — globally unique per logical event occurrence.
 *       Recommended format: {@code "<event-type-slug>:<aggregateId>"}
 *       e.g. {@code "booking-confirmed:4af1..."}</li>
 * </ul>
 *
 * <h3>Fields NOT in this request (managed by DB or publisher)</h3>
 * {@code outbox_sequence}, {@code status}, {@code attempt_count}, {@code locked_by},
 * {@code lock_token}, {@code locked_until}, {@code published_at}, {@code created_at}.
 * These are publisher/infrastructure state — not domain event input.
 */
public record OutboxAppendRequest(

        UUID eventId,
        String eventType,
        int schemaVersion,
        String producer,
        String aggregateType,
        UUID aggregateId,
        String deduplicationKey,
        String topic,
        String messageKey,

        /** Pre-serialized JSON object string. Must be a valid JSON object. */
        String payloadJson,

        /**
         * When the business fact occurred.
         * Provided by the domain transition layer — the OutboxWriter does NOT generate this.
         */
        Instant occurredAt

) {

    /** Compact constructor — validates all required fields. */
    public OutboxAppendRequest {
        Objects.requireNonNull(eventId,          "eventId must not be null");
        Objects.requireNonNull(eventType,        "eventType must not be null");
        Objects.requireNonNull(producer,         "producer must not be null");
        Objects.requireNonNull(aggregateType,    "aggregateType must not be null");
        Objects.requireNonNull(aggregateId,      "aggregateId must not be null");
        Objects.requireNonNull(deduplicationKey, "deduplicationKey must not be null");
        Objects.requireNonNull(topic,            "topic must not be null");
        Objects.requireNonNull(messageKey,       "messageKey must not be null");
        Objects.requireNonNull(payloadJson,      "payloadJson must not be null");
        Objects.requireNonNull(occurredAt,       "occurredAt must not be null");

        if (schemaVersion <= 0) {
            throw new IllegalArgumentException("schemaVersion must be > 0, got: " + schemaVersion);
        }
    }
}
