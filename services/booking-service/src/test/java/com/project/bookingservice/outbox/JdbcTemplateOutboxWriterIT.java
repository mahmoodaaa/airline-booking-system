package com.project.bookingservice.outbox;

import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.outbox.writer.OutboxAppendResult;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import com.project.bookingservice.outbox.writer.impl.JdbcTemplateOutboxWriter;
import com.project.bookingservice.repository.BookingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import com.project.bookingservice.BookingServiceApplication;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 3 — Integration tests for {@link JdbcTemplateOutboxWriter}.
 *
 * <p>Uses a real PostgreSQL Testcontainer with the full V1 → V2 → V3 schema.
 *
 * <h3>Tests</h3>
 * <ol>
 *   <li>MANDATORY: calling {@code append()} outside a transaction throws
 *       {@link IllegalTransactionStateException}.</li>
 *   <li>Rollback propagation: a rolled-back transaction removes the outbox row.</li>
 *   <li>Commit: a committed transaction persists the outbox row with correct initial state.</li>
 *   <li>Deduplication: the same {@code deduplication_key} inserted twice yields one row
 *       and returns {@link OutboxAppendResult#ALREADY_EXISTS} on the second call.</li>
 *   <li>JPA + JdbcTemplate atomicity: a Booking save (JPA) and an outbox append (JdbcTemplate)
 *       in the same transaction are BOTH rolled back together.
 *       This is the critical proof that {@code JpaTransactionManager} shares the same
 *       underlying JDBC connection with {@code JdbcTemplate}.</li>
 * </ol>
 */
@Testcontainers
@SpringBootTest(
        classes = BookingServiceApplication.class,
        webEnvironment = WebEnvironment.NONE
)
class JdbcTemplateOutboxWriterIT {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("booking_db_test")
                    .withUsername("test")
                    .withPassword("test");

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",      POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // Fresh empty DB — run all migrations as SQL (not baseline).
        registry.add("spring.flyway.baseline-on-migrate", () -> "false");
        registry.add("flight-service.url", () -> "http://localhost:9999");
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
    }

    @Autowired
    OutboxWriter outboxWriter;
    @Autowired BookingRepository   bookingRepository;
    @Autowired JdbcTemplate        jdbc;
    @Autowired PlatformTransactionManager txManager;

    /** Created fresh in setUp — default REQUIRED propagation. */
    private TransactionTemplate txTemplate;

    @BeforeEach
    void setUp() {
        txTemplate = new TransactionTemplate(txManager);
        // Clean outbox between tests.
        // Bookings are queried by unique ID per test, so no cleanup needed there.
        jdbc.update("DELETE FROM outbox_events");
    }

    // =========================================================================
    // Test 1 — MANDATORY: throws outside a transaction
    // =========================================================================

    @Test
    @DisplayName("append() outside a transaction throws IllegalTransactionStateException")
    void mandatory_outsideTransaction_throws() {
        OutboxAppendRequest request = buildRequest(UUID.randomUUID());

        // No TransactionTemplate, no @Transactional — no active TX here.
        assertThatThrownBy(() -> outboxWriter.append(request))
                .isInstanceOf(IllegalTransactionStateException.class);

        // No row should have been written.
        assertThat(countOutboxRows(request.aggregateId())).isZero();
    }

    // =========================================================================
    // Test 2 — Rollback: outbox row disappears with the transaction
    // =========================================================================

    @Test
    @DisplayName("append() within a rolled-back transaction leaves no outbox row")
    void append_rolledBackTransaction_rowAbsent() {
        UUID bookingId = UUID.randomUUID();

        try {
            txTemplate.execute(status -> {
                outboxWriter.append(buildRequest(bookingId));
                // Verify the row is visible inside the TX (not yet committed).
                assertThat(countOutboxRows(bookingId))
                        .as("row must be visible inside the uncommitted TX")
                        .isEqualTo(1);
                // Force rollback.
                throw new RuntimeException("forced rollback");
            });
        } catch (RuntimeException ignored) { }

        // After rollback the row must not exist.
        assertThat(countOutboxRows(bookingId))
                .as("outbox row must be absent after rollback")
                .isZero();
    }

    // =========================================================================
    // Test 3 — Commit: row persists with correct initial state
    // =========================================================================

    @Test
    @DisplayName("append() within a committed transaction persists the row with correct initial state")
    void append_committedTransaction_rowPersistedWithCorrectState() {
        UUID bookingId = UUID.randomUUID();
        OutboxAppendRequest request = buildRequest(bookingId);

        OutboxAppendResult result = txTemplate.execute(status ->
                outboxWriter.append(request)
        );

        assertThat(result).isEqualTo(OutboxAppendResult.INSERTED);
        assertThat(countOutboxRows(bookingId)).isEqualTo(1);

        // Verify initial state matches DB invariant:
        //   status = PENDING, attempt_count = 0, no lease fields, no published_at
        jdbc.query(
                "SELECT * FROM outbox_events WHERE aggregate_id = ?",
                rs -> {
                    assertThat(rs.getString("status"))
                            .as("initial status must be PENDING")
                            .isEqualTo("PENDING");
                    assertThat(rs.getInt("attempt_count"))
                            .as("initial attempt_count must be 0")
                            .isZero();
                    assertThat(rs.getObject("locked_by"))
                            .as("locked_by must be null for PENDING row")
                            .isNull();
                    assertThat(rs.getObject("lock_token"))
                            .as("lock_token must be null for PENDING row")
                            .isNull();
                    assertThat(rs.getObject("locked_until"))
                            .as("locked_until must be null for PENDING row")
                            .isNull();
                    assertThat(rs.getObject("published_at"))
                            .as("published_at must be null for PENDING row")
                            .isNull();
                    assertThat(rs.getObject("next_attempt_at"))
                            .as("next_attempt_at must be set (immediately eligible)")
                            .isNotNull();
                    // Verify payload round-trip
                    assertThat(rs.getString("payload"))
                            .contains("bookingId");
                },
                bookingId
        );
    }

    // =========================================================================
    // Test 4 — Deduplication: same deduplication_key → one row, ALREADY_EXISTS
    // =========================================================================

    @Test
    @DisplayName("append() with duplicate deduplication_key returns ALREADY_EXISTS and keeps one row")
    void append_duplicateDeduplicationKey_idempotent() {
        UUID bookingId = UUID.randomUUID();
        OutboxAppendRequest request = buildRequest(bookingId);

        OutboxAppendResult first = txTemplate.execute(status ->
                outboxWriter.append(request)
        );

        OutboxAppendResult second = txTemplate.execute(status ->
                outboxWriter.append(request) // same deduplication_key
        );

        assertThat(first).isEqualTo(OutboxAppendResult.INSERTED);
        assertThat(second).isEqualTo(OutboxAppendResult.ALREADY_EXISTS);

        // Exactly one row — not two.
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE deduplication_key = ?",
                Integer.class,
                request.deduplicationKey()
        );
        assertThat(count).isEqualTo(1);
    }

    // =========================================================================
    // Test 5 — JPA + JdbcTemplate atomicity (THE critical invariant)
    // =========================================================================

    /**
     * Proves that a {@code JPA save} (via {@link BookingRepository}) and an
     * {@code OutboxWriter.append} (via {@link JdbcTemplate}) participate in the
     * same Spring-managed transaction and are BOTH rolled back together.
     *
     * <p>This is the foundational guarantee of the Transactional Outbox:
     * <pre>
     * BEGIN
     *   JPA:        UPDATE bookings  (or INSERT for this test)
     *   JdbcTemplate: INSERT outbox_events
     * ROLLBACK
     * → both operations vanish
     * </pre>
     *
     * <p>If JPA and JdbcTemplate were using separate connections/transactions,
     * one of the two operations would survive the rollback — breaking atomicity.
     */
    @Test
    @DisplayName("JPA save + OutboxWriter.append in same TX: both rolled back atomically")
    void jpaAndJdbcTemplate_sameTransaction_rollbackAffectsBoth() {
        UUID bookingId = UUID.randomUUID();

        try {
            txTemplate.execute(status -> {
                // --- JPA operation ---
                Booking booking = buildTestBooking(bookingId);
                bookingRepository.save(booking);

                // Sanity: row visible inside TX before commit
                assertThat(bookingRepository.findById(bookingId))
                        .as("booking must be visible inside the uncommitted TX")
                        .isPresent();

                // --- JdbcTemplate operation via OutboxWriter ---
                OutboxAppendResult appendResult = outboxWriter.append(buildRequest(bookingId));
                assertThat(appendResult).isEqualTo(OutboxAppendResult.INSERTED);

                assertThat(countOutboxRows(bookingId))
                        .as("outbox row must be visible inside the uncommitted TX")
                        .isEqualTo(1);

                // Force rollback of the whole TX.
                throw new RuntimeException("forced rollback — both operations must vanish");
            });
        } catch (RuntimeException ignored) { }

        // --- Both must be absent after rollback ---
        assertThat(bookingRepository.findById(bookingId))
                .as("Booking must be absent after rollback — JPA participated in the TX")
                .isEmpty();

        assertThat(countOutboxRows(bookingId))
                .as("Outbox row must be absent after rollback — JdbcTemplate participated in the TX")
                .isZero();
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private OutboxAppendRequest buildRequest(UUID bookingId) {
        return new OutboxAppendRequest(
                UUID.randomUUID(),
                "BookingConfirmed",
                1,
                "booking-service",
                "BOOKING",
                bookingId,
                "booking-confirmed:" + bookingId,
                "booking.events.v1",
                bookingId.toString(),
                """
                {"bookingId":"%s","userId":"00000000-0000-0000-0000-000000000001"}
                """.formatted(bookingId).strip(),
                Instant.now()
        );
    }

    /**
     * Builds a minimal valid {@link Booking} for the atomicity test.
     * Only fields with DB NOT NULL constraints are populated.
     */
    private Booking buildTestBooking(UUID bookingId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return Booking.builder()
                .id(bookingId)
                .userId(UUID.randomUUID())
                .flightId(UUID.randomUUID())
                .fareClassId(UUID.randomUUID())
                .status(BookingStatus.PENDING)
                .passengerCount(1)
                .idempotencyKey("test-idem-" + bookingId)
                .requestHash("a".repeat(64))
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    private int countOutboxRows(UUID aggregateId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?",
                Integer.class,
                aggregateId
        );
        return count != null ? count : 0;
    }
}
