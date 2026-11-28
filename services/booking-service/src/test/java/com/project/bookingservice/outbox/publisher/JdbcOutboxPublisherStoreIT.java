package com.project.bookingservice.outbox.publisher;

import com.project.bookingservice.BookingServiceApplication;
import com.project.bookingservice.outbox.writer.OutboxAppendRequest;
import com.project.bookingservice.outbox.writer.OutboxAppendResult;
import com.project.bookingservice.outbox.writer.OutboxWriter;
import com.project.bookingservice.scheduler.BookingCleanupJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;

/** Real PostgreSQL, real store SQL/commits, and separate connections for concurrent operations. */
@Testcontainers
@SpringBootTest(classes = BookingServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class JdbcOutboxPublisherStoreIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("publisher_store_test").withUsername("test").withPassword("test");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.baseline-on-migrate", () -> "false");
        registry.add("flight-service.url", () -> "http://localhost:9999");
        registry.add("jwt.secret", () -> "test-secret-value-minimum-256-bits-long-for-hs256");
    }

    @Autowired JdbcOutboxPublisherStore store;
    @Autowired OutboxWriter writer;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ObjectMapper mapper;
    @MockitoSpyBean JdbcTemplate jdbc;
    @MockitoBean BookingCleanupJob cleanupJob;

    private static final Duration LEASE = Duration.ofMinutes(5);

    @BeforeEach
    void clearOutbox() {
        jdbc.update("DELETE FROM outbox_events");
    }

    @Test
    void claim_isBoundedCommittedAndPreservesDurableEventData() {
        OutboxAppendRequest original = append(UUID.randomUUID());
        for (int i = 0; i < 5; i++) append(UUID.randomUUID());
        List<ClaimedOutboxEvent> claims = store.claim(3, LEASE, "instance-a");

        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(claims).hasSize(3);
        assertThat(claims).extracting(ClaimedOutboxEvent::lockToken).doesNotHaveDuplicates();
        assertThat(claims).allSatisfy(claim -> {
            assertThat(claim.attemptCount()).isEqualTo(1);
            assertThat(claim.lockedBy()).isEqualTo("instance-a");
            assertThat(claim.lockedUntil()).isAfter(Instant.now());
            assertProcessing(claim);
        });
        ClaimedOutboxEvent first = claims.stream().filter(c -> c.event().eventId().equals(original.eventId()))
                .findFirst().orElseThrow();
        assertThat(first.event()).usingRecursiveComparison().ignoringFields("payloadJson").isEqualTo(original);
        assertThat(mapper.readTree(first.event().payloadJson())).isEqualTo(mapper.readTree(original.payloadJson()));
        assertThat(count("PENDING")).isEqualTo(3);
    }

    @Test
    void claimCommitsEvenWhenAnOuterTransactionRollsBack() throws Exception {
        append(UUID.randomUUID());
        var observer = Executors.newSingleThreadExecutor();
        try {
            new TransactionTemplate(txManager).executeWithoutResult(status -> {
                ClaimedOutboxEvent claim = store.claim(1, LEASE, "owner").get(0);
                try {
                    assertThat(observer.submit(() -> state(claim.sequence())).get(3, TimeUnit.SECONDS))
                            .isEqualTo("PROCESSING");
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
                status.setRollbackOnly();
            });
        } finally {
            observer.shutdownNow();
        }
        assertThat(count("PROCESSING")).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void concurrentClaims_useDistinctPostgresConnectionsAndDisjointAggregateHeads() throws Exception {
        for (int i = 0; i < 8; i++) {
            UUID aggregate = UUID.randomUUID();
            append(aggregate);
            append(aggregate);
        }
        CountDownLatch ready = new CountDownLatch(2);
        Set<Integer> backendIds = ConcurrentHashMap.newKeySet();
        doAnswer(invocation -> {
            backendIds.add(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            ready.countDown();
            assertThat(ready.await(3, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(jdbc).query(startsWith("WITH candidates"), any(RowMapper.class), any(Object[].class));

        List<List<ClaimedOutboxEvent>> results = race(
                () -> store.claim(3, LEASE, "instance-a"), () -> store.claim(3, LEASE, "instance-b"));
        List<ClaimedOutboxEvent> all = results.stream().flatMap(List::stream).toList();
        assertThat(backendIds).hasSize(2);
        assertThat(results).allSatisfy(rows -> assertThat(rows).hasSize(3));
        assertThat(all).extracting(ClaimedOutboxEvent::sequence).doesNotHaveDuplicates();
        assertThat(all).extracting(c -> c.event().aggregateId()).doesNotHaveDuplicates();
        assertThat(all).extracting(ClaimedOutboxEvent::lockToken).doesNotHaveDuplicates();
        assertThat(count("PROCESSING")).isEqualTo(6);
    }

    @Test
    void skipLocked_doesNotWaitOrOvertakeLockedOlderEvent() {
        UUID aggregate = UUID.randomUUID();
        OutboxAppendRequest older = append(aggregate);
        append(aggregate);
        OutboxAppendRequest independent = append(UUID.randomUUID());
        var workers = Executors.newSingleThreadExecutor();
        try {
            new TransactionTemplate(txManager).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT outbox_sequence FROM outbox_events WHERE event_id = ? FOR UPDATE",
                        Long.class, older.eventId());
                try {
                    List<ClaimedOutboxEvent> rows = workers.submit(() -> store.claim(10, LEASE, "other"))
                            .get(3, TimeUnit.SECONDS);
                    assertThat(rows).extracting(c -> c.event().eventId()).containsExactly(independent.eventId());
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
        } finally {
            workers.shutdownNow();
        }
        assertThat(count("PENDING")).isEqualTo(2);
    }

    @Test
    void delayedOlderPending_blocksLaterEventButNotOtherAggregates() {
        UUID aggregate = UUID.randomUUID();
        OutboxAppendRequest older = append(aggregate);
        append(aggregate);
        OutboxAppendRequest other = append(UUID.randomUUID());
        jdbc.update("UPDATE outbox_events SET next_attempt_at = statement_timestamp() + INTERVAL '1 hour' WHERE event_id = ?",
                older.eventId());
        assertThat(store.claim(10, LEASE, "owner")).extracting(c -> c.event().eventId()).containsExactly(other.eventId());
    }

    @Test
    void processingHead_blocksLaterUntilPublishedThenNextBecomesEligible() {
        UUID aggregate = UUID.randomUUID();
        OutboxAppendRequest older = append(aggregate);
        OutboxAppendRequest later = append(aggregate);
        ClaimedOutboxEvent first = store.claim(10, LEASE, "a").get(0);
        assertThat(first.event().eventId()).isEqualTo(older.eventId());
        assertThat(store.claim(10, LEASE, "b")).isEmpty();
        assertThat(store.markPublished(first.sequence(), first.lockToken())).isTrue();
        assertPublished(first.sequence());
        assertThat(store.claim(10, LEASE, "b")).extracting(c -> c.event().eventId()).containsExactly(later.eventId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void matchingToken_canCompleteAfterLeaseExpiryUntilRecoveryRevokesIt(boolean success) {
        ClaimedOutboxEvent claim = claimOne();
        expire(claim.sequence());
        if (success) {
            assertThat(store.markPublished(claim.sequence(), claim.lockToken())).isTrue();
            assertPublished(claim.sequence());
        } else {
            assertThat(store.retry(claim.sequence(), claim.lockToken(), Duration.ZERO, "KAFKA_TIMEOUT")).isTrue();
            assertPending(claim.sequence());
        }
        assertThat(store.recoverExpired(10)).isZero();
        assertThat(attempts(claim.sequence())).isEqualTo(1);
    }

    @Test
    void recovery_isBoundedDoesNotTouchLiveLeasesOrIncrementAttempts() {
        for (int i = 0; i < 4; i++) append(UUID.randomUUID());
        List<ClaimedOutboxEvent> claims = store.claim(4, LEASE, "a");
        for (int i = 0; i < 3; i++) expire(claims.get(i).sequence());
        assertThat(store.recoverExpired(2)).isEqualTo(2);
        assertThat(count("PENDING")).isEqualTo(2);
        assertThat(count("PROCESSING")).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT attempt_count FROM outbox_events", Integer.class)).containsOnly(1);
        assertThat(store.recoverExpired(10)).isEqualTo(1);
        assertThat(store.recoverExpired(10)).isZero();
        assertProcessing(claims.get(3));
    }

    @Test
    void recoverySkipsLockedExpiredRows() {
        ClaimedOutboxEvent claim = claimOne();
        expire(claim.sequence());
        var worker = Executors.newSingleThreadExecutor();
        try {
            new TransactionTemplate(txManager).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT outbox_sequence FROM outbox_events WHERE outbox_sequence = ? FOR UPDATE",
                        Long.class, claim.sequence());
                try {
                    assertThat(worker.submit(() -> store.recoverExpired(10)).get(3, TimeUnit.SECONDS)).isZero();
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
        } finally {
            worker.shutdownNow();
        }
        assertThat(store.recoverExpired(10)).isEqualTo(1);
        assertPending(claim.sequence());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveryRevokesOldResults_beforeAndAfterReclaim(boolean newerAlreadyPublished) {
        ClaimedOutboxEvent old = claimOne();
        expire(old.sequence());
        assertThat(store.recoverExpired(1)).isEqualTo(1);
        assertThat(store.markPublished(old.sequence(), old.lockToken())).isFalse();
        assertThat(store.retry(old.sequence(), old.lockToken(), Duration.ZERO, "STALE_FAILURE")).isFalse();
        assertPending(old.sequence());
        ClaimedOutboxEvent current = store.claim(1, LEASE, "b").get(0);
        assertThat(current.lockToken()).isNotEqualTo(old.lockToken());
        assertThat(current.event().eventId()).isEqualTo(old.event().eventId());
        assertThat(current.attemptCount()).isEqualTo(2);
        if (newerAlreadyPublished) assertThat(store.markPublished(current.sequence(), current.lockToken())).isTrue();
        assertThat(store.markPublished(old.sequence(), old.lockToken())).isFalse();
        assertThat(store.retry(old.sequence(), old.lockToken(), Duration.ZERO, "STALE_FAILURE")).isFalse();
        if (newerAlreadyPublished) assertPublished(current.sequence());
        else assertProcessing(current);
        assertThat(attempts(current.sequence())).isEqualTo(2);
    }

    @Test
    void wrongTokenAndDuplicateResults_cannotMutateCurrentOrPublishedRow() {
        ClaimedOutboxEvent claim = claimOne();
        assertThat(store.markPublished(claim.sequence(), UUID.randomUUID())).isFalse();
        assertThat(store.retry(claim.sequence(), UUID.randomUUID(), Duration.ZERO, "WRONG_TOKEN")).isFalse();
        assertProcessing(claim);
        assertThat(store.markPublished(claim.sequence(), claim.lockToken())).isTrue();
        Instant publishedAt = timestamp("published_at", claim.sequence());
        assertThat(store.markPublished(claim.sequence(), claim.lockToken())).isFalse();
        assertThat(store.retry(claim.sequence(), claim.lockToken(), Duration.ZERO, "LATE_FAILURE")).isFalse();
        assertThat(timestamp("published_at", claim.sequence())).isEqualTo(publishedAt);
        assertThat(store.markPublished(Long.MAX_VALUE, UUID.randomUUID())).isFalse();
    }

    @Test
    void retryPreservesIdentityAndDefersEligibility_attemptIncrementsOnlyOnNextClaim() {
        ClaimedOutboxEvent old = claimOne();
        assertThat(store.retry(old.sequence(), old.lockToken(), Duration.ofMinutes(10), "KAFKA_TIMEOUT")).isTrue();
        assertPending(old.sequence());
        assertThat(attempts(old.sequence())).isEqualTo(1);
        assertThat(timestamp("next_attempt_at", old.sequence())).isAfter(Instant.now().plusSeconds(500));
        assertThat(store.claim(1, LEASE, "b")).isEmpty();
        assertThat(store.recoverExpired(10)).isZero();
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE outbox_sequence = ?",
                String.class, old.sequence())).isEqualTo("KAFKA_TIMEOUT");
        jdbc.update("UPDATE outbox_events SET next_attempt_at = statement_timestamp() - INTERVAL '1 second' WHERE outbox_sequence = ?",
                old.sequence());
        ClaimedOutboxEvent retried = store.claim(1, LEASE, "b").get(0);
        assertThat(retried.event()).isEqualTo(old.event());
        assertThat(retried.lockToken()).isNotEqualTo(old.lockToken());
        assertThat(retried.attemptCount()).isEqualTo(2);
        assertThat(store.markPublished(retried.sequence(), retried.lockToken())).isTrue();
        assertThat(jdbc.queryForObject("SELECT last_error FROM outbox_events WHERE outbox_sequence = ?",
                String.class, old.sequence())).isNull();
    }

    @Test
    void concurrentExpiredAckAndRecovery_haveOneCommittedWinner() throws Exception {
        ClaimedOutboxEvent claim = claimOne();
        expire(claim.sequence());
        List<Boolean> outcomes = race(() -> store.markPublished(claim.sequence(), claim.lockToken()),
                () -> store.recoverExpired(1) == 1);
        assertThat(outcomes).containsExactlyInAnyOrder(true, false);
        if (outcomes.get(0)) assertPublished(claim.sequence());
        else {
            assertPending(claim.sequence());
            assertThat(store.markPublished(claim.sequence(), claim.lockToken())).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 101})
    void invalidBatchSize_isRejected(int size) {
        assertThatThrownBy(() -> store.claim(size, LEASE, "a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.recoverExpired(size)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidLeaseOwnerRetryDelayAndUnsafeError_areRejectedWithoutMutation() {
        ClaimedOutboxEvent claim = claimOne();
        assertThatThrownBy(() -> store.claim(1, Duration.ZERO, "a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.claim(1, LEASE, " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.claim(1, LEASE, "a".repeat(101))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.retry(claim.sequence(), claim.lockToken(), Duration.ofSeconds(-1), "FAILED"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.retry(claim.sequence(), claim.lockToken(), Duration.ZERO, "raw exception / secret"))
                .isInstanceOf(IllegalArgumentException.class);
        assertProcessing(claim);
    }

    private OutboxAppendRequest append(UUID aggregateId) {
        UUID eventId = UUID.randomUUID();
        OutboxAppendRequest event = new OutboxAppendRequest(eventId, "PublisherTest", 1, "booking-service",
                "BOOKING", aggregateId, "publisher-test:" + eventId, "booking.events.v1", aggregateId.toString(),
                "{\"bookingId\":\"" + aggregateId + "\"}", Instant.parse("2026-10-10T10:15:30.123456Z"));
        OutboxAppendResult result = new TransactionTemplate(txManager).execute(status -> writer.append(event));
        assertThat(result).isEqualTo(OutboxAppendResult.INSERTED);
        return event;
    }

    private ClaimedOutboxEvent claimOne() {
        append(UUID.randomUUID());
        return store.claim(1, LEASE, "a").get(0);
    }

    private void expire(long sequence) {
        jdbc.update("UPDATE outbox_events SET locked_until = statement_timestamp() - INTERVAL '1 second' WHERE outbox_sequence = ?", sequence);
    }

    private String state(long sequence) {
        return jdbc.queryForObject("SELECT status FROM outbox_events WHERE outbox_sequence = ?", String.class, sequence);
    }

    private int count(String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE status = ?", Integer.class, status);
    }

    private int attempts(long sequence) {
        return jdbc.queryForObject("SELECT attempt_count FROM outbox_events WHERE outbox_sequence = ?", Integer.class, sequence);
    }

    private Instant timestamp(String column, long sequence) {
        // Column names are test constants; all event data remains bound parameters.
        return jdbc.queryForObject("SELECT " + column + " FROM outbox_events WHERE outbox_sequence = ?",
                (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class).toInstant(), sequence);
    }

    private void assertProcessing(ClaimedOutboxEvent claim) {
        var row = jdbc.queryForMap("SELECT * FROM outbox_events WHERE outbox_sequence = ?", claim.sequence());
        assertThat(row.get("status")).isEqualTo("PROCESSING");
        assertThat(row.get("lock_token")).isEqualTo(claim.lockToken());
        assertThat(row.get("locked_by")).isEqualTo(claim.lockedBy());
        assertThat(row.get("locked_until")).isNotNull();
        assertThat(row.get("published_at")).isNull();
    }

    private void assertPending(long sequence) {
        assertUnleased(sequence, "PENDING");
        assertThat(jdbc.queryForMap("SELECT published_at FROM outbox_events WHERE outbox_sequence = ?", sequence)
                .get("published_at")).isNull();
    }

    private void assertPublished(long sequence) {
        assertUnleased(sequence, "PUBLISHED");
        assertThat(timestamp("published_at", sequence)).isNotNull();
    }

    private void assertUnleased(long sequence, String status) {
        var row = jdbc.queryForMap("SELECT * FROM outbox_events WHERE outbox_sequence = ?", sequence);
        assertThat(row.get("status")).isEqualTo(status);
        assertThat(row.get("lock_token")).isNull();
        assertThat(row.get("locked_by")).isNull();
        assertThat(row.get("locked_until")).isNull();
    }

    private <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var a = workers.submit(() -> { assertThat(start.await(5, TimeUnit.SECONDS)).isTrue(); return first.call(); });
            var b = workers.submit(() -> { assertThat(start.await(5, TimeUnit.SECONDS)).isTrue(); return second.call(); });
            start.countDown();
            return List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
    }
}
