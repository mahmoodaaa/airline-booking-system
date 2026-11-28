-- Representative catalog snapshot: Windows payment_db PostgreSQL 17.5, before Flyway adoption.
CREATE TABLE payments (
    id UUID PRIMARY KEY,
    booking_id UUID NOT NULL,
    user_id UUID NOT NULL,
    amount NUMERIC(19,3) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(30) NOT NULL,
    succeeded_attempt_id UUID,
    succeeded_at TIMESTAMP,
    booking_confirmation_status VARCHAR(30) NOT NULL,
    booking_confirmation_last_error VARCHAR(500),
    booking_confirmed_at TIMESTAMP,
    refund_status VARCHAR(30) NOT NULL,
    provider_refund_id VARCHAR(255),
    refunded_at TIMESTAMP,
    refund_last_error VARCHAR(500),
    version BIGINT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uk_payment_booking_id UNIQUE (booking_id),
    CONSTRAINT payments_status_check CHECK (status IN ('PENDING','SUCCEEDED','REFUNDED')),
    CONSTRAINT payments_booking_confirmation_status_check
        CHECK (booking_confirmation_status IN ('NOT_STARTED','PENDING','CONFIRMED','REJECTED')),
    CONSTRAINT payments_refund_status_check
        CHECK (refund_status IN ('NOT_STARTED','PENDING','SUCCEEDED','UNKNOWN','FAILED'))
);
CREATE INDEX idx_payment_user_id ON payments (user_id);
CREATE INDEX idx_payment_status ON payments (status);
CREATE INDEX idx_payment_booking_confirmation ON payments (booking_confirmation_status);

CREATE TABLE payment_attempts (
    id UUID PRIMARY KEY,
    payment_id UUID NOT NULL CONSTRAINT fka3a9tqynt8vtwcmq9q8igujra REFERENCES payments(id),
    provider VARCHAR(30) NOT NULL,
    payment_method VARCHAR(30) NOT NULL,
    provider_idempotency_key VARCHAR(150) NOT NULL,
    provider_checkout_id VARCHAR(255),
    provider_payment_id VARCHAR(255),
    redirect_url TEXT,
    provider_expires_at TIMESTAMP,
    status VARCHAR(30) NOT NULL,
    failure_reason VARCHAR(500),
    resolved_at TIMESTAMP,
    version BIGINT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uk_attempt_provider_idempotency_key UNIQUE (provider_idempotency_key),
    CONSTRAINT uk_attempt_provider_checkout UNIQUE (provider,provider_checkout_id),
    CONSTRAINT uk_attempt_provider_payment UNIQUE (provider,provider_payment_id),
    CONSTRAINT payment_attempts_provider_check CHECK (provider IN ('STRIPE','PAYPAL','MEPS')),
    CONSTRAINT payment_attempts_payment_method_check CHECK (payment_method IN ('CARD','WALLET','BANK_TRANSFER')),
    CONSTRAINT payment_attempts_status_check
        CHECK (status IN ('INITIALIZING','OPEN','SUCCEEDED','FAILED','EXPIRED','UNKNOWN'))
);
CREATE INDEX idx_attempt_payment_id ON payment_attempts (payment_id);
CREATE INDEX idx_attempt_status ON payment_attempts (status);

CREATE TABLE payment_idempotency_records (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    idempotency_key_hash VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    booking_id UUID NOT NULL,
    payment_id UUID,
    attempt_id UUID,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT uk_payment_idempotency_user_key UNIQUE (user_id,idempotency_key_hash)
);
CREATE INDEX idx_payment_idempotency_booking ON payment_idempotency_records (booking_id);
CREATE INDEX idx_payment_idempotency_payment ON payment_idempotency_records (payment_id);

CREATE TABLE stripe_webhook_events (
    id UUID PRIMARY KEY,
    stripe_event_id VARCHAR(255) NOT NULL,
    event_type VARCHAR(150) NOT NULL,
    stripe_checkout_session_id VARCHAR(255),
    stripe_payment_intent_id VARCHAR(255),
    payment_id UUID,
    attempt_id UUID,
    processing_status VARCHAR(30) NOT NULL,
    payload_hash VARCHAR(64),
    last_error VARCHAR(500),
    version BIGINT NOT NULL,
    received_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    processed_at TIMESTAMP,
    CONSTRAINT uk_stripe_webhook_event_id UNIQUE (stripe_event_id),
    CONSTRAINT stripe_webhook_events_processing_status_check
        CHECK (processing_status IN ('RECEIVED','PROCESSING','PROCESSED','FAILED'))
);
CREATE INDEX idx_webhook_status ON stripe_webhook_events (processing_status);
CREATE INDEX idx_webhook_session_id ON stripe_webhook_events (stripe_checkout_session_id);
