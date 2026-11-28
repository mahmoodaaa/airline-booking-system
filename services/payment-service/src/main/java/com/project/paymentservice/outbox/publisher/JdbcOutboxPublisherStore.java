package com.project.paymentservice.outbox.publisher;

import com.project.paymentservice.outbox.writer.OutboxAppendRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * PostgreSQL-only publisher state. Every operation commits independently; no network calls.
 *
 * <p>Only the oldest unpublished row of an aggregate can be claimed. This relies on the
 * existing domain/CAS serialization of same-aggregate inserts: identity sequence allocation
 * is not commit order. Leases permit recovery, while status + token fence result updates.
 * Expiry alone does not revoke a token; recovery does. An ACK after expiry can therefore
 * still complete its claim if recovery has not won the row lock first.
 *
 * <p>These guarantees concern database ownership, not cancellation of an old Kafka send.
 * Delivery remains at least once, including potentially delayed duplicates.
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 5)
public class JdbcOutboxPublisherStore {

    private static final int MAX_BATCH_SIZE = 100;

    private static final String CLAIM_SQL = """
            WITH candidates AS MATERIALIZED (
                SELECT e.outbox_sequence
                  FROM outbox_events e
                 WHERE e.status = 'PENDING'
                   AND e.next_attempt_at <= statement_timestamp()
                   AND NOT EXISTS (
                       SELECT 1 FROM outbox_events older
                        WHERE older.aggregate_type = e.aggregate_type
                          AND older.aggregate_id = e.aggregate_id
                          AND older.outbox_sequence < e.outbox_sequence
                          AND older.status <> 'PUBLISHED'
                   )
                 ORDER BY e.next_attempt_at, e.outbox_sequence
                 LIMIT ?
                 FOR UPDATE OF e SKIP LOCKED
            )
            UPDATE outbox_events e
               SET status = 'PROCESSING',
                   attempt_count = e.attempt_count + 1,
                   locked_by = ?,
                   lock_token = gen_random_uuid(),
                   locked_until = statement_timestamp() + (? * INTERVAL '1 millisecond')
              FROM candidates c
             WHERE e.outbox_sequence = c.outbox_sequence
            RETURNING e.*
            """;

    private static final String RECOVER_SQL = """
            WITH expired AS MATERIALIZED (
                SELECT e.outbox_sequence
                  FROM outbox_events e
                 WHERE e.status = 'PROCESSING'
                   AND e.locked_until <= statement_timestamp()
                 ORDER BY e.locked_until, e.outbox_sequence
                 LIMIT ?
                 FOR UPDATE OF e SKIP LOCKED
            )
            UPDATE outbox_events e
               SET status = 'PENDING',
                   next_attempt_at = statement_timestamp(),
                   locked_by = NULL, lock_token = NULL, locked_until = NULL,
                   last_error = 'LEASE_EXPIRED'
              FROM expired x
             WHERE e.outbox_sequence = x.outbox_sequence
               AND e.status = 'PROCESSING'
               AND e.locked_until <= statement_timestamp()
            """;

    private static final String PUBLISHED_SQL = """
            UPDATE outbox_events
               SET status = 'PUBLISHED', published_at = statement_timestamp(),
                   locked_by = NULL, lock_token = NULL, locked_until = NULL,
                   last_error = NULL
             WHERE outbox_sequence = ? AND status = 'PROCESSING' AND lock_token = ?
            """;

    private static final String RETRY_SQL = """
            UPDATE outbox_events
               SET status = 'PENDING',
                   next_attempt_at = statement_timestamp() + (? * INTERVAL '1 millisecond'),
                   locked_by = NULL, lock_token = NULL, locked_until = NULL,
                   last_error = ?
             WHERE outbox_sequence = ? AND status = 'PROCESSING' AND lock_token = ?
            """;

    private static final RowMapper<ClaimedOutboxEvent> ROW_MAPPER = (rs, rowNum) ->
            new ClaimedOutboxEvent(
                    rs.getLong("outbox_sequence"),
                    new OutboxAppendRequest(
                            rs.getObject("event_id", UUID.class), rs.getString("event_type"),
                            rs.getInt("schema_version"), rs.getString("producer"),
                            rs.getString("aggregate_type"), rs.getObject("aggregate_id", UUID.class),
                            rs.getString("deduplication_key"), rs.getString("topic"),
                            rs.getString("message_key"), rs.getString("payload"),
                            rs.getObject("occurred_at", OffsetDateTime.class).toInstant()),
                    rs.getInt("attempt_count"), rs.getString("locked_by"),
                    rs.getObject("lock_token", UUID.class),
                    rs.getObject("locked_until", OffsetDateTime.class).toInstant());

    private final JdbcTemplate jdbc;

    public JdbcOutboxPublisherStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Returned rows have committed ownership; RETURNING does not promise list ordering. */
    public List<ClaimedOutboxEvent> claim(int batchSize, Duration lease, String instanceId) {
        validateBatchSize(batchSize);
        long leaseMillis = milliseconds(lease);
        if (leaseMillis == 0) {
            throw new IllegalArgumentException("lease must be at least one millisecond");
        }
        if (instanceId == null || instanceId.isBlank() || instanceId.length() > 100) {
            throw new IllegalArgumentException("instanceId must contain 1 to 100 characters");
        }
        return List.copyOf(jdbc.query(CLAIM_SQL, ROW_MAPPER, batchSize, instanceId, leaseMillis));
    }

    /** Recovery revokes old tokens. A later claim, not recovery, increments attempts. */
    public int recoverExpired(int batchSize) {
        validateBatchSize(batchSize);
        return jdbc.update(RECOVER_SQL, batchSize);
    }

    /** Call only after a confirmed Kafka ACK. Zero means the claim was already revoked/completed. */
    public boolean markPublished(long sequence, UUID claimToken) {
        Objects.requireNonNull(claimToken, "claimToken");
        return jdbc.update(PUBLISHED_SQL, sequence, claimToken) == 1;
    }

    /**
     * Delay is computed by the future worker; eligibility time uses the database clock.
     * Accept only a short error code, never arbitrary exception messages or payloads.
     */
    public boolean retry(long sequence, UUID claimToken, Duration delay, String errorCode) {
        Objects.requireNonNull(claimToken, "claimToken");
        long delayMillis = milliseconds(delay);
        if (errorCode == null || !errorCode.matches("[A-Z][A-Z0-9_]{0,99}")) {
            throw new IllegalArgumentException("errorCode must be an uppercase diagnostic code (max 100 characters)");
        }
        return jdbc.update(RETRY_SQL, delayMillis, errorCode, sequence, claimToken) == 1;
    }

    private static void validateBatchSize(int batchSize) {
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("batchSize must be between 1 and " + MAX_BATCH_SIZE);
        }
    }

    private static long milliseconds(Duration duration) {
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration must not be negative");
        }
        return duration.toMillis();
    }
}
