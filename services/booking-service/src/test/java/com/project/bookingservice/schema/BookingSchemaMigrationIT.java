package com.project.bookingservice.schema;
import com.project.bookingservice.BookingServiceApplication;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 2.5 — Booking Schema Migration Integration Test
 *
 * <p>Proves that the full V1 → V2 → V3 migration chain produces a correct,
 * reproducible schema on a fresh PostgreSQL database, and that the Spring
 * context starts successfully with {@code ddl-auto=validate}.
 *
 * <p>What this test verifies:
 * <ul>
 *   <li>Flyway applies V1 (baseline schema), V2 (outbox_events), V3 (expiry index swap)
 *       as regular SQL migrations on an empty DB — all three have type {@code SQL}.</li>
 *   <li>Hibernate {@code validate} passes — all JPA-mapped entities match the DB schema.</li>
 *   <li>Critical domain tables exist: {@code bookings}, {@code booking_passengers}.</li>
 *   <li>Outbox table exists: {@code outbox_events}.</li>
 *   <li>Critical constraints exist on {@code outbox_events}:
 *       pk, unique event_id, unique dedup key, status CHECK, state-shape CHECK.</li>
 *   <li>Booking domain constraints exist: status CHECK, currency CHECK, fare_class_type CHECK,
 *       and the user-idempotency unique constraint.</li>
 *   <li>V3 index swap is correct:
 *       {@code idx_booking_status_expires} was replaced by {@code idx_booking_due}.</li>
 *   <li>All four Outbox publisher indexes exist.</li>
 * </ul>
 *
 * <p>On the local {@code booking_db} (with an existing flyway_schema_history):
 * <ul>
 *   <li>V1 = BASELINE (skipped, schema already exists)</li>
 *   <li>V2, V3 = SQL (applied)</li>
 * </ul>
 *
 * <p>On the fresh Testcontainer DB (this test):
 * <ul>
 *   <li>V1, V2, V3 = SQL (all applied from scratch)</li>
 * </ul>
 *
 * <p>This test is the authoritative proof that the schema is reproducible.
 */
@Testcontainers
@SpringBootTest(
        classes = BookingServiceApplication.class,
        webEnvironment = WebEnvironment.NONE
)
class BookingSchemaMigrationIT {

    // -------------------------------------------------------------------------
    // Container — fresh PostgreSQL, no existing schema, no flyway_schema_history.
    // Flyway will execute V1 → V2 → V3 as regular SQL migrations (not baseline).
    // -------------------------------------------------------------------------

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("booking_db_test")
                    .withUsername("test")
                    .withPassword("test");
    /**
     * Override the datasource and Flyway properties so the Spring context
     * connects to the Testcontainer instead of the local booking_db.
     *
     * <p>We also override {@code spring.flyway.baseline-on-migrate=false} here.
     * On a fresh empty DB, {@code baseline-on-migrate=true} would still baseline
     * the schema (skip V1) even though the DB is empty — which is NOT what we want
     * for this test. We disable it so Flyway runs V1 normally as SQL on the empty DB.
     */
    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        // Fresh empty DB — run all migrations from V1 as SQL (not baseline).
        registry.add("spring.flyway.baseline-on-migrate", () -> "false");

        // Flight-service Feign base URL — not exercised in this test.
        registry.add("flight-service.url", () -> "http://localhost:9999");

        // JWT secret — required by security config; value unused in schema tests.
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
    }

    @Autowired
    JdbcTemplate jdbc;

    // =========================================================================
    // Tests
    // =========================================================================

    // -------------------------------------------------------------------------
    // 1. Tables
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("bookings table exists")
    void bookingsTableExists() {
        assertTableExists("bookings");
    }

    @Test
    @DisplayName("booking_passengers table exists")
    void bookingPassengersTableExists() {
        assertTableExists("booking_passengers");
    }

    @Test
    @DisplayName("outbox_events table exists")
    void outboxEventsTableExists() {
        assertTableExists("outbox_events");
    }

    // -------------------------------------------------------------------------
    // 2. Flyway history — all three migrations ran as SQL on fresh DB
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Flyway history: V1, V2, V3 all have type SQL on fresh DB")
    void flywayHistoryAllSql() {
        List<String> types = jdbc.queryForList(
                """
                SELECT type
                  FROM flyway_schema_history
                 WHERE version IN ('1', '2', '3')
                 ORDER BY installed_rank
                """,
                String.class
        );

        // On a fresh DB all three must be SQL (not BASELINE).
        assertThat(types)
                .as("V1, V2, V3 must all execute as SQL on a fresh empty DB")
                .containsExactly("SQL", "SQL", "SQL");
    }

    @Test
    @DisplayName("Flyway history: all migrations succeeded")
    void flywayAllMigrationsSucceeded() {
        Integer failed = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                  FROM flyway_schema_history
                 WHERE success = false
                """,
                Integer.class
        );

        assertThat(failed)
                .as("No Flyway migration should have failed")
                .isZero();
    }

    // -------------------------------------------------------------------------
    // 3. Booking domain constraints
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("bookings: status CHECK constraint exists")
    void bookingsStatusCheckExists() {
        assertConstraintExists("bookings", "bookings_status_check");
    }

    @Test
    @DisplayName("bookings: currency CHECK constraint exists")
    void bookingsCurrencyCheckExists() {
        assertConstraintExists("bookings", "bookings_currency_check");
    }

    @Test
    @DisplayName("bookings: fare_class_type CHECK constraint exists")
    void bookingsFareClassTypeCheckExists() {
        assertConstraintExists("bookings", "bookings_fare_class_type_check");
    }

    @Test
    @DisplayName("bookings: user+idempotency unique constraint exists")
    void bookingsUserIdempotencyUniqueExists() {
        assertConstraintExists("bookings", "uk_booking_user_idempotency");
    }

    // -------------------------------------------------------------------------
    // 4. V3 index swap — legacy removed, partial index created
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("V3: idx_booking_status_expires was dropped")
    void legacyExpiryIndexDoesNotExist() {
        assertIndexAbsent("idx_booking_status_expires");
    }

    @Test
    @DisplayName("V3: idx_booking_due (partial expiry index) exists")
    void partialExpiryIndexExists() {
        assertIndexExists("idx_booking_due");
    }

    // -------------------------------------------------------------------------
    // 5. Outbox constraints
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("outbox_events: PRIMARY KEY exists")
    void outboxPrimaryKeyExists() {
        assertConstraintExists("outbox_events", "pk_outbox_events");
    }

    @Test
    @DisplayName("outbox_events: event_id UNIQUE constraint exists")
    void outboxEventIdUniqueExists() {
        assertConstraintExists("outbox_events", "uq_outbox_event_id");
    }

    @Test
    @DisplayName("outbox_events: deduplication_key UNIQUE constraint exists")
    void outboxDedupKeyUniqueExists() {
        assertConstraintExists("outbox_events", "uq_outbox_deduplication_key");
    }

    @Test
    @DisplayName("outbox_events: status CHECK constraint exists")
    void outboxStatusCheckExists() {
        assertConstraintExists("outbox_events", "ck_outbox_status");
    }

    @Test
    @DisplayName("outbox_events: state-shape CHECK constraint exists")
    void outboxStateShapeCheckExists() {
        assertConstraintExists("outbox_events", "ck_outbox_state_shape");
    }

    @Test
    @DisplayName("outbox_events: schema_version CHECK constraint exists")
    void outboxSchemaVersionCheckExists() {
        assertConstraintExists("outbox_events", "ck_outbox_schema_version");
    }

    @Test
    @DisplayName("outbox_events: attempt_count CHECK constraint exists")
    void outboxAttemptCountCheckExists() {
        assertConstraintExists("outbox_events", "ck_outbox_attempt_count");
    }

    @Test
    @DisplayName("outbox_events: payload object CHECK constraint exists")
    void outboxPayloadObjectCheckExists() {
        assertConstraintExists("outbox_events", "ck_outbox_payload_object");
    }

    // -------------------------------------------------------------------------
    // 6. Outbox publisher indexes
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("outbox_events: idx_outbox_pending_due index exists")
    void outboxPendingDueIndexExists() {
        assertIndexExists("idx_outbox_pending_due");
    }

    @Test
    @DisplayName("outbox_events: idx_outbox_processing_lease index exists")
    void outboxProcessingLeaseIndexExists() {
        assertIndexExists("idx_outbox_processing_lease");
    }

    @Test
    @DisplayName("outbox_events: idx_outbox_unpublished_aggregate index exists")
    void outboxUnpublishedAggregateIndexExists() {
        assertIndexExists("idx_outbox_unpublished_aggregate");
    }

    @Test
    @DisplayName("outbox_events: idx_outbox_published_cleanup index exists")
    void outboxPublishedCleanupIndexExists() {
        assertIndexExists("idx_outbox_published_cleanup");
    }

    // =========================================================================
    // Helpers — query information_schema / pg_class
    // =========================================================================

    /**
     * Asserts that a table exists in the {@code public} schema.
     */
    private void assertTableExists(String tableName) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                  FROM information_schema.tables
                 WHERE table_schema = 'public'
                   AND table_name   = ?
                """,
                Integer.class,
                tableName
        );
        assertThat(count)
                .as("Table '%s' must exist in the public schema", tableName)
                .isEqualTo(1);
    }

    /**
     * Asserts that a named constraint exists on the given table.
     * Covers PRIMARY KEY, UNIQUE, CHECK, and FOREIGN KEY constraints.
     */
    private void assertConstraintExists(String tableName, String constraintName) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                  FROM information_schema.table_constraints
                 WHERE table_schema     = 'public'
                   AND table_name       = ?
                   AND constraint_name  = ?
                """,
                Integer.class,
                tableName,
                constraintName
        );
        assertThat(count)
                .as("Constraint '%s' must exist on table '%s'", constraintName, tableName)
                .isEqualTo(1);
    }

    /**
     * Asserts that an index exists in the {@code public} schema.
     * Uses {@code pg_indexes} which covers all index types including partial indexes.
     */
    private void assertIndexExists(String indexName) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                  FROM pg_indexes
                 WHERE schemaname = 'public'
                   AND indexname  = ?
                """,
                Integer.class,
                indexName
        );
        assertThat(count)
                .as("Index '%s' must exist", indexName)
                .isEqualTo(1);
    }

    /**
     * Asserts that an index does NOT exist — used to verify V3 dropped the legacy index.
     */
    private void assertIndexAbsent(String indexName) {
        Integer count = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                  FROM pg_indexes
                 WHERE schemaname = 'public'
                   AND indexname  = ?
                """,
                Integer.class,
                indexName
        );
        assertThat(count)
                .as("Index '%s' must NOT exist (should have been dropped by V3)", indexName)
                .isZero();
    }
}
