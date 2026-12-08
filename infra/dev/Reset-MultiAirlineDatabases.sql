-- REVIEW ONLY UNTIL THE USER APPROVES THIS EXACT SCRIPT AND TARGET.
-- Requires successful rehearsals, stopped applications/publishers, disabled
-- Notification consumers/email workers, and stopped Stripe forwarding.
-- No FORCE, session termination, Kafka operation or protected-database change.
\set ON_ERROR_STOP on
\if :{?foundation_reset_approved}
\else
    \echo Missing explicit reset approval token.
    DO $$ BEGIN RAISE EXCEPTION 'Explicit reset approval token is required'; END $$;
\endif
SELECT :'foundation_reset_approved' = 'RESET_FLIGHT_BOOKING_PAYMENT_LOCAL_TEST_DATA' AS approved \gset
\if :approved
\else
    \echo Invalid approval token.
    DO $$ BEGIN RAISE EXCEPTION 'Invalid reset approval token'; END $$;
\endif
SELECT current_database() = 'postgres'
   AND current_user = 'postgres'
   AND inet_server_port() = 5432
   AND inet_server_addr() IN ('127.0.0.1'::inet,'::1'::inet) AS target_ok \gset
\if :target_ok
\else
    \echo Refusing unexpected target. Required localhost:5432/postgres as postgres.
    DO $$ BEGIN RAISE EXCEPTION 'Unexpected reset connection target'; END $$;
\endif
DO $$
BEGIN
    IF (SELECT count(*) FROM pg_database WHERE datname IN ('flight_db','booking_db','payment_db')
            AND pg_get_userbyid(datdba)='postgres') <> 3 THEN
        RAISE EXCEPTION 'Expected exactly the three audited disposable databases owned by postgres';
    END IF;
    IF (SELECT count(*) FROM pg_database WHERE datname IN ('auth_service','notification_db','notification_brevo_review')) <> 3 THEN
        RAISE EXCEPTION 'Protected database preflight differs from the audited server';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname IN ('flight_db','booking_db','payment_db')) THEN
        RAISE EXCEPTION 'Disposable databases still have connections; close their services/tools first';
    END IF;
END $$;
SELECT datname, pg_get_userbyid(datdba) AS owner
FROM pg_database WHERE datname IN ('flight_db','booking_db','payment_db') ORDER BY datname;

-- Literal allowlist. These commands cannot be wrapped in a transaction.
DROP DATABASE payment_db;
DROP DATABASE booking_db;
DROP DATABASE flight_db;
CREATE DATABASE flight_db OWNER postgres TEMPLATE template0;
CREATE DATABASE booking_db OWNER postgres TEMPLATE template0;
CREATE DATABASE payment_db OWNER postgres TEMPLATE template0;

SELECT datname, pg_get_userbyid(datdba) AS owner
FROM pg_database
WHERE datname IN ('flight_db','booking_db','payment_db','auth_service','notification_db','notification_brevo_review')
ORDER BY datname;
