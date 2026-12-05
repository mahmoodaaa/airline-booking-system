-- Notification-owned fresh database only. No business-service schema or data is touched.
CREATE TABLE consumed_events (
    event_id UUID PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL,
    schema_version INTEGER NOT NULL CHECK (schema_version > 0),
    producer VARCHAR(100) NOT NULL,
    aggregate_type VARCHAR(50) NOT NULL,
    aggregate_id UUID NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    topic VARCHAR(249) NOT NULL CHECK (length(topic) > 0),
    partition_id INTEGER NOT NULL CHECK (partition_id >= 0),
    offset_value BIGINT NOT NULL CHECK (offset_value >= 0),
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE TABLE email_notifications (
    notification_id UUID PRIMARY KEY,
    event_id UUID NOT NULL REFERENCES consumed_events(event_id),
    user_id UUID NOT NULL,
    template_code VARCHAR(100) NOT NULL,
    template_version INTEGER NOT NULL DEFAULT 1 CHECK (template_version > 0),
    destination_id VARCHAR(100) NOT NULL CHECK (length(destination_id) > 0),
    message_id VARCHAR(255) NOT NULL CHECK (length(message_id) > 0),
    recipient_email VARCHAR(320),
    subject TEXT,
    body_text TEXT,
    body_html TEXT,
    prepared_at TIMESTAMPTZ,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    lock_token UUID,
    locked_until TIMESTAMPTZ,
    send_started_at TIMESTAMPTZ,
    sent_at TIMESTAMPTZ,
    last_error_code VARCHAR(100),
    reviewed_by VARCHAR(200),
    reviewed_at TIMESTAMPTZ,
    review_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_email_event UNIQUE (event_id),
    CONSTRAINT uq_email_message_id UNIQUE (message_id),
    CONSTRAINT ck_email_status CHECK (
        status IN ('PENDING', 'PREPARING', 'SENDING', 'SENT', 'FAILED', 'UNKNOWN', 'SKIPPED')
    ),
    CONSTRAINT ck_email_ownership CHECK (
        (status IN ('PREPARING', 'SENDING') AND lock_token IS NOT NULL AND locked_until IS NOT NULL)
        OR (status NOT IN ('PREPARING', 'SENDING') AND lock_token IS NULL AND locked_until IS NULL)
    ),
    -- A safe retry may remain PENDING/PREPARING with its existing prepared snapshot.
    CONSTRAINT ck_email_snapshot CHECK (
        (prepared_at IS NULL AND recipient_email IS NULL AND subject IS NULL
            AND body_text IS NULL AND body_html IS NULL)
        OR (prepared_at IS NOT NULL AND recipient_email IS NOT NULL
            AND length(recipient_email) > 0 AND subject IS NOT NULL AND body_text IS NOT NULL)
    ),
    CONSTRAINT ck_email_send_marker CHECK (
        status NOT IN ('SENDING', 'SENT', 'UNKNOWN')
        OR (prepared_at IS NOT NULL AND send_started_at IS NOT NULL)
    ),
    CONSTRAINT ck_email_sent_result CHECK (
        (status = 'SENT' AND sent_at IS NOT NULL) OR (status <> 'SENT' AND sent_at IS NULL)
    ),
    CONSTRAINT ck_email_review CHECK (
        (reviewed_by IS NULL AND reviewed_at IS NULL AND review_reason IS NULL)
        OR (reviewed_by IS NOT NULL AND reviewed_at IS NOT NULL AND review_reason IS NOT NULL)
    )
);

CREATE INDEX idx_email_due ON email_notifications
    (destination_id, next_attempt_at, created_at, notification_id) WHERE status = 'PENDING';
CREATE INDEX idx_email_expired_lease ON email_notifications
    (locked_until, notification_id) WHERE status IN ('PREPARING', 'SENDING');

CREATE TABLE rejected_messages (
    rejection_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    topic VARCHAR(249) NOT NULL CHECK (length(topic) > 0),
    partition_id INTEGER NOT NULL CHECK (partition_id >= 0),
    offset_value BIGINT NOT NULL CHECK (offset_value >= 0),
    raw_key BYTEA,
    raw_value BYTEA,
    reason_code VARCHAR(100) NOT NULL CHECK (length(reason_code) > 0),
    extracted_event_id UUID,
    rejected_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_rejected_record UNIQUE (topic, partition_id, offset_value)
);
