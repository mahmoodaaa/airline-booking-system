-- =============================================================================
-- V3 — Replace legacy Booking expiry index with the preferred partial index
-- =============================================================================
-- Current baseline:
--   idx_booking_status_expires ON bookings(status, expires_at)
--
-- Booking expiration query:
--   WHERE status IN ('PENDING', 'PAYMENT_PENDING')
--     AND expires_at <= :now
--   ORDER BY expires_at ASC
--
-- The partial index keeps only active expirable bookings and orders directly by
-- expires_at, which better matches the scheduler query and keeps the index small.
-- =============================================================================

DROP INDEX idx_booking_status_expires;

CREATE INDEX idx_booking_due
    ON bookings (expires_at)
    WHERE status IN ('PENDING', 'PAYMENT_PENDING');
