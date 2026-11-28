# Payment Outbox

This change stores `PaymentSucceeded` and `PaymentRefunded` atomically with their
financial transitions. Payment-to-Booking confirmation remains synchronous REST.
This file records the foundation/atomicity milestone. The publisher is now implemented;
the canonical current reference is [SPRINT6_REFERENCE.md](../../docs/SPRINT-6/SPRINT6_REFERENCE.md),
with [final verification](../../docs/SPRINT-6/SPRINT6_VALIDATION.md). No refund recovery scheduler exists.

## Database adoption

The reviewed Windows database at `localhost:5432/payment_db` is populated and has
no Flyway history. **No baseline or migration has been executed against it by this
implementation.** Verification uses disposable PostgreSQL 17 Testcontainers only.

- V1 creates the four Sprint 5 tables on an empty database.
- An existing database must be inspected before explicitly recording a Flyway
  baseline at version 1. Baselining records history; it does not verify or repair
  the schema. Do not baseline an unknown schema or silently skip V1.
- V2 locks `payments`, rejects unsupported legacy financial statuses, replaces
  the known legacy status CHECK, and creates the outbox in one PostgreSQL
  transaction. It does not rewrite financial data or backfill historical events.
- `baseline-on-migrate=false`, `clean-disabled=true`, and `ddl-auto=validate` are
  deliberate. Starting the new application against the unbaselined populated
  Windows database will fail safely until its adoption is separately authorized.
- Before that adoption, preserve a backup, compare the actual schema to the
  legacy fixture/V1, review statuses and canonical references, and coordinate
  Payment writers so old code cannot commit financial transitions without an
  outbox event during rollout. Baseline 1 only after those checks, then migrate.
  Do not use Hibernate update, Flyway repair, or clean to hide schema differences.

The migration tests cover both fresh creation and explicit legacy baseline,
compare every field of populated legacy rows before/after, and prove unsupported
`REFUNDED` data aborts V2 without rewriting rows or removing the old CHECK.

## Financial transactions

`markPaymentSucceededFromWebhook` retains its Payment row lock and validation.
Only the first canonical `PENDING -> SUCCEEDED` branch appends `PaymentSucceeded`.
Same-attempt replay does not append; another real successful attempt retains its
financial truth without replacing the canonical attempt or adding another event.

`markRefundSucceeded` appends `PaymentRefunded` in the same `REQUIRES_NEW`
transaction as `refund_status=SUCCEEDED`. Payment itself remains `SUCCEEDED`.
The JDBC writer requires an existing transaction (`MANDATORY`). Serialization,
insertion, and unexpected deduplication conflicts roll back the financial update.
Snapshots are refreshed after flushing so payload time and `occurred_at` use the
same persisted microsecond timestamp, interpreted in UTC, without another clock.

Events use aggregate type `PAYMENT`, key `paymentId`, and topic intent
`payment.events.v1`. Deduplication keys are `payment-succeeded:{paymentId}` and
`payment-refunded:{paymentId}`. Monetary amounts use a decimal string. The refund
contract describes only the existing single full technical compensation refund.

## Unresolved Stripe refunds

Previously, a Refund ID alone was treated as success. Creation now returns a
provider observation: `succeeded`, unresolved, or definitively failed/canceled.
`pending`, `requires_action`, missing status, and unrecognized future statuses
remain unresolved; they are never emitted as `PaymentRefunded` or marked FAILED.

Only the first `NOT_STARTED` claim authorizes creation. It uses the original
deterministic provider idempotency key and adds `technical_refund_key` metadata.
Any usable correlated Refund ID is committed before finalizing its observed
outcome. Thus terminal outbox failure does not discard that reference.

On an existing webhook retry (or another explicit invocation of the same technical
refund service), known IDs are retrieved with a Stripe GET. If creation's response
was lost before storing an ID, a bounded list by PaymentIntent may recover exactly
one metadata-correlated refund. Multiple, truncated, or uncorrelated results stay
unresolved. A missing result does **not** authorize another POST, even after the
provider's idempotency retention expires. Failed retrieval is not proof of failed
refund. All provider calls are outside Payment DB transactions; ambient
transactions are rejected before claiming.

This prioritizes avoiding duplicate refunds over automatic recovery of an
unverifiable creation. A crash after claim but before sending, an old untagged
refund, or a missing provider result may require manual financial review.
`requires_action` may need provider-directed action. There is no autonomous
progress after webhook retries stop; no broad reconciliation subsystem was added.
Existing five-minute stale-PENDING reclaim behavior is retained, but reclaimed
work reads existing provider state rather than creating another refund.
A recent PENDING claim now signals a retryable conflict instead of returning a
successful no-op. This prevents an early webhook retry after a DB result failure
from marking the inbox PROCESSED while the refund still needs finalization.

## Verification

From the repository root, with Docker running:

```powershell
mvn -B -ntp -pl services/payment-service -am verify
```

Surefire runs unit tests and Failsafe explicitly runs `*IT`. Stripe and Booking
network clients are test doubles; financial state, inbox/outbox persistence,
transactions, constraints, replay, migrations, and concurrent claims use real
PostgreSQL. Signed webhook integration tests use the actual Stripe verifier.

Foundation milestone Maven `verify`: **122 passed, 1 skipped, 0 failures/errors**.
Surefire discovered 93 tests (92 passed; the existing disabled context smoke test
was skipped). Failsafe ran all 30 integration tests: 27 financial/outbox tests and
3 migration tests. PostgreSQL containers reported version 17.11. Booking tests
were not rerun in this Payment-only round; Booking migration hashes were unchanged.

## Files in this patch

All paths are relative to `services/payment-service/`.

- `PAYMENT_OUTBOX.md`
- `pom.xml`
- `src/main/java/com/project/paymentservice/gateway/model/RefundResult.java`
- `src/main/java/com/project/paymentservice/gateway/PaymentGateway.java`
- `src/main/java/com/project/paymentservice/gateway/stripe/StripePaymentGateway.java`
- `src/main/java/com/project/paymentservice/gateway/stripe/StripeRefundClient.java`
- `src/main/java/com/project/paymentservice/outbox/event/PaymentRefundedPayload.java`
- `src/main/java/com/project/paymentservice/outbox/event/PaymentSucceededPayload.java`
- `src/main/java/com/project/paymentservice/outbox/PaymentOutboxEventFactory.java`
- `src/main/java/com/project/paymentservice/outbox/writer/impl/JdbcTemplateOutboxWriter.java`
- `src/main/java/com/project/paymentservice/outbox/writer/OutboxAppendRequest.java`
- `src/main/java/com/project/paymentservice/outbox/writer/OutboxAppendResult.java`
- `src/main/java/com/project/paymentservice/outbox/writer/OutboxWriter.java`
- `src/main/java/com/project/paymentservice/service/impl/BookingRejectedRefundService.java`
- `src/main/java/com/project/paymentservice/service/impl/PaymentTransactionServiceImpl.java`
- `src/main/java/com/project/paymentservice/service/model/RefundClaim.java`
- `src/main/java/com/project/paymentservice/service/PaymentTransactionService.java`
- `src/main/resources/application.properties`
- `src/main/resources/db/migration/V1__baseline_payment_schema.sql`
- `src/main/resources/db/migration/V2__align_payment_status_and_create_outbox.sql`
- `src/test/java/com/project/paymentservice/gateway/stripe/StripeRefundGatewayTest.java`
- `src/test/java/com/project/paymentservice/outbox/PaymentOutboxIT.java`
- `src/test/java/com/project/paymentservice/schema/PaymentSchemaMigrationIT.java`
- `src/test/java/com/project/paymentservice/service/impl/BookingRejectedRefundServiceTest.java`
- `src/test/resources/schema/legacy_payment_schema.sql`
