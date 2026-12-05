-- Additive Notification metadata only. No credentials, historical-intent promotion or business DB access.
CREATE TABLE notification_destinations (
    destination_id VARCHAR(100) PRIMARY KEY,
    mode VARCHAR(20) NOT NULL CHECK (mode = 'REAL_SMTP'),
    smtp_host VARCHAR(253) NOT NULL,
    smtp_port INTEGER NOT NULL CHECK (smtp_port BETWEEN 1 AND 65535),
    tls_mode VARCHAR(20) NOT NULL CHECK (tls_mode IN ('STARTTLS','IMPLICIT_TLS')),
    sender_email VARCHAR(320) NOT NULL,
    -- Exact canonical Instant text preserves nanoseconds; timestamptz alone rounds to microseconds.
    email_not_before_utc VARCHAR(40) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
