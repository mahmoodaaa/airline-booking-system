-- Clean databases only. Never baseline or apply this over the old populated Flight schema.
-- Schedule timestamps are UTC; service_date is the original departure-airport local date.
CREATE TABLE airlines (
    id UUID PRIMARY KEY,
    code VARCHAR(8) NOT NULL,
    name VARCHAR(120) NOT NULL,
    status VARCHAR(8) NOT NULL,
    CONSTRAINT uk_airline_code UNIQUE (code),
    CONSTRAINT ck_airline_code CHECK (code ~ '^[A-Z0-9]{2,8}$'),
    CONSTRAINT ck_airline_name CHECK (name = btrim(name) AND length(name) > 0),
    CONSTRAINT ck_airline_status CHECK (status IN ('ACTIVE','INACTIVE'))
);

CREATE TABLE airports (
    id UUID PRIMARY KEY,
    iata_code VARCHAR(3) NOT NULL,
    icao_code VARCHAR(4),
    name VARCHAR(255) NOT NULL,
    city VARCHAR(255) NOT NULL,
    country VARCHAR(255) NOT NULL,
    timezone VARCHAR(64) NOT NULL,
    status VARCHAR(255) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uk_airport_iata UNIQUE (iata_code),
    CONSTRAINT uk_airport_icao UNIQUE (icao_code),
    CONSTRAINT ck_airport_iata CHECK (iata_code ~ '^[A-Z]{3}$'),
    CONSTRAINT ck_airport_status CHECK (status IN ('ACTIVE','INACTIVE'))
);

CREATE TABLE aircraft (
    id UUID PRIMARY KEY,
    registration_number VARCHAR(255) NOT NULL,
    manufacturer VARCHAR(255) NOT NULL,
    model VARCHAR(255) NOT NULL,
    total_capacity INTEGER NOT NULL CHECK (total_capacity > 0),
    status VARCHAR(255) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uk_aircraft_registration UNIQUE (registration_number),
    CONSTRAINT ck_aircraft_status CHECK (status IN ('ACTIVE','MAINTENANCE','RETIRED'))
);

CREATE TABLE flights (
    id UUID PRIMARY KEY,
    airline_id UUID NOT NULL REFERENCES airlines(id) ON DELETE RESTRICT,
    flight_number VARCHAR(255) NOT NULL,
    service_date DATE NOT NULL,
    departure_timezone VARCHAR(64) NOT NULL,
    origin_airport_id UUID NOT NULL REFERENCES airports(id),
    destination_airport_id UUID NOT NULL REFERENCES airports(id),
    aircraft_id UUID NOT NULL REFERENCES aircraft(id),
    departure_time TIMESTAMP(6) NOT NULL,
    arrival_time TIMESTAMP(6) NOT NULL,
    status VARCHAR(255) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uk_flight_airline_number_service_date UNIQUE (airline_id, flight_number, service_date),
    CONSTRAINT ck_flight_number CHECK (flight_number ~ '^[A-Z0-9]+(-[A-Z0-9]+)*$'),
    CONSTRAINT ck_flight_route CHECK (origin_airport_id <> destination_airport_id),
    CONSTRAINT ck_flight_times CHECK (arrival_time > departure_time),
    CONSTRAINT ck_flight_status CHECK (status IN ('SCHEDULED','DELAYED','CANCELLED','COMPLETED'))
);
CREATE INDEX idx_flight_search ON flights (origin_airport_id, destination_airport_id, service_date);

CREATE TABLE fare_classes (
    id UUID PRIMARY KEY,
    flight_id UUID NOT NULL REFERENCES flights(id),
    class_type VARCHAR(255) NOT NULL,
    price NUMERIC(38,2) NOT NULL CHECK (price > 0),
    currency VARCHAR(3) NOT NULL,
    total_seats INTEGER NOT NULL CHECK (total_seats > 0),
    available_seats INTEGER NOT NULL,
    version BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uk_fare_flight_class UNIQUE (flight_id, class_type),
    CONSTRAINT ck_fare_inventory CHECK (available_seats BETWEEN 0 AND total_seats),
    CONSTRAINT ck_fare_class CHECK (class_type IN ('ECONOMY','BUSINESS')),
    CONSTRAINT ck_fare_currency CHECK (currency IN ('USD','JOD','EUR','GBP','SAR','AED'))
);
