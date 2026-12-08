package com.project.flightservice.foundation;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class FoundationMigrationIT {
    private Flyway migration(String service, String target) {
        Path root = Path.of(System.getProperty("foundation.repository-root", "../..")).toAbsolutePath().normalize();
        return Flyway.configure().dataSource(FoundationDatabase.dataSource(service))
                .locations("filesystem:" + root.resolve("services/" + service + "-service/src/main/resources/db/migration"))
                .baselineOnMigrate(false).cleanDisabled(true).target(target).load();
    }

    @Test void bookingV1ThroughV4PreservesClaimsAndEnforcesCompleteSnapshots() {
        JdbcTemplate jdbc = new JdbcTemplate(FoundationDatabase.dataSource("booking"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public'", Integer.class)).isZero();
        assertThat(migration("booking", "3").migrate().migrationsExecuted).isEqualTo(3);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO bookings(id,user_id,flight_id,fare_class_id,status,passenger_count,idempotency_key,request_hash,version,created_at,updated_at) "
                + "VALUES (?,?,?,?, 'IN_PROGRESS',1,'rehearsal',repeat('0',64),0,timezone('UTC',now()),timezone('UTC',now()))",
                id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        assertThat(migration("booking", "4").migrate().migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("1", "2", "3", "4");
        assertThat(jdbc.queryForList("SELECT type FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsOnly("SQL");
        assertThat(jdbc.queryForObject("SELECT airline_id_snapshot IS NULL FROM bookings WHERE id=?", Boolean.class, id)).isTrue();
        assertThatThrownBy(() -> jdbc.update("UPDATE bookings SET airline_code_snapshot='CDA' WHERE id=?", id))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        UUID airline = UUID.randomUUID();
        jdbc.update("UPDATE bookings SET airline_id_snapshot=?,airline_code_snapshot='CDA',airline_name_snapshot='Cedar Demo Air' WHERE id=?", airline, id);
        assertThat(jdbc.queryForObject("SELECT airline_name_snapshot FROM bookings WHERE id=?", String.class, id)).isEqualTo("Cedar Demo Air");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
        assertThat(migration("booking", "4").migrate().migrationsExecuted).isZero();
        migration("booking", "4").validate();
    }

    @Test void paymentV1ThroughV2RunsUnchangedOnASeparateEmptyDatabase() {
        JdbcTemplate jdbc = new JdbcTemplate(FoundationDatabase.dataSource("payment"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public'", Integer.class)).isZero();
        assertThat(migration("payment", "2").migrate().migrationsExecuted).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("1", "2");
        for (String table : List.of("payments", "payment_attempts", "payment_idempotency_records", "stripe_webhook_events", "outbox_events")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_constraint WHERE conname IN "
                + "('uk_payment_booking_id','uk_stripe_webhook_event_id','uq_outbox_event_id','uq_outbox_deduplication_key')", Integer.class)).isEqualTo(4);
        assertThat(migration("payment", "2").migrate().migrationsExecuted).isZero();
        migration("payment", "2").validate();
    }
}
