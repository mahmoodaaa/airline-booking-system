-- =============================================================================
-- V1 — Baseline: Booking Domain Schema (Sprint 5 current baseline)
-- =============================================================================
-- PURPOSE:
--   Reproduces the Booking domain schema for a fresh database.
--
-- ADOPTION:
--   Existing non-empty booking_db with no Flyway history:
--     spring.flyway.baseline-on-migrate=true
--     spring.flyway.baseline-version=1
--     => V1 is treated as the existing baseline and is NOT executed.
--
--   Fresh / CI / Testcontainers database:
--     => V1 executes normally, followed by V2, V3, ...
--
-- IMPORTANT:
--   Never modify this file after it has been applied in any environment.
-- =============================================================================

CREATE TABLE bookings (
                          id                  UUID            NOT NULL,

                          user_id             UUID            NOT NULL,

                          flight_id           UUID            NOT NULL,
                          fare_class_id       UUID            NOT NULL,

                          flight_number       VARCHAR(255),
                          origin_iata         VARCHAR(3),
                          destination_iata    VARCHAR(3),
                          departure_time      TIMESTAMP,
                          arrival_time        TIMESTAMP,
                          fare_class_type     VARCHAR(255),

                          price_at_booking    NUMERIC(10, 2),
                          total_amount        NUMERIC(10, 2),
                          currency            VARCHAR(3),

                          payment_id          UUID,
                          confirmed_at        TIMESTAMP,

                          status              VARCHAR(20)     NOT NULL,
                          expires_at          TIMESTAMP,

                          passenger_count     INTEGER         NOT NULL,

                          idempotency_key     VARCHAR(100)    NOT NULL,
                          request_hash        VARCHAR(64)     NOT NULL,

                          version             BIGINT          NOT NULL,

                          created_at          TIMESTAMP       NOT NULL,
                          updated_at          TIMESTAMP       NOT NULL,

                          CONSTRAINT bookings_pkey
                              PRIMARY KEY (id),

                          CONSTRAINT uk_booking_user_idempotency
                              UNIQUE (user_id, idempotency_key),

                          CONSTRAINT bookings_status_check
                              CHECK (
                                  status IN (
                                             'IN_PROGRESS',
                                             'PENDING',
                                             'PAYMENT_PENDING',
                                             'FAILED',
                                             'CANCELLING',
                                             'CANCELLED',
                                             'EXPIRING',
                                             'EXPIRED',
                                             'CONFIRMED',
                                             'COMPENSATION_FAILED'
                                      )
                                  ),

                          CONSTRAINT bookings_currency_check
                              CHECK (
                                  currency IN ('USD', 'EUR', 'JOD', 'AED', 'GBP')
                                  ),

                          CONSTRAINT bookings_fare_class_type_check
                              CHECK (
                                  fare_class_type IN ('ECONOMY', 'BUSINESS')
                                  )
);

CREATE INDEX idx_booking_user_created
    ON bookings (user_id, created_at);

-- Current Sprint 5 database baseline index.
-- This is intentionally reproduced exactly as the current implementation baseline.
-- A later migration may replace it with the preferred partial expiry index.
CREATE INDEX idx_booking_status_expires
    ON bookings (status, expires_at);


CREATE TABLE booking_passengers (
                                    id                  UUID            NOT NULL,
                                    booking_id          UUID            NOT NULL,

                                    first_name          VARCHAR(255)    NOT NULL,
                                    last_name           VARCHAR(255)    NOT NULL,
                                    passport_number     VARCHAR(255)    NOT NULL,
                                    date_of_birth       DATE            NOT NULL,
                                    nationality         VARCHAR(2)      NOT NULL,

                                    CONSTRAINT booking_passengers_pkey
                                        PRIMARY KEY (id),

    -- Current existing DB has a Hibernate-generated FK name.
    -- Fresh schemas use a stable explicit name; semantics are identical.
                                    CONSTRAINT fk_booking_passengers_booking
                                        FOREIGN KEY (booking_id)
                                            REFERENCES bookings (id)
);
