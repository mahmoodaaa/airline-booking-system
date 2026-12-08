-- Explicit opt-in local seed, never a Flyway migration or an automatic startup action.
-- psql -X -v ON_ERROR_STOP=1 -d flight_db -f infra/dev/seed-multi-airline.sql
BEGIN;
DO $$
BEGIN
    IF current_database() <> 'flight_db' AND current_database() !~ '^flight_foundation_test_[a-z0-9_]+$' THEN
        RAISE EXCEPTION 'Refusing to seed an unapproved database';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='1' AND success
            AND script='V1__create_flight_schema.sql') THEN
        RAISE EXCEPTION 'New Flight V1 must be applied before seeding';
    END IF;
    IF EXISTS (SELECT 1 FROM airlines) OR EXISTS (SELECT 1 FROM airports)
       OR EXISTS (SELECT 1 FROM aircraft) OR EXISTS (SELECT 1 FROM flights)
       OR EXISTS (SELECT 1 FROM fare_classes) THEN
        RAISE EXCEPTION 'Seed requires empty master and flight tables; no existing data is overwritten';
    END IF;
END $$;

INSERT INTO airlines(id,code,name,status) VALUES
    (gen_random_uuid(),'CDA','Cedar Demo Air','ACTIVE'),
    (gen_random_uuid(),'DDW','Dune Demo Wings','ACTIVE');

INSERT INTO airports(id,iata_code,icao_code,name,city,country,timezone,status,created_at,updated_at) VALUES
    (gen_random_uuid(),'AMM','OJAI','Queen Alia International Airport','Amman','Jordan','Asia/Amman','ACTIVE',timezone('UTC',now()),timezone('UTC',now())),
    (gen_random_uuid(),'DXB','OMDB','Dubai International Airport','Dubai','United Arab Emirates','Asia/Dubai','ACTIVE',timezone('UTC',now()),timezone('UTC',now()));

INSERT INTO aircraft(id,registration_number,manufacturer,model,total_capacity,status,created_at,updated_at) VALUES
    (gen_random_uuid(),'DEMO-CDA-01','Airbus','A320-200',180,'ACTIVE',timezone('UTC',now()),timezone('UTC',now())),
    (gen_random_uuid(),'DEMO-DDW-01','Airbus','A320-200',180,'ACTIVE',timezone('UTC',now()),timezone('UTC',now()));

WITH schedule(code,number,day_offset,local_departure,origin,destination,registration) AS (
    VALUES ('CDA','CDA101',0,'09:00'::time,'AMM','DXB','DEMO-CDA-01'),
           ('CDA','CDA102',0,'15:30'::time,'DXB','AMM','DEMO-CDA-01'),
           ('DDW','DDW201',0,'11:00'::time,'AMM','DXB','DEMO-DDW-01'),
           ('DDW','DDW202',0,'17:00'::time,'DXB','AMM','DEMO-DDW-01'),
           ('CDA','CDA101',1,'09:00'::time,'AMM','DXB','DEMO-CDA-01'),
           ('DDW','DDW201',1,'11:00'::time,'AMM','DXB','DEMO-DDW-01')
), instants AS (
    SELECT s.*, a.id AS airline_id,o.id AS origin_id,d.id AS destination_id,p.id AS aircraft_id,o.timezone,
           timezone('UTC',now())::date + 30 + s.day_offset AS service_date,
           ((timezone('UTC',now())::date + 30 + s.day_offset + s.local_departure)
                AT TIME ZONE o.timezone) AT TIME ZONE 'UTC' AS departure_utc
    FROM schedule s JOIN airlines a ON a.code=s.code JOIN airports o ON o.iata_code=s.origin
        JOIN airports d ON d.iata_code=s.destination JOIN aircraft p ON p.registration_number=s.registration
)
INSERT INTO flights(id,airline_id,flight_number,service_date,departure_timezone,origin_airport_id,
    destination_airport_id,aircraft_id,departure_time,arrival_time,status,created_at,updated_at)
SELECT gen_random_uuid(),airline_id,number,service_date,timezone,origin_id,destination_id,aircraft_id,
    departure_utc,departure_utc+interval '2 hours 30 minutes','SCHEDULED',timezone('UTC',now()),timezone('UTC',now())
FROM instants;

INSERT INTO fare_classes(id,flight_id,class_type,price,currency,total_seats,available_seats,version,created_at,updated_at)
SELECT gen_random_uuid(),f.id,c.class_type,
       CASE WHEN a.code='CDA' THEN c.price ELSE c.price-10 END,'USD',c.seats,c.seats,0,
       timezone('UTC',now()),timezone('UTC',now())
FROM flights f JOIN airlines a ON a.id=f.airline_id
CROSS JOIN (VALUES ('ECONOMY',150,168),('BUSINESS',450,12)) c(class_type,price,seats);
COMMIT;
