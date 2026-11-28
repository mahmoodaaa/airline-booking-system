> **SUPERSEDED:** Historical working design. The authoritative implementation is [SPRINT6_REFERENCE.md](SPRINT6_REFERENCE.md), with [SPRINT6_FAILURE_MATRIX.md](SPRINT6_FAILURE_MATRIX.md). Phase numbering and proposed recovery behavior below are not current requirements.

# Sprint 6 — Working Design Reference

> **Project:** Airline Booking System  
> **Sprint:** 6 — Kafka + Transactional Outbox  
> **Status:** WORKING / TEMPORARY DESIGN — NOT FINAL CANONICAL  
> **Purpose:** Lock the intended Sprint 6 direction before implementation, then refine it against current source code.  
> **Source-of-truth rule:** Current source code has highest priority. Sprint 5 canonical documents remain authoritative for the stable Booking/Payment design. If this working document conflicts with current code or Sprint 5 canonical invariants, stop and resolve the conflict explicitly before implementation.

---

## 1. Why Sprint 6 Exists

Sprint 6 introduces Kafka only for **asynchronous propagation of already-committed business facts**.

Kafka is **not** being introduced to replace reliable synchronous request/response flows without a concrete reason.

Primary problem:

```text
A business fact commits successfully
        ↓
other independent parts of the system may need to react
        ↓
producer should not know or call every future consumer
```

Examples of future consumers:

```text
Notification
Analytics
Audit
Read models
Operational reporting
```

Kafka therefore provides:

```text
decoupling
fan-out
asynchronous integration
eventual delivery of committed facts
```

Kafka does **not** become the source of truth for Booking, Payment, Flight inventory, or financial state.

PostgreSQL remains durable business truth.

---

## 2. Stable Sprint 5 Invariants That Sprint 6 Must Preserve

Sprint 6 must not redesign the stable Booking + Payment core unless a real bug is found.

Locked concepts include:

```text
Booking uses PAYMENT_PENDING.

Booking has one effective expiresAt.

There is no paymentHoldUntil.

First valid startPayment:
PENDING -> PAYMENT_PENDING
and replaces expiresAt once.

Replay never extends Booking expiry.

One Booking -> one logical Payment.

A Payment may have multiple sequential PaymentAttempts.

At most one unresolved active PaymentAttempt:
INITIALIZING / OPEN / UNKNOWN.

OPEN is reused.

UNKNOWN blocks blind retries.

FAILED / EXPIRED may allow a new sequential attempt
only with a new client Idempotency-Key
and enough Booking time remaining.

Provider idempotency is durable before Stripe network calls.

Verified Stripe webhook/provider API is financial truth.

Financial truth commits before Booking confirmation.

Booking confirmation competes atomically with Booking expiry.

Payment Service never releases Flight seats.

Minimal automatic refund exists only for definitive
Booking rejection after verified Stripe success.

Payment remains SUCCEEDED even if the technical refund succeeds.

Backend/system/financial timestamps are UTC.
```

---

## 3. Core Sprint 6 Design Principle

Use Kafka for **facts**, not for synchronous commands that currently participate in correctness decisions.

Preferred pattern:

```text
LOCAL BUSINESS TRANSACTION
--------------------------
domain state transition
+
OutboxEvent insert
+
COMMIT

then later

OUTBOX PUBLISHER
----------------
claim event
COMMIT

publish to Kafka

persist publish progress
COMMIT
```

Never use:

```text
save business state
COMMIT
kafkaTemplate.send(...)
```

and pretend the two operations are atomic.

Also never hold a DB transaction around Kafka network calls.

---

## 4. Synchronous Flows That Remain Synchronous

### 4.1 Payment -> Booking start-payment

Remains synchronous.

Payment needs authoritative Booking data immediately:

```text
PAYMENT_PENDING
totalAmount
currency
expiresAt
```

before deciding whether payment initiation may continue.

---

### 4.2 Payment -> Stripe

Remains synchronous provider interaction using the existing:

```text
TX #1
persist durable intent
COMMIT

Stripe network call

TX #2
persist known result
COMMIT
```

Kafka is not inserted into this boundary.

---

### 4.3 Stripe -> Payment webhook

Remains HTTP.

Stripe financial truth enters Payment Service only through verified provider evidence:

```text
raw webhook payload
+
Stripe signature
+
local validation
```

Kafka is not used between Stripe and Payment.

---

### 4.4 Payment -> Booking confirmation

Remains synchronous in Sprint 6.

Reason:

Booking confirmation currently returns a meaningful business outcome:

```text
success
definitive rejection
ambiguous/infrastructure failure
```

Payment uses that distinction to decide whether to:

```text
mark confirmation CONFIRMED
keep confirmation PENDING
or
mark REJECTED and trigger minimal technical refund
```

Replacing this with Kafka would require new async command/reply semantics, correlation, timeout behavior, and recovery rules.

That would be a redesign of stable Sprint 5 behavior without a demonstrated correctness need.

---

### 4.5 Booking -> Flight reserve/release

Remains synchronous.

Especially for expiry/cancellation-style flows, Booking must know whether the inventory side effect succeeded before declaring a final terminal Booking fact.

Do not convert:

```text
Booking -> Flight.releaseSeats()
```

into fire-and-forget Kafka commands in Sprint 6.

---

## 5. Sprint 6 Initial Event Set

Start with these five events:

```text
BookingConfirmed
BookingExpired
BookingCancelled
PaymentSucceeded
PaymentRefunded
```

These are committed facts with clear ownership and realistic future consumers.

`BookingCancelled` is included at the design-contract level because cancellation is a terminal Booking fact and Notification will reasonably need it.

Validated against current `dev` baseline:

```text
commit 889c1e42f5492c1b0704bc587276dfcc13c4f4ff
```

Current flow is:

```text
PENDING -> CANCELLING
Flight.releaseSeats()
CANCELLING -> CANCELLED
```

If a newer local/dev version changes this flow, current source code wins and this working contract must be revalidated.

---

## 6. Explicitly Deferred Events

Do not publish these in Sprint 6 unless current code review reveals a concrete need:

```text
BookingCreated
BookingPaymentStarted
PaymentInitiated
PaymentAttemptCreated
PaymentAttemptOpened
PaymentAttemptFailed
PaymentAttemptExpired
WebhookReceived
WebhookProcessed
SeatReserved
SeatReleased
InventoryChanged
PaymentFailed
BookingConfirmationRejected
```

Reason:

Most are internal workflow details, provider/attempt details, or facts with no current independent consumer.

Avoid noisy event streams and premature contracts.

---

## 7. Event Ownership

Rule:

> The service that owns and commits the business state owns the corresponding event.

### Booking Service owns

```text
BookingConfirmed
BookingExpired
BookingCancelled
```

### Payment Service owns

```text
PaymentSucceeded
PaymentRefunded
```

### Flight Service

No required Sprint 6 event.

### Gateway

Publishes no domain events.

Gateway remains routing/security/edge infrastructure only.

---

## 8. Transactional Outbox Placement

### 8.1 BookingConfirmed

The event must be inserted only when Booking actually transitions successfully to `CONFIRMED`.

Conceptual transaction:

```text
BEGIN

PAYMENT_PENDING -> CONFIRMED
paymentId = ...
confirmedAt = UTC

INSERT BookingConfirmed OutboxEvent

COMMIT
```

If the state transition loses a CAS race or the transaction rolls back:

```text
no BookingConfirmed event
```

Replay of an already-confirmed Booking must not create a second logical event.

---

### 8.2 BookingExpired

Do not publish when Booking merely enters `EXPIRING`.

Existing semantic:

```text
active Booking
    ↓
EXPIRING
    ↓
Flight.releaseSeats()
    ↓
EXPIRED
```

The event belongs only with the final transition:

```text
BEGIN

EXPIRING -> EXPIRED
INSERT BookingExpired OutboxEvent

COMMIT
```

If seat release fails or is ambiguous:

```text
Booking remains EXPIRING
no BookingExpired event
```

---

### 8.3 BookingCancelled

Publish only with the final cancellation transition, after seat release succeeds.

Conceptually:

```text
PENDING -> CANCELLING
COMMIT

prepare/serialize BookingCancelled payload
Flight.releaseSeats()

BEGIN

CANCELLING -> CANCELLED
INSERT BookingCancelled OutboxEvent

COMMIT
```

Do not publish on `PENDING -> CANCELLING`.

If seat release fails or is ambiguous:

```text
Booking remains CANCELLING
no BookingCancelled event
```

This flow was validated against `dev` commit
`889c1e42f5492c1b0704bc587276dfcc13c4f4ff`.
Revalidate only if newer source changes the cancellation path.

---

### 8.4 PaymentSucceeded

The event belongs inside the same local financial transaction that records verified Stripe success.

Conceptually:

```text
BEGIN

PaymentAttempt -> SUCCEEDED
Payment -> SUCCEEDED
Payment.succeededAttemptId = canonical attempt
Payment.succeededAt = UTC
BookingConfirmationStatus -> PENDING

INSERT PaymentSucceeded OutboxEvent

COMMIT
```

Only after this commit does the existing synchronous Booking confirmation continue.

Important semantic:

```text
PaymentSucceeded != BookingConfirmed
```

The payment may be financially successful while Booking later rejects confirmation and requires compensation.

---

### 8.5 PaymentRefunded

The refund event must be written only after Stripe refund success is known.

Flow remains:

```text
TX #1
claim refund -> PENDING
COMMIT

Stripe refund network call

TX #2
refundStatus -> SUCCEEDED
providerRefundId = ...
refundedAt = UTC
INSERT PaymentRefunded OutboxEvent
COMMIT
```

Do not publish `PaymentRefunded` before provider success.

---

## 9. Kafka Topics

Initial topics:

```text
booking.events.v1
payment.events.v1
```

Do not create one topic per event type.

### Kafka record keys

```text
booking.events.v1 -> bookingId

payment.events.v1 -> paymentId
```

Reason:

Events for the same aggregate should route to the same partition.

Partition count is an operational setting, not a business-domain invariant.

Do not hard-code an architecture assumption such as "3 partitions forever".

---

## 10. Event Envelope

Initial envelope:

```json
{
  "eventId": "uuid",
  "eventType": "BookingConfirmed",
  "schemaVersion": 1,
  "producer": "booking-service",
  "aggregateType": "BOOKING",
  "aggregateId": "uuid",
  "occurredAt": "2026-10-10T10:15:30.123Z",
  "correlationId": "optional",
  "payload": {}
}
```

Required fields:

```text
eventId
eventType
schemaVersion
producer
aggregateType
aggregateId
occurredAt
payload
```

Optional:

```text
correlationId
```

### Event type naming

Use one stable naming convention in contracts:

```text
BookingConfirmed
BookingExpired
BookingCancelled
PaymentSucceeded
PaymentRefunded
```

Do not mix these with screaming-snake names such as
`BOOKING_CONFIRMED` in the same contract version.

### Not included initially

Do not expose JPA entity structure directly.

Do not include `aggregateVersion` in v1 unless code review reveals a real consumer/order requirement.

JPA `@Version` is primarily an optimistic-locking implementation detail and should not automatically become an external event-stream contract.

If future read models require a monotonic domain sequence, introduce an explicit event/aggregate sequence deliberately.

---

## 11. Payload Rules

Payloads contain only facts a reasonable external consumer needs.

Do not serialize JPA entities.

Do not publish unnecessary PII.

Do not publish secrets.

Prefer storing only the event payload as `jsonb`/text in the Outbox plus the
event metadata in dedicated columns. Build the final event envelope at publish
time and send a JSON `String` through Kafka using `StringSerializer`.

This keeps the Kafka producer contract independent from framework-specific
Kafka/Jackson serializers.

### Serialization before remote side effects

For workflows that contain a remote side effect before the final domain
transition, construct and serialize the future Outbox payload **before** making
the remote call whenever the required data is already available.

Important example:

```text
Booking EXPIRING
    ↓
prepare/serialize BookingExpired payload in memory
    ↓
Flight.releaseSeats()
    ↓
TX: EXPIRING -> EXPIRED + Outbox insert
```

Reason:

A deterministic serialization bug should be discovered before releasing seats,
not after the remote side effect already succeeded.

This does not eliminate infrastructure/DB failures after `releaseSeats()`;
those ambiguity/recovery semantics already exist in the current Booking flow.
It only avoids introducing a new deterministic failure after the external side
effect.

Examples of forbidden unnecessary data:

```text
passport details
Authorization headers
Stripe secrets
webhook secrets
card data
CVC
```

### BookingConfirmed candidate payload

```json
{
  "bookingId": "uuid",
  "userId": "uuid",
  "paymentId": "uuid",
  "confirmedAt": "2026-10-10T10:15:30.123Z"
}
```

Additional fields such as flight/route information should only be added when a real consumer contract requires them.

### BookingExpired candidate payload

```json
{
  "bookingId": "uuid",
  "userId": "uuid",
  "expiresAt": "2026-10-10T10:20:00.000Z"
}
```

Semantic rule:

```text
payload.expiresAt
= authoritative Booking reservation/payment deadline that made the Booking due

envelope.occurredAt
= time the final EXPIRED fact was durably committed
```

Do not overload a field named `expiredAt` with two possible meanings such as claim time vs finalization time.

This also allows the payload to be constructed and serialization-validated before `Flight.releaseSeats()` because the business deadline already exists on the Booking snapshot.

Do not add `hadPaymentStarted` yet unless Notification or another real consumer proves it is useful.

### BookingCancelled candidate payload

```json
{
  "bookingId": "uuid",
  "userId": "uuid"
}
```

For v1, `envelope.occurredAt` is sufficient to represent when the final cancellation fact was committed.

Do not invent cancellation reason/type fields until the current domain actually owns such data.

### PaymentSucceeded candidate payload

```json
{
  "paymentId": "uuid",
  "bookingId": "uuid",
  "userId": "uuid",
  "amount": "240.00",
  "currency": "USD",
  "succeededAt": "2026-10-10T10:15:25.000Z"
}
```

`userId` is intentionally included.

Current Payment state already stores the immutable user reference used when the Payment snapshot is created, so publishing it does not require a synchronous callback to Booking/Auth and does not move user ownership into Payment.

It allows consumers such as Notification/Audit to identify the subject of the financial fact without introducing a read dependency back to Booking.

Money must not use floating-point semantics.

`BigDecimal` remains the internal model.

For event JSON, use a stable decimal representation such as a string if that is the chosen contract.

### PaymentRefunded candidate payload

```json
{
  "paymentId": "uuid",
  "bookingId": "uuid",
  "userId": "uuid",
  "providerRefundId": "string",
  "refundedAt": "2026-10-10T10:16:00.000Z"
}
```

`userId` follows the same rule as `PaymentSucceeded`: it is a stable reference already present on the Payment snapshot and prevents Notification from needing a synchronous Booking lookup merely to identify the customer.

---

## 12. Time Policy

Internal project rule remains UTC.

Event wire timestamps should use explicit ISO-8601 UTC values:

```text
2026-10-10T10:15:30.123Z
```

Even if current entities continue using:

```text
LocalDateTime
+
UTC convention
```

Do not redesign all Sprint 5 timestamp storage merely to introduce Kafka.

---

## 13. Producer Idempotency

Each logical domain event gets one durable `eventId`.

That `eventId` is created when the Outbox row is created.

Publisher retries must reuse the same stored event.

Never generate a fresh event ID on each publish attempt.

---

### Logical event duplicate guard

Use an explicit business deduplication key where useful.

Examples:

```text
booking-confirmed:{bookingId}
booking-expired:{bookingId}
payment-succeeded:{paymentId}
payment-refunded:{paymentId}
```

Recommended DB guard:

```sql
UNIQUE (deduplication_key)
```

This is clearer and more extensible than a generic:

```text
UNIQUE(aggregate_id, event_type)
```

because some future event types may validly occur multiple times.

### Dedup insert semantics

Do **not** implement this path using generic JPA `save()` and then catch a
`DataIntegrityViolationException`.

In PostgreSQL, a unique-constraint violation inside the current transaction can
leave the transaction aborted. Catching the Java exception is therefore not a
safe dedup strategy for a business transaction that must still be allowed to
commit.

Use an explicit PostgreSQL insert pattern:

```sql
INSERT INTO outbox_events (...)
VALUES (...)
ON CONFLICT (deduplication_key) DO NOTHING
RETURNING event_id;
```

Interpretation:

```text
one returned row
-> this transaction inserted the logical event

zero returned rows
-> the deduplication key already exists
```

A conflict after a successful domain CAS should be treated as an abnormal
condition and logged at CRITICAL/ERROR level because the domain attempted to
generate a logical event that already exists.

Do not automatically roll back the successfully committed business transition
only because the final dedup guard reported that the event already exists.

### Outbox writer transaction requirement

The Outbox writer must never silently open an independent transaction.

Preferred Spring boundary:

```java
@Transactional(propagation = Propagation.MANDATORY)
```

or the equivalent transaction assertion for the chosen implementation.

Goal:

```text
no active business transaction
-> fail immediately

active business transaction
-> JdbcTemplate participates in the same DataSource transaction
```

This must be verified with a real rollback integration test, not only a mock
test.

---

## 14. Kafka Producer Idempotence

Kafka producer idempotence should be enabled where supported/configured:

```text
enable.idempotence = true
acks = all
```

But this does **not** create exactly-once semantics between PostgreSQL and Kafka.

Expected crash window:

```text
Kafka accepted event
        ↓
publisher crashes
        ↓
Outbox row is not marked PUBLISHED
        ↓
same event is published again later
```

Therefore duplicate delivery is a normal condition.

The system target is:

```text
at-least-once delivery
+
idempotent consumers
```

not fake end-to-end exactly-once.

---

## 15. Consumer Idempotency Contract

Sprint 6 defines the consumer rule even if the first real business consumer arrives in Sprint 7.

Conceptual consumer table:

```text
processed_events
----------------
consumer_name
event_id
processed_at
```

DB invariant:

```sql
UNIQUE (consumer_name, event_id)
```

Why composite uniqueness:

The same domain event may legitimately be processed by multiple independent consumers.

Example:

```text
Notification
Analytics
Audit
```

Each consumer deduplicates its own processing.

Consumer business effect and processed-event recording should happen in the same local transaction whenever possible.

---

## 16. Duplicate Delivery

Consumers must assume duplicate delivery.

Duplicate events must produce:

```text
one logical business effect
```

not duplicate side effects.

Do not depend only on Kafka producer idempotence.

---

## 17. Delayed Delivery

Consumers must tolerate events arriving later than the original domain transition.

Use:

```text
occurredAt
```

to understand when the business fact occurred.

Do not assume:

```text
receive time == business event time
```

---

## 18. Out-of-Order Delivery

Kafka ordering is only guaranteed within a partition according to the order records reach that partition.

Using:

```text
key = aggregateId
```

is necessary but not sufficient if multiple publisher instances publish different events for the same aggregate concurrently.

Therefore Sprint 6 publisher design must preserve **per-aggregate publish ordering**.

---

## 19. Multi-Instance Outbox Publisher

Preferred model:

```text
PostgreSQL polling
+
SELECT ... FOR UPDATE SKIP LOCKED
+
short claim transaction
+
lease
+
Kafka send outside transaction
+
fenced result update
```

Do not use a long DB lock around Kafka.

### Claim phase

Conceptually:

```text
TX #1

select eligible events
FOR UPDATE SKIP LOCKED

mark:
status = PROCESSING
lockedBy = instanceId
lockedUntil = now + lease
attemptCount = attemptCount + 1

COMMIT
```

Then:

```text
publish Kafka records
outside transaction
wait for broker acknowledgement
```

Only after successful Kafka acknowledgement may the event become `PUBLISHED`.

A bounded wait such as:

```java
kafkaTemplate.send(...).get(timeout)
```

is acceptable inside the Outbox worker because no business DB transaction is
held during that wait.

A local timeout is not proof that Kafka definitely rejected the record. Treat
that result as ambiguous/retryable; a later retry may create a duplicate and
must reuse the same `eventId`.

### Fenced result phase

Lease alone is not enough.

Scenario:

```text
Instance A claims E1
A pauses past lockedUntil

Instance B reclaims E1
B publishes E1
B marks E1 PUBLISHED

Instance A resumes
```

Instance A must not be allowed to overwrite B's newer ownership/result.

Use a **per-claim fencing token**, not only an instance identifier.

Recommended claim metadata:

```text
lockedBy   = instance/process identifier for diagnostics
lockToken  = fresh UUID generated for this specific claim
lockedUntil
```

Why `lockedBy` alone is weaker:

```text
the same process may run overlapping worker executions
or
an instance identifier may be reused after restart
```

A unique claim token makes stale-result detection explicit.

Success update:

```sql
UPDATE outbox_events
   SET status = 'PUBLISHED',
       published_at = :now,
       locked_by = NULL,
       lock_token = NULL,
       locked_until = NULL
 WHERE outbox_sequence = :sequence
   AND status = 'PROCESSING'
   AND lock_token = :claimToken;
```

Failure/requeue update:

```sql
UPDATE outbox_events
   SET status = 'PENDING',
       next_attempt_at = :nextAttemptAt,
       last_error = :lastError,
       locked_by = NULL,
       lock_token = NULL,
       locked_until = NULL
 WHERE outbox_sequence = :sequence
   AND status = 'PROCESSING'
   AND lock_token = :claimToken;
```

If either update affects `0` rows:

```text
this worker no longer owns this claim
-> do not mutate the row
-> ignore the stale local result
```

`lockedBy` remains useful for diagnostics/operations, while `lockToken` is the actual fencing guard.

This CAS-style fencing is mandatory for safe lease recovery.

---

## 20. Publisher Lease Recovery

If a publisher instance crashes after claiming rows:

```text
PROCESSING
lockedUntil < now
```

must become reclaimable.

Without a lease, a crash could leave an event stuck forever.

Lease recovery is mandatory if multiple-instance claiming uses a `PROCESSING`
state.

### Lease duration rule

The lease must be longer than the maximum expected lifetime of an actively
processed claimed batch.

At minimum it must account for Kafka producer delivery timing, including
`delivery.timeout.ms`, plus an operational margin.

If a claimed batch is processed sequentially, the last event may remain
`PROCESSING` significantly longer than one Kafka send. Therefore Sprint 6
should prefer a small bounded batch (for example, a low tens range) rather than
making lease values depend on very large batches.

Exact batch size, Kafka timeout, and lease duration remain configuration
decisions to validate during implementation.

Correctness requirement:

```text
an event must not normally become lease-expired
while its legitimate owner is still inside the configured send window
```

Fencing from the previous section remains the final safety guard even if a
lease does expire unexpectedly.

---

## 21. Per-Aggregate Ordering Rule

`SKIP LOCKED` alone can violate business ordering.

Example:

```text
E1 PaymentSucceeded(P1)
E2 PaymentRefunded(P1)
```

If two instances claim them independently, `E2` might reach Kafka before `E1`.

Required behavior:

> A newer Outbox event for an aggregate must not become publishable while an older unpublished event for the same aggregate still exists.

The claim query must consider older rows in **all unpublished states**:

```text
PENDING
PROCESSING
```

Conceptually:

```sql
NOT EXISTS (
    SELECT 1
      FROM outbox_events older
     WHERE older.aggregate_type = current.aggregate_type
       AND older.aggregate_id = current.aggregate_id
       AND older.outbox_sequence < current.outbox_sequence
       AND older.status <> 'PUBLISHED'
)
```

### One event in-flight per aggregate

Sprint 6 intentionally allows at most:

```text
one PROCESSING/publishable event per aggregate
```

at a time.

This means a batch may contain many aggregates, but it must not claim two
events for the same aggregate concurrently.

Benefits:

```text
E1 and E2 for the same aggregate cannot be sent concurrently

E2 cannot bypass E1 if E1 fails

per-aggregate ordering remains simple and explicit
```

Trade-off:

```text
throughput for one aggregate is serialized
```

This is acceptable for the current Airline Booking System because each
Booking/Payment produces very few domain events.

### Intentional head-of-line blocking

If the oldest event for an aggregate is retry-delayed:

```text
E1 = PENDING, nextAttemptAt = future
E2 = newer event for same aggregate
```

then:

```text
E2 waits
```

This is intentional.

We prefer preserving causal per-aggregate order over allowing a later event to
overtake an older failed/retrying event.

### `outbox_sequence` is not global commit order

A DB identity/sequence value is allocated at insert time, not commit time.

Therefore:

```text
sequence 11 may commit before sequence 10
```

across concurrent transactions.

Sprint 6 does **not** claim global ordering between different aggregates.

For the same aggregate, the current design relies on domain serialization and
state-machine causality:

```text
PaymentSucceeded must commit before PaymentRefunded can validly occur.

BookingConfirmed and BookingExpired are mutually exclusive CAS outcomes.
```

Therefore `outbox_sequence` is used as a deterministic local ordering token
inside an aggregate whose domain transitions are already serialized.

If a future domain allows two independent concurrent events for the same
aggregate without a causal state transition between them, this assumption must
be revisited.

### Explicit test for the sequence/commit-order assumption

Sprint 6 must not claim:

```text
outbox_sequence == commit order
```

because that statement is false.

Two complementary tests are required/useful:

```text
1. Repository/isolation test:
   demonstrate that sequence allocation can happen before commit and reverse
   commit order is possible.

2. Domain concurrency tests:
   prove that supported same-aggregate event-producing transitions are already
   serialized by business state/CAS before Outbox ordering is relied upon.
```

Current domain examples:

```text
PaymentSucceeded must commit before PaymentRefunded can become valid.

BookingConfirmed / BookingExpired / BookingCancelled are mutually exclusive
terminal outcomes, with races decided by Booking status CAS transitions.
```

The domain serialization is the real correctness guarantee.

If a future event model violates this assumption, revisit the publisher
ordering design instead of pretending the DB sequence provides commit order.

This exact claim query must be validated against PostgreSQL and tested under
concurrency before being considered final.

Do not introduce ShedLock or a single global publisher merely to avoid
designing correct multi-instance behavior unless implementation evidence shows
that the simpler option materially improves the system.

---

## 22. Outbox State Model

Initial states:

```text
PENDING
PROCESSING
PUBLISHED
```

Avoid automatically treating normal Kafka outages as permanent terminal failure.

Operational alerting may trigger after many attempts, but durable events should remain recoverable.

Possible fields:

```text
outbox_sequence   BIGINT identity/sequence technical ordering key
event_id          UUID logical/message identity
event_type
schema_version
aggregate_type
aggregate_id
deduplication_key
topic
message_key
payload            JSONB
occurred_at        TIMESTAMPTZ

status
attempt_count
next_attempt_at    TIMESTAMPTZ
locked_by
lock_token          UUID
locked_until       TIMESTAMPTZ
published_at       TIMESTAMPTZ
last_error
created_at         TIMESTAMPTZ
```

New Outbox infrastructure timestamps should use:

```text
Java: Instant
PostgreSQL: timestamptz
```

This does not redesign Sprint 5 entities that currently use `LocalDateTime`
with a UTC convention. The Outbox is new infrastructure and can use an
unambiguous timestamp type from day one.

Exact physical schema will be locked after current source/database review.

---

## 23. Initial Outbox Constraints

Conceptual requirements:

```sql
PRIMARY KEY (outbox_sequence)

UNIQUE (event_id)

UNIQUE (deduplication_key)

CHECK (attempt_count >= 0)

NOT NULL:
event_type
schema_version
aggregate_type
aggregate_id
topic
message_key
payload
occurred_at
status
created_at
```

Do not rely only on Java validation for durable invariants.

---

## 24. Initial Outbox Indexes

Likely indexes:

```sql
CREATE INDEX idx_outbox_pending
ON outbox_events (next_attempt_at, created_at)
WHERE status = 'PENDING';
```

and:

```sql
CREATE INDEX idx_outbox_processing_lease
ON outbox_events (locked_until)
WHERE status = 'PROCESSING';
```

An index supporting per-aggregate ordering may also be required:

```text
(aggregate_id, created_at)
```

Exact indexes must follow the final claim query and actual PostgreSQL execution pattern.

Do not add indexes blindly.

---

## 25. Schema Migration Direction

Sprint 6 is a good candidate to introduce explicit migrations because Outbox requires:

```text
constraints
partial indexes
precise schema evolution
```

`ddl-auto=update` is not sufficient for production-style schema management.

Preferred candidate:

```text
Flyway
```

Transitional Sprint 6 direction, if Flyway is adopted:

```text
Flyway owns the new Outbox/inbox infrastructure schema introduced by Sprint 6.

Do not attempt a broad migration of unrelated historical Booking/Payment tables
only to introduce Outbox.

Each microservice database has an independent Flyway history.

Do not assume one shared migration history across booking_db and payment_db.
```

Mixing Flyway and `ddl-auto=update` against the same objects is undesirable.
Using `JdbcTemplate` for Outbox persistence also helps prevent Hibernate from
trying to own the new Outbox table.

Existing non-empty databases may require a baseline strategy.

Current working candidate, **only if the database has no existing Flyway history and validation confirms the expected behavior**, is:

```properties
spring.flyway.baseline-on-migrate=true
spring.flyway.baseline-version=0
```

This is specifically intended to avoid the common trap where the default baseline version `1` would cause a first `V1__...` migration to be treated as already below/equal to the baseline.

Do not finalize the version numbering or dependency coordinates until the current DB state, `pom.xml`, and Spring Boot BOM are reviewed.

Validate this on the actual local `booking_db` and `payment_db` setup before relying on it.

However this is **not yet locked**.

Before implementation, review:

```text
current database initialization
existing SQL scripts/migrations
service pom.xml files
application properties
docker-compose
```

Then decide whether Sprint 6 formally introduces Flyway.

Do not migrate unrelated historical schema merely for cleanup unless necessary.

---

## 26. DLQ / Retry Topics

Do not introduce full Kafka retry-topic/DLQ architecture in Sprint 6.

Reason:

The first real business consumer is expected in Sprint 7 Notification.

Consumer retry/DLT policy should be designed around actual consumer semantics.

Do not build:

```text
booking.events.retry.1
booking.events.retry.2
booking.events.DLT
payment.events.retry.1
...
```

without a real consumer failure model.

For Outbox -> Kafka failures, PostgreSQL Outbox itself provides durable retry state.

---

## 27. No Production Logging Consumer

Do not create a permanent application consumer whose only purpose is:

```text
consume event
log event
```

Use integration tests with Kafka/Testcontainers to prove publication.

Sprint 7 Notification should become the first real business consumer unless another genuine use case appears first.

---

## 28. Failure Semantics

### Kafka unavailable

Expected:

```text
business transaction succeeds
Outbox row remains durable
publisher retry is delayed
business state is NOT rolled back
```

### Publisher crashes before Kafka

Expected:

```text
lease expires
event is reclaimed
```

### Publisher crashes after Kafka accepted but before local mark

Expected:

```text
event may be published again
same eventId is reused
consumer deduplicates
```

### Domain transaction rolls back

Expected:

```text
business state rolls back
Outbox insert rolls back
no event exists
```

### CAS loses

Expected:

```text
no winning transition
no event
```

---

## 29. Meaningful Tests

Focus on real reliability behavior.

### Booking atomicity

```text
successful CONFIRMED transition
-> exactly one BookingConfirmed Outbox row

transaction rollback
-> no BookingConfirmed row

confirmation CAS loses
-> no BookingConfirmed row
```

### Booking expiry

```text
seat release fails/ambiguous
-> Booking remains EXPIRING
-> no BookingExpired row

seat release succeeds
-> Booking becomes EXPIRED
-> exactly one BookingExpired row
```

### Payment success

```text
first verified financial success
-> Payment/Attempt state committed
-> exactly one PaymentSucceeded row

duplicate webhook/replay
-> no second logical PaymentSucceeded event
```

### Refund

```text
Stripe refund succeeds
-> refundStatus SUCCEEDED
-> exactly one PaymentRefunded row

refund replay/already succeeded
-> no second logical PaymentRefunded event
```

### Publisher

```text
Kafka unavailable
-> Outbox remains retryable

publish succeeds
-> PUBLISHED

PROCESSING lease expires
-> event can be reclaimed

publish succeeds but mark-PUBLISHED step is lost
-> same eventId can be republished
```

### Multi-instance

Use real PostgreSQL behavior.

Test concurrent publishers and prove:

```text
claimed rows do not have conflicting active owners

expired leases recover

per-aggregate publication order is preserved
```

### Contract tests

Verify:

```text
required envelope fields
schemaVersion
eventType
aggregateId
UTC serialization
money representation
payload shape
no accidental entity serialization
```

### Kafka integration

Use real Kafka integration testing where practical, preferably Testcontainers.

Verify:

```text
correct topic
correct key
correct serialized envelope
same eventId on publisher retry
```

Avoid dozens of trivial mock-only tests.

---

## 30. Outbox Retention and Minimal Visibility

Outbox rows must not grow forever.

Sprint 6 should include a small bounded cleanup mechanism for:

```text
PUBLISHED rows older than configured retention
```

Rules:

```text
delete only PUBLISHED rows
use bounded batches
do not scan/delete the whole table in one transaction
retention must be comfortably longer than realistic replay/recovery windows
```

A starting retention such as `7+ days` may be reasonable for local/project
usage, but the exact number remains configurable and must not be treated as a
domain invariant.

Deleting an old `PUBLISHED` row also removes its historical
`deduplication_key`.

Important consequence:

```text
after cleanup, ON CONFLICT(deduplication_key) can no longer protect
against regeneration of that old logical event
```

This is acceptable only because the primary correctness guard is the domain
state machine / CAS transition itself.

The Outbox unique key is therefore a bounded final safety guard, not a
permanent exactly-once history.

Do not add a permanent dedup tombstone table in Sprint 6 merely to preserve
Outbox keys forever.

Retention must be comfortably longer than realistic publisher/replay/recovery
windows, while domain state remains the real protection against event
regeneration.

Minimal operational visibility should exist for:

```text
pending event count
age of oldest publishable PENDING event
expired PROCESSING lease count
```

If Micrometer/metrics infrastructure is already available, expose these as
metrics. Otherwise Sprint 6 may start with structured operational logs and
defer full dashboards/alerts to the Observability sprint.

Do not introduce a large observability stack solely for Outbox.

---

## 31. Explicit Sprint 6 Out of Scope

Sprint 6 does NOT include:

```text
Notification Service
Redis

Payment -> Booking confirmation via Kafka
Booking -> Flight reserve/release via Kafka
Stripe webhook via Kafka

Saga framework
generic distributed workflow engine

Event Sourcing
CQRS rewrite

Debezium / CDC

Schema Registry
Avro
Protobuf

Kafka transactions for DB/Kafka exactly-once claims

generic reconciliation engine

stale INITIALIZING reconciliation
UNKNOWN PaymentAttempt reconciliation
BookingConfirmation PENDING reconciliation worker
Refund UNKNOWN reconciliation worker
Booking EXPIRING reconciliation engine

full consumer retry/DLT architecture

Flight inventory events
PaymentAttempt event stream
generic audit microservice
analytics microservice

duplicate-financial-success automation

Redis-based messaging truth
```

---

## 32. Sprint 6 Implementation Strategy

Implementation must stay incremental.

Do not generate a large shared framework or many classes upfront.

### Phase 0 — Current Code Validation

Review actual current source before coding.

Confirm:

```text
Booking confirmation transaction boundary
Booking expiry finalization transaction boundary
Booking cancellation behavior
Payment financial success transaction boundary
Refund success transaction boundary
current schema/migration setup
current Docker setup
current Spring/Kafka-compatible versions

whether generic transitionStatus currently serves multiple unrelated transitions

where dedicated semantic methods should replace or wrap generic transitions:
confirmPayment(...)
completeExpiry(...)
completeCancellation(...)
or current equivalents

whether BookingExpired payload can be fully constructed/serialized
before Flight.releaseSeats()
```

If current code conflicts with Sprint 5 canonical design:

```text
stop
identify discrepancy
resolve explicitly
```

Do not silently adapt around it.

### Terminal-transition guard

If the current generic `transitionStatus(...)` method is still used by many unrelated transitions, do not put Outbox logic inside it.

Introduce/confirm semantic finalization methods such as:

```text
confirmPayment(...)
completeExpiry(...)
completeCancellation(...)
```

and consider making the generic transition method reject terminal event-producing targets:

```text
CONFIRMED
EXPIRED
CANCELLED
```

so future code cannot bypass the required Outbox path accidentally.

This guard should be implemented only after verifying the latest call sites.

---

### Phase 1 — Lock Event Contracts

Finalize:

```text
BookingConfirmed v1
BookingExpired v1
BookingCancelled v1
PaymentSucceeded v1
PaymentRefunded v1
```

Finalize:

```text
booking.events.v1
payment.events.v1
```

Finalize exact payload fields.

Do not add speculative payload data.

---

### Phase 2 — Booking Outbox Schema

Introduce Booking-side Outbox persistence only.

Lock:

```text
table
constraints
indexes
status model
deduplication key
UTC behavior
migration mechanism
```

No publisher yet if the persistence model is not proven.

---

### Phase 3 — BookingConfirmed Atomicity

Integrate only:

```text
Booking CONFIRMED
+
BookingConfirmed OutboxEvent
```

inside the same local transaction.

Add atomicity and replay tests.

---

### Phase 4 — BookingExpired Atomicity

Integrate only:

```text
EXPIRING -> EXPIRED
+
BookingExpired OutboxEvent
```

after successful seat release.

Add failure/ambiguity tests.

---

### Phase 5 — Outbox Publisher

Implement incrementally:

```text
bounded batch query
claim
SKIP LOCKED
lease
per-aggregate ordering
COMMIT
Kafka send
mark success/failure
lease recovery
backoff
```

No DB transaction around Kafka.

---

### Phase 6 — Kafka Integration Tests

Prove:

```text
topic
key
serialization
retry
duplicate publish window
broker unavailable recovery
```

No permanent fake logging consumer.

---

### Phase 7 — Payment Code Validation

Before adding Payment events, re-review current:

```text
financial success
duplicate financial success
webhook idempotency
Booking confirmation orchestration
refund claim
refund success
```

`PaymentSucceeded` must be inserted only on the first canonical:

```text
Payment PENDING -> SUCCEEDED
```

transition inside the verified financial-success transaction.

These must not generate a new logical `PaymentSucceeded` event:

```text
duplicate webhook
canonical success replay
Payment already SUCCEEDED
non-canonical second provider success
```

The `payment-succeeded:{paymentId}` deduplication key is the final DB guard, not
the primary mechanism for identifying the canonical transition.

Do not alter Sprint 5 behavior.

---

### Phase 8 — Payment Outbox

Add:

```text
PaymentSucceeded
PaymentRefunded
```

inside their correct local transactions.

Add duplicate-webhook/refund-replay tests.

---

### Phase 9 — Multi-Instance / Concurrency Tests

Validate:

```text
two publisher instances
SKIP LOCKED behavior
lease recovery
per-aggregate order
duplicate publish after crash window
one in-flight event per aggregate
intentional head-of-line blocking
```

Also validate the ordering assumption explicitly:

```text
outbox_sequence is NOT treated as commit order

sequence allocation may precede commit

same-aggregate correctness comes from domain serialization/CAS
before publisher ordering is applied
```

Required business-level concurrency cases include:

```text
Booking confirm vs expiry
Booking cancel vs expiry
duplicate/concurrent confirmation

PaymentSucceeded must exist before PaymentRefunded can validly occur
```

---

### Phase 10 — Finalize Sprint Documentation

Only after implementation is stable:

Create/update:

```text
SPRINT6_FINAL_CANONICAL_REFERENCE.md
```

Create a separate:

```text
SPRINT6_FINAL_FAILURE_MATRIX.md
```

only if the implemented failure model is complex enough to justify a second canonical document.

Archive or clearly mark this working file as superseded.

---

## 33. Current Source Files Needed Before Coding

### Booking Service — first priority

Please review current versions of:

```text
Booking.java
BookingStatus.java

BookingRepository.java

BookingTransactionService.java
BookingTransactionServiceImpl.java

BookingExpirationServiceImpl.java

Booking confirmation-related service/controller

Booking cancellation-related service if present

current Booking SQL/migrations/schema scripts
```

Primary questions:

```text
Where exactly is PAYMENT_PENDING -> CONFIRMED committed?

Where exactly is EXPIRING -> EXPIRED committed?

Are those transitions direct JPA entity updates, native/bulk CAS queries,
or transaction-service methods?

How is Booking replay handled?

How does cancellation currently work?
```

---

### Payment Service — after Booking-side design is locked

Review current:

```text
Payment.java
PaymentAttempt.java

PaymentStatus.java
PaymentAttemptStatus.java
BookingConfirmationStatus.java
RefundStatus.java

PaymentRepository.java
PaymentAttemptRepository.java

PaymentTransactionService.java
PaymentTransactionServiceImpl.java

StripeCheckoutCompletedHandlerImpl.java

BookingConfirmationOrchestratorImpl.java

BookingRejectedRefundService.java

StripeWebhookEvent.java
StripeWebhookEventRepository.java
webhook processor/service
```

Primary questions:

```text
Where exactly does verified financial success commit?

Can duplicate webhook execution reach the success transition twice?

Where exactly does refund SUCCEEDED commit?

Does refund replay reach the final transition twice?

Are current transaction boundaries compatible with same-TX Outbox insert?
```

---

### Flight Service

Not a producer in Sprint 6.

Only inspect enough current code to validate Booking synchronous semantics:

```text
reserveSeats(...)
releaseSeats(...)
internal controller/service
transaction/repository behavior
```

---

### Gateway

Not a Sprint 6 domain producer or consumer.

Only inspect later if correlation propagation is needed:

```text
CorrelationIdFilter
TraceIdFilter
GatewayFilter
SecurityConfig
route config
```

---

### Cross-Cutting Files

Before Kafka infrastructure work:

```text
root pom.xml

booking-service/pom.xml
payment-service/pom.xml

booking application.properties/yml
payment application.properties/yml

docker-compose.yml

existing Flyway/Liquibase/SQL migration files
```

---

## 34. Open Decisions — Do Not Lock Yet

These require current source review:

```text
1. Whether Flyway formally starts in Sprint 6.

2. Exact Outbox physical table design.

3. Exact claim SQL for:
   SKIP LOCKED
   + per-aggregate ordering
   + lease recovery.

4. Exact batch size / poll interval / backoff values.

5. Exact correlationId propagation mechanism.

6. Exact payload fields required by future Notification beyond the minimal v1 contracts.

7. Whether shared event-envelope code belongs in a small shared library
   or should remain duplicated initially.
```

Do not overengineer these before actual code review.

---

## 35. Sprint 6 Working Definition of Done

Sprint 6 is complete only when:

```text
1. BookingConfirmed is atomically persisted with its Outbox event.

2. BookingExpired is atomically persisted with its Outbox event.

3. BookingCancelled is atomically persisted with its Outbox event.

4. PaymentSucceeded is atomically persisted with its Outbox event.

5. PaymentRefunded is atomically persisted with its Outbox event.

6. Kafka publication happens only after local DB commit.

7. No DB transaction is held around Kafka.

8. Publisher works safely with multiple service instances.

9. PROCESSING lease recovery is proven.

10. Publisher result updates are fenced by a per-claim `lockToken`; `lockedBy` is diagnostic only.

11. At most one event is in-flight per aggregate.

12. Intentional per-aggregate head-of-line blocking is tested.

13. Per-aggregate publish ordering is proven under the documented domain-serialization assumption.

14. Outbox writer refuses to run outside the owning business transaction.

15. Booking expiry payload serialization occurs before the Flight release side effect where feasible.

16. Duplicate publication is tolerated by contract.

17. Kafka outage does not corrupt or roll back business truth.

18. Existing Sprint 5 synchronous confirmation/payment/refund flows remain intact.

19. Bounded cleanup prevents unbounded growth of PUBLISHED rows.

20. Minimal Outbox backlog/lease visibility exists.

21. Meaningful Postgres/Kafka integration tests pass.

22. No unnecessary consumer/DLQ/Saga infrastructure is introduced.

23. Final Sprint 6 canonical documentation reflects the actual implementation.
```

---

## 36. Final Working Mental Model

```text
SYNC PATH OWNS CORRECTNESS
==========================

Payment -> Booking start-payment
Payment -> Stripe
Stripe -> Payment webhook
Payment -> Booking confirm
Booking -> Flight reserve/release


ASYNC PATH PROPAGATES FACTS
===========================

Booking DB
   |
domain transition + OutboxEvent
   |
COMMIT
   |
Outbox Publisher
   |
Kafka: booking.events.v1


Payment DB
   |
domain transition + OutboxEvent
   |
COMMIT
   |
Outbox Publisher
   |
Kafka: payment.events.v1
```

Core rule:

> **Synchronous commands decide critical business outcomes. Kafka publishes committed facts for independent asynchronous consumers.**

---

## 37. Next Step

Before creating Sprint 6 implementation classes, review the current Booking source first.

Start with the files responsible for:

```text
PAYMENT_PENDING -> CONFIRMED

PENDING/PAYMENT_PENDING -> EXPIRING

EXPIRING -> EXPIRED
```

Then lock the Booking-side Outbox transaction boundary and schema before implementing any generic Kafka infrastructure.
