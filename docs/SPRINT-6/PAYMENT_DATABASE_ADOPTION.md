# Payment database adoption — procedure only, NOT executed

The existing Windows `localhost:5432/payment_db` is outside the implementation/test
databases. Do not run these steps as an application-startup convenience. Approval to
implement and verify the publisher is not approval to migrate this existing database.

## Preconditions for a separately approved adoption

1. Stop Payment writers/webhook delivery to this instance in a coordinated maintenance
   window. Keep the publisher disabled. Ensure another old Payment instance cannot commit
   transitions without outbox rows during cutover.
2. Take a logical backup of the existing database to an explicitly selected private path.
   Verify restoration into a NEW disposable PostgreSQL 17 database; never overwrite the
   original to test a restore. Preserve rows, UUIDs, provider references, versions and timestamps.
3. Inspect the target host/port/database, schema, history, constraints and indexes. The
   reviewed legacy shape has four tables, no flyway_schema_history/outbox_events, and a
   payments_status_check allowing PENDING, SUCCEEDED and legacy REFUNDED. Compare all
   columns/types/nullability and existing UNIQUE/FK/CHECK constraints to V1 and the frozen
   legacy fixture. Hibernate validate does not validate every CHECK constraint's meaning.
4. Audit canonical attempts, orphan references, active attempts, refunds and status values.
   If any REFUNDED or another unsupported financial status exists, STOP for financial review.
   Do not rewrite it automatically. An unexpected schema or existing Flyway history needs
   a revised plan, not automatic baseline/repair/clean.
5. Rehearse explicit baseline 1 and V2 migration against the restored copy, start the new
   application with ddl-auto=validate, and compare every pre-existing row before/after.
   New outbox/history rows are the only intended additions; the status CHECK is deliberately
   narrowed. V2 takes an ACCESS EXCLUSIVE payments lock, so use the maintenance window.

## Command template after separate approval

Use a Flyway CLI version compatible with the Boot-managed Flyway used in the verified
build. Place the reviewed V1/V2 SQL files in the supplied migration directory. Pass the
credential through an approved private mechanism, not a committed file or command argument.
These are templates, not commands executed by this implementation:

```powershell
# Set these only for the specifically approved target; verify before any write.
$env:FLYWAY_URL = 'jdbc:postgresql://localhost:5432/payment_db'
$env:FLYWAY_USER = '<approved database migration user>'
# FLYWAY_PASSWORD is supplied privately. Never print it.
flyway '-locations=filesystem:services/payment-service/src/main/resources/db/migration' info
flyway '-locations=filesystem:services/payment-service/src/main/resources/db/migration' '-baselineVersion=1' baseline
flyway '-locations=filesystem:services/payment-service/src/main/resources/db/migration' validate
flyway '-locations=filesystem:services/payment-service/src/main/resources/db/migration' migrate
flyway '-locations=filesystem:services/payment-service/src/main/resources/db/migration' info
```

Check each command's exit code before proceeding; stop on any failure. Baseline records a
marker and skips V1; it does not inspect schema equivalence. V2 must be the only SQL migration
executed on this reviewed legacy shape. The normal application keeps baseline-on-migrate=false,
clean-disabled=true and ddl-auto=validate. No Flyway CLI or baseline execution was added to
normal startup or Docker Compose.

After adoption, compare preserved rows, constraints and Flyway results, then start Payment
with publisher disabled and verify the synchronous Stripe/Booking flow. Provision the topic
and explicitly enable the publisher only after DB verification. Clear process-scoped Flyway
credentials when finished. Rollback planning must consider real Stripe actions and already
published events; a database restore alone cannot roll external financial effects back.

For a NEW isolated Docker/Testcontainers database, no baseline is needed: V1 and V2 run
normally. Do not redirect an existing IDE configuration to that empty database unintentionally.
There is no historical PaymentSucceeded backfill in this implementation.
