-- Optional for historical bookings and initial IN_PROGRESS claims; new reservations supply all three.
ALTER TABLE bookings ADD COLUMN airline_id_snapshot UUID;
ALTER TABLE bookings ADD COLUMN airline_code_snapshot VARCHAR(8);
ALTER TABLE bookings ADD COLUMN airline_name_snapshot VARCHAR(120);
ALTER TABLE bookings ADD CONSTRAINT ck_booking_airline_snapshot CHECK (
    (airline_id_snapshot IS NULL AND airline_code_snapshot IS NULL AND airline_name_snapshot IS NULL)
    OR (airline_id_snapshot IS NOT NULL AND airline_code_snapshot IS NOT NULL
        AND airline_name_snapshot IS NOT NULL AND airline_code_snapshot ~ '^[A-Z0-9]{2,8}$'
        AND length(btrim(airline_name_snapshot)) > 0)
);
