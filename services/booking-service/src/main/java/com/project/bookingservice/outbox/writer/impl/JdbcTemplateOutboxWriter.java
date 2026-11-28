package com.project.bookingservice.outbox.writer.impl;

import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.outbox.writer.OutboxAppendResult;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneOffset;
import java.util.UUID;

/**
 * {@link OutboxWriter} implementation backed by {@link JdbcTemplate}.
 *
 * <h3>Why JdbcTemplate and not JPA?</h3>
 * <ul>
 *   <li>{@code outbox_events} has no {@code @Entity} — intentional.
 *       The publisher infrastructure manages its lifecycle, not the domain model.</li>
 *   <li>{@code ON CONFLICT DO NOTHING RETURNING event_id} is PostgreSQL-specific SQL
 *       that is clear and direct with JDBC. Catching {@code DataIntegrityViolationException}
 *       from a JPA save would mark the transaction as rollback-only in PostgreSQL,
 *       defeating the entire pattern.</li>
 * </ul>
 *
 * <h3>MANDATORY propagation</h3>
 * Throws {@code IllegalTransactionStateException} if called outside a transaction.
 * This is a deliberate safety guard: the whole point of the Outbox pattern is that
 * the domain state change and the outbox row share one atomic commit. Calling this
 * method outside a transaction would break that invariant silently.
 *
 * <h3>Payload cast</h3>
 * {@code payloadJson} is passed as a plain String and cast to {@code jsonb} by PostgreSQL
 * via {@code CAST(? AS jsonb)}. The {@code CHECK (jsonb_typeof(payload) = 'object')}
 * constraint provides the final structural guard.
 *
 * <h3>DB-managed fields (not in INSERT column list)</h3>
 * {@code status = 'PENDING'}, {@code attempt_count = 0}, {@code created_at = CURRENT_TIMESTAMP}
 * — all come from column defaults defined in V2. Not repeated here to keep the DB
 * as the single source of truth for initial state.
 *
 * <h3>next_attempt_at</h3>
 * Set to {@code CURRENT_TIMESTAMP} by the SQL (not from {@code occurredAt}) because
 * it represents a publisher scheduling decision — "try immediately after commit" —
 * not a business domain timestamp.
 */
@Component
public class JdbcTemplateOutboxWriter implements OutboxWriter {

    /**
     * PostgreSQL INSERT with idempotent conflict handling.
     *
     * <p>Columns omitted (DB defaults):
     * <ul>
     *   <li>{@code status}        → {@code 'PENDING'}</li>
     *   <li>{@code attempt_count} → {@code 0}</li>
     *   <li>{@code created_at}    → {@code CURRENT_TIMESTAMP}</li>
     * </ul>
     *
     * <p>{@code RETURNING event_id}: when the row was silently skipped by
     * {@code ON CONFLICT DO NOTHING}, the result set is empty — we use that to
     * distinguish {@code INSERTED} from {@code ALREADY_EXISTS}.
     */
    private static final String INSERT_SQL = """
            INSERT INTO outbox_events (
                event_id,
                event_type,
                schema_version,
                producer,
                aggregate_type,
                aggregate_id,
                deduplication_key,
                topic,
                message_key,
                payload,
                occurred_at,
                next_attempt_at
            )
            VALUES (
                ?, ?, ?, ?,
                ?, ?,
                ?,
                ?, ?,
                CAST(? AS jsonb),
                ?,
                CURRENT_TIMESTAMP
            )
            ON CONFLICT (deduplication_key) DO NOTHING
            RETURNING event_id
            """;

    private final JdbcTemplate jdbcTemplate;

    public JdbcTemplateOutboxWriter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Appends one outbox row within the caller's active transaction.
     *
     * <p>Parameter order matches the INSERT column list:
     * <ol>
     *   <li>event_id (UUID)</li>
     *   <li>event_type (String)</li>
     *   <li>schema_version (int)</li>
     *   <li>producer (String)</li>
     *   <li>aggregate_type (String)</li>
     *   <li>aggregate_id (UUID)</li>
     *   <li>deduplication_key (String)</li>
     *   <li>topic (String)</li>
     *   <li>message_key (String)</li>
     *   <li>payload → CAST(? AS jsonb) (String)</li>
     *   <li>occurred_at (OffsetDateTime UTC — converted from Instant at JDBC boundary)</li>
     * </ol>
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public OutboxAppendResult append(OutboxAppendRequest request) {

        UUID insertedEventId = jdbcTemplate.query(
                INSERT_SQL,
                ps -> {
                    ps.setObject(1,  request.eventId());
                    ps.setString(2,  request.eventType());
                    ps.setInt   (3,  request.schemaVersion());
                    ps.setString(4,  request.producer());
                    ps.setString(5,  request.aggregateType());
                    ps.setObject(6,  request.aggregateId());
                    ps.setString(7,  request.deduplicationKey());
                    ps.setString(8,  request.topic());
                    ps.setString(9,  request.messageKey());
                    ps.setString(10, request.payloadJson());
                    // Instant → OffsetDateTime at the JDBC boundary only.
                    // The domain contract stays as Instant.
                    ps.setObject(11, request.occurredAt().atOffset(ZoneOffset.UTC));
                },
                rs -> rs.next() ? rs.getObject("event_id", UUID.class) : null
        );

        return insertedEventId != null
                ? OutboxAppendResult.INSERTED
                : OutboxAppendResult.ALREADY_EXISTS;
    }
}
