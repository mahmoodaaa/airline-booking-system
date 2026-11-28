package com.project.paymentservice.schema;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

@Testcontainers
class PaymentSchemaMigrationIT {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach void disposableSchemaOnly() {
        dataSource = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("DROP SCHEMA public CASCADE");
        jdbc.execute("CREATE SCHEMA public");
    }
    private Flyway flyway() {
        return Flyway.configure().dataSource(dataSource).baselineOnMigrate(false).baselineVersion("1").load();
    }

    @Test void freshDatabaseRunsBothMigrations() {
        assertThat(flyway().migrate().migrationsExecuted).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .containsExactly("1", "2");
        assertSchema();
    }

    @Test void existingSchemaRequiresExplicitBaselineAndPreservesEveryExistingRow() {
        legacySchemaAndData();
        List<String> before = rows();
        assertThatThrownBy(() -> flyway().migrate()).hasMessageContaining("non-empty schema");
        assertThat(jdbc.queryForObject("SELECT to_regclass('flyway_schema_history') IS NULL", Boolean.class)).isTrue();
        flyway().baseline();
        assertThat(flyway().migrate().migrationsExecuted).isEqualTo(1);
        assertThat(rows()).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT type FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("BASELINE", "SQL");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
        assertSchema();
    }

    @Test void unsupportedHistoricalFinancialStatusAbortsWithoutRewritingData() {
        legacySchemaAndData();
        jdbc.update("UPDATE payments SET status='REFUNDED' WHERE id='00000000-0000-0000-0000-000000000001'");
        List<String> before = rows();
        flyway().baseline();
        assertThatThrownBy(() -> flyway().migrate()).hasStackTraceContaining("explicit financial review required");
        assertThat(rows()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT to_regclass('outbox_events') IS NULL", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version='2'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname='payments_status_check'", String.class))
                .contains("REFUNDED");
    }

    private void assertSchema() {
        assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname='payments_status_check'", String.class))
                .contains("PENDING", "SUCCEEDED").doesNotContain("REFUNDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE tablename='outbox_events' AND indexdef LIKE '% WHERE %'", Integer.class))
                .isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_name IN "
                + "('payments','payment_attempts','payment_idempotency_records','stripe_webhook_events','outbox_events')", Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname='ck_outbox_payload_object'", String.class))
                .contains("jsonb_typeof");
    }

    private List<String> rows() {
        return List.of("payments", "payment_attempts", "payment_idempotency_records", "stripe_webhook_events").stream()
                .map(table -> jdbc.queryForObject("SELECT jsonb_agg(to_jsonb(t) ORDER BY id)::text FROM " + table + " t", String.class))
                .toList();
    }

    private void legacySchemaAndData() {
        new ResourceDatabasePopulator(new ClassPathResource("schema/legacy_payment_schema.sql")).execute(dataSource);
        for (int i = 1; i <= 2; i++) {
            String id = "00000000-0000-0000-0000-00000000000" + i;
            String attempt = "10000000-0000-0000-0000-00000000000" + i;
            jdbc.update("INSERT INTO payments (id,booking_id,user_id,amount,currency,status,succeeded_attempt_id,succeeded_at,"
                    + "booking_confirmation_status,booking_confirmed_at,refund_status,version,created_at,updated_at) "
                    + "VALUES (?::uuid,?::uuid,?::uuid,240.125,'BHD','SUCCEEDED',?::uuid,'2026-01-01 10:00:00.123456',"
                    + "'CONFIRMED','2026-01-01 10:00:01.123456','NOT_STARTED',7,'2026-01-01 09:59:00','2026-01-01 10:00:01.123456')",
                    id, id, id, attempt);
            jdbc.update("INSERT INTO payment_attempts (id,payment_id,provider,payment_method,provider_idempotency_key,provider_checkout_id,"
                    + "provider_payment_id,status,resolved_at,version,created_at,updated_at) VALUES (?::uuid,?::uuid,'STRIPE','CARD',?,?,?,"
                    + "'SUCCEEDED','2026-01-01 10:00:00.123456',3,'2026-01-01 09:59:00','2026-01-01 10:00:00.123456')",
                    attempt, id, "legacy-key-" + i, "cs_legacy_" + i, "pi_legacy_" + i);
            jdbc.update("INSERT INTO payment_idempotency_records (id,user_id,booking_id,payment_id,attempt_id,idempotency_key_hash,"
                    + "request_hash,created_at,updated_at) VALUES (?::uuid,?::uuid,?::uuid,?::uuid,?::uuid,?,?,'2026-01-01 09:59:00','2026-01-01 09:59:01')",
                    id, id, id, id, attempt, "key-hash-" + i, "request-hash-" + i);
            jdbc.update("INSERT INTO stripe_webhook_events (id,stripe_event_id,event_type,payment_id,attempt_id,processing_status,"
                    + "version,received_at,updated_at,processed_at) VALUES (?::uuid,?,'checkout.session.completed',?::uuid,?::uuid,'PROCESSED',"
                    + "2,'2026-01-01 10:00:00','2026-01-01 10:00:02','2026-01-01 10:00:02')", id, "evt_legacy_" + i, id, attempt);
        }
    }
}
