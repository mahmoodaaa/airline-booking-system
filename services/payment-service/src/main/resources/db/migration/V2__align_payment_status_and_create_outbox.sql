-- Adopt known legacy Payment status drift without rewriting financial data.
-- PostgreSQL holds this lock until the complete migration commits.
LOCK TABLE payments IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM payments WHERE status NOT IN ('PENDING','SUCCEEDED')) THEN
        RAISE EXCEPTION 'Unsupported legacy Payment status; explicit financial review required';
    END IF;
END $$;
ALTER TABLE payments DROP CONSTRAINT payments_status_check;
ALTER TABLE payments ADD CONSTRAINT payments_status_check CHECK (status IN ('PENDING','SUCCEEDED'));
-- =============================================================================
-- V2 — Transactional Outbox: outbox_events (Payment Service)
-- =============================================================================
-- Owned by Payment Service Outbox infrastructure.
-- Not mapped as a JPA @Entity; accessed through JdbcTemplate.
--
-- Payment events in Sprint 6:
--   PaymentSucceeded
--   PaymentRefunded
-- No historical-event backfill is performed.
--
-- outbox_sequence is a technical insertion-order token.
-- It is NOT a global transaction commit-order guarantee.
--
-- Same-aggregate correctness relies first on domain state-machine/CAS
-- serialization, then on the publisher's older-unpublished-event guard.
-- =============================================================================

CREATE TABLE outbox_events (

    -- -------------------------------------------------------------------------
    -- Technical local identity / ordering token
    -- -------------------------------------------------------------------------

                               outbox_sequence     BIGINT GENERATED ALWAYS AS IDENTITY,

    -- -------------------------------------------------------------------------
    -- Logical event identity
    -- -------------------------------------------------------------------------

    -- Generated once in Java using UUID.randomUUID().
    -- Stable across publisher retries.
    -- This becomes eventId in the Kafka envelope.
                               event_id            UUID            NOT NULL,

    -- -------------------------------------------------------------------------
    -- Event contract metadata
    -- -------------------------------------------------------------------------

                               event_type          VARCHAR(100)    NOT NULL,
                               schema_version      INTEGER         NOT NULL,
                               producer            VARCHAR(100)    NOT NULL,

    -- -------------------------------------------------------------------------
    -- Aggregate identity
    -- -------------------------------------------------------------------------

                               aggregate_type      VARCHAR(50)     NOT NULL,
                               aggregate_id        UUID            NOT NULL,

    -- -------------------------------------------------------------------------
    -- Logical deduplication
    -- -------------------------------------------------------------------------

    -- Example:
    -- payment-succeeded:{paymentId}
    -- payment-refunded:{paymentId}
    --
    -- Domain state/CAS is the primary correctness guard.
    -- This UNIQUE key is the final DB safety guard.
                               deduplication_key   VARCHAR(200)    NOT NULL,

    -- -------------------------------------------------------------------------
    -- Durable Kafka delivery intent
    -- -------------------------------------------------------------------------

                               topic               VARCHAR(200)    NOT NULL,
                               message_key         VARCHAR(200)    NOT NULL,

    -- -------------------------------------------------------------------------
    -- Event data
    -- -------------------------------------------------------------------------

    -- Payload only; final Kafka envelope is built by the publisher.
                               payload             JSONB           NOT NULL,

    -- Supplied by the semantic/domain transition.
    -- OutboxWriter must NOT generate the business occurrence time itself.
                               occurred_at         TIMESTAMPTZ     NOT NULL,

    -- -------------------------------------------------------------------------
    -- Publisher state
    -- -------------------------------------------------------------------------

                               status              VARCHAR(20)     NOT NULL DEFAULT 'PENDING',

    -- Incremented when an event is claimed for a publishing attempt.
                               attempt_count       INTEGER         NOT NULL DEFAULT 0,

    -- Initial value is supplied as "now" on insert.
    -- On retry it becomes the next eligible publishing time.
                               next_attempt_at     TIMESTAMPTZ     NOT NULL,

    -- -------------------------------------------------------------------------
    -- Lease + fencing
    -- -------------------------------------------------------------------------

    -- Diagnostic identifier of the publisher instance.
                               locked_by           VARCHAR(100),

    -- Fresh UUID for every claim.
    -- This is the actual stale-worker fencing token.
                               lock_token          UUID,

                               locked_until        TIMESTAMPTZ,

    -- -------------------------------------------------------------------------
    -- Publication result
    -- -------------------------------------------------------------------------

    -- Set only after Kafka ACK and successful fenced DB update.
                               published_at        TIMESTAMPTZ,

    -- Safe/truncated error text only.
    -- No secrets and no complete stack traces.
                               last_error          VARCHAR(2000),

    -- -------------------------------------------------------------------------
    -- Technical audit
    -- -------------------------------------------------------------------------

                               created_at          TIMESTAMPTZ     NOT NULL DEFAULT CURRENT_TIMESTAMP,

    -- =========================================================================
    -- Constraints
    -- =========================================================================

                               CONSTRAINT pk_outbox_events
                                   PRIMARY KEY (outbox_sequence),

                               CONSTRAINT uq_outbox_event_id
                                   UNIQUE (event_id),

                               CONSTRAINT uq_outbox_deduplication_key
                                   UNIQUE (deduplication_key),

                               CONSTRAINT ck_outbox_schema_version
                                   CHECK (schema_version > 0),

                               CONSTRAINT ck_outbox_attempt_count
                                   CHECK (attempt_count >= 0),

                               CONSTRAINT ck_outbox_status
                                   CHECK (
                                       status IN (
                                                  'PENDING',
                                                  'PROCESSING',
                                                  'PUBLISHED'
                                           )
                                       ),

                               CONSTRAINT ck_outbox_payload_object
                                   CHECK (
                                       jsonb_typeof(payload) = 'object'
                                       ),

    -- State shape:
    --
    -- PENDING:
    --   no lease
    --   not published
    --
    -- PROCESSING:
    --   complete lease/fencing information
    --   not published
    --
    -- PUBLISHED:
    --   no lease
    --   published_at is present
                               CONSTRAINT ck_outbox_state_shape
                                   CHECK (
                                       (
                                           status = 'PENDING'
                                               AND locked_by IS NULL
                                               AND lock_token IS NULL
                                               AND locked_until IS NULL
                                               AND published_at IS NULL
                                           )
                                           OR
                                       (
                                           status = 'PROCESSING'
                                               AND locked_by IS NOT NULL
                                               AND lock_token IS NOT NULL
                                               AND locked_until IS NOT NULL
                                               AND published_at IS NULL
                                           )
                                           OR
                                       (
                                           status = 'PUBLISHED'
                                               AND locked_by IS NULL
                                               AND lock_token IS NULL
                                               AND locked_until IS NULL
                                               AND published_at IS NOT NULL
                                           )
                                       )
);


-- =============================================================================
-- Indexes
-- =============================================================================

-- Publisher claim:
-- find due PENDING events efficiently.
CREATE INDEX idx_outbox_pending_due
    ON outbox_events (next_attempt_at, outbox_sequence)
    WHERE status = 'PENDING';


-- Lease recovery:
-- find PROCESSING rows whose lease expired.
CREATE INDEX idx_outbox_processing_lease
    ON outbox_events (locked_until, outbox_sequence)
    WHERE status = 'PROCESSING';


-- Per-aggregate ordering:
-- supports NOT EXISTS against an older unpublished event.
CREATE INDEX idx_outbox_unpublished_aggregate
    ON outbox_events (
                      aggregate_type,
                      aggregate_id,
                      outbox_sequence
        )
    WHERE status <> 'PUBLISHED';


-- Cleanup:
-- supports bounded deletion of old PUBLISHED rows.
CREATE INDEX idx_outbox_published_cleanup
    ON outbox_events (
                      published_at,
                      outbox_sequence
        )
    WHERE status = 'PUBLISHED';
