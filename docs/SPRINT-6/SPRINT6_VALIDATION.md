# Sprint 6 — final implementation validation

Verified on 2026-11-22. This is execution evidence, not a substitute for the
[canonical reference](SPRINT6_REFERENCE.md) or [failure matrix](SPRINT6_FAILURE_MATRIX.md).

## Actual Maven execution

```powershell
mvn -B -ntp '-Dmaven.repo.local=C:\Users\USER\.m2\repository' -pl services/booking-service,services/payment-service -am verify
```

Result: **BUILD SUCCESS**, approximately 2 minutes 53 seconds. Maven ran from a
temporary source snapshot to avoid the previously observed concurrent IntelliJ `target`
interference. The root/module POMs and common-lib/Booking/Payment source and test resources
were copied, excluding private application-local configuration. SHA-256 comparison of
all 216 copied inputs against the workspace after verification found **zero differences**.

Execution directory on the reviewed machine:
`C:\Users\USER\AppData\Local\Temp\airline-sprint6-final-verify-f4372c6953114a99b5ad752d43d7369e`

Evidence there: `verify.log`, `source-manifest.json`, and each service's
`target/surefire-reports` and `target/failsafe-reports`. Temporary artifacts may be removed
by ordinary OS cleanup; the command above reproduces the verification with Docker running.

| Service | Surefire discovered | Unit passed | Unit skipped | Failsafe integration passed | Failures/errors |
|---|---:|---:|---:|---:|---:|
| Booking | 129 | 129 | 0 | 98 | 0 |
| Payment | 132 | 131 | 1 | 61 | 0 |
| Total | 261 | 260 | 1 | 159 | 0 |

**419 passed, one skipped.** The skipped case is the pre-existing disabled
`PaymentServiceApplicationTests.contextLoads`; it was not silently re-enabled or counted
as a pass. Payment's real application startup is exercised by the other integration tests,
including the random-port HTTP test and disabled-publisher startup test. Failsafe's
integration-test and verify goals actually executed; `*IT` discovery was not assumed from
Surefire. No required integration test was skipped for Docker availability.

## Payment integration evidence

| Class | Executed tests | Evidence |
|---|---:|---|
| PaymentOutboxIT | 27 | Committed financial/inbox/outbox state, first canonical success, replay/concurrency, serialization/insert/dedup rollback, retained refund reference, unresolved refunds, signed webhooks |
| PaymentSchemaMigrationIT | 3 | Fresh V1/V2, explicit baseline of populated legacy fixture, unchanged legacy rows, unsupported status abort without data rewrite |
| StripeWebhookConcurrencyIT | 3 | Actual HTTP 503 with unchanged owner snapshot, owner failure then safe retry, completed replay 200, no duplicate financial event/refund creation, invalid signature 400 |
| JdbcOutboxPublisherStoreIT | 19 | Actual PostgreSQL claims/commits, concurrent owners, head blocking, SKIP LOCKED, lease recovery, stale-token fencing and ACK/recovery races |
| OutboxPublisherKafkaIT | 8 | Real Kafka delivery and consumer offsets, both financial contracts, broker pause/recovery, real ACK-update SQL failure, concurrency/ordering/fencing, signed financial webhook through Kafka |
| OutboxPublisherDisabledIT | 1 | Real app startup with unreachable Kafka and pending rows unclaimed |

Payment Kafka tests use PostgreSQL `postgres:17.12-alpine3.23`, Kafka `apache/kafka:4.2.1`,
the real Store, worker, producer and a test-only consumer. The pause/unpause outage affects
only the disposable Kafka Testcontainer. The ACK-result failure is injected by a PostgreSQL
trigger; the consumer receives a second record with the **same eventId** after lease recovery.
No immediate resend occurs while the first claim is still active. Contract assertions compare
all eight envelope fields with the stored row, including UTC occurredAt and JSON object payload.

The financial-to-Kafka test verifies a real signed Checkout webhook, the canonical success
transaction, REST Booking rejection at a mocked external client, and a pending Stripe refund.
It publishes PaymentSucceeded, reads a later succeeded result for the existing Refund ID,
replays the webhook, then publishes exactly one PaymentRefunded. The real consumer proves
both use the paymentId key, the same partition and increasing offsets. Stripe creation is
invoked once and retrieval once. Stripe responses/Booking HTTP clients are test doubles;
this does not claim live Stripe financial execution.

Booking's full 227-test regression includes its three terminal atomicity paths, PostgreSQL
Store, eight real Kafka cases, scheduler/cleanup coexistence and disabled startup. Existing
legacy Booking PostgreSQL tests still use PostgreSQL 16; publisher tests use PostgreSQL 17.
Payment financial tests use PostgreSQL 17. No applied migration was edited to align versions.

## Local infrastructure and review evidence

The existing `airline-dev-infra` Kafka service was started and became healthy on
`localhost:19092`. `Initialize-Topics.ps1` inspected the existing Booking topic and created
`payment.events.v1`. Both have three partitions, RF1 and a leader/ISR on every partition.
Running the helper a second time succeeded without replacing topics or changing IDs,
partitions or records. No database profile or Windows database migration was run.

Final review checked short Store transactions, committed claims before Kafka, ambient
transaction rejection, separate ACK/DB failure handling, token revocation, lease budget,
shutdown/interruption, persisted identity, safe diagnostic codes, opt-in scheduling and
service independence. No new common messaging framework or business-state refactor was added.
The service-local publisher code intentionally follows Booking's proven implementation.

No private application-local configuration was Git tracked. Newly packaged Booking and
Payment JARs each contained the publisher and **zero application-local properties/YAML
entries**. Private inputs were also excluded from the verification snapshot. Existing
private IDE configuration was preserved; historical artifacts are not retroactively sanitized.

Booking migration SHA-256 values remained:

```text
V1 7B1CFC59C6B9D2F4ECAD471778E46D6A2D306F47C66BE83BE787526DF910FBC4
V2 4631DD36C494D73A99BEB169E755FBA94C8C145DC00271462991BBF4A82AE59E
V3 5358AF4FBA7C67E001945B6546D22976641A746273D5091B7656CEA15F304EB0
```

The existing Windows payment_db remains outside this work. Migration readiness is proven
against disposable databases; actual adoption requires the separately approved
[procedure](PAYMENT_DATABASE_ADOPTION.md). No baseline, migration, reset, commit or push
was performed against that existing database/repository history.

## Closure assessment

Sprint 6 implementation is ready to close: Booking and Payment financial/domain event
atomicity and both PostgreSQL-to-Kafka publishers are implemented and verified. This does
not mean Windows payment_db has been upgraded, a production deployment is complete, or
delivery is end-to-end exactly once. The manual recovery/retention/consumer limitations
in the canonical reference remain deliberate scope boundaries, not unexecuted required tests.

## Exact files changed in the final implementation round

This list compares content to the start of this round; earlier uncommitted Sprint 6 work is preserved.

| Change | Repository-relative path |
|---|---|
| Added | `docs/SPRINT-6/PAYMENT_DATABASE_ADOPTION.md` |
| Added | `docs/SPRINT-6/SPRINT6_FAILURE_MATRIX.md` |
| Added | `docs/SPRINT-6/SPRINT6_REFERENCE.md` |
| Added | `docs/SPRINT-6/SPRINT6_VALIDATION.md` |
| Modified | `docs/SPRINT-6/SPRINT6_WORKING_DESIGN (2).md` |
| Modified | `docs/SPRINT-6/SPRINT6_WORKING_DESIGN_REV2.md` |
| Added | `infra/dev/Initialize-Topics.ps1` |
| Modified | `infra/dev/README.md` |
| Modified | `services/payment-service/PAYMENT_OUTBOX.md` |
| Modified | `services/payment-service/pom.xml` |
| Added | `services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/ClaimedOutboxEvent.java` |
| Added | `services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/JdbcOutboxPublisherStore.java` |
| Added | `services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/OutboxPublisher.java` |
| Added | `services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/OutboxPublisherProperties.java` |
| Modified | `services/payment-service/src/main/java/com/project/paymentservice/PaymentServiceApplication.java` |
| Added | `services/payment-service/src/main/java/com/project/paymentservice/scheduler/OutboxPublisherJob.java` |
| Modified | `services/payment-service/src/main/resources/application.properties` |
| Added | `services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/JdbcOutboxPublisherStoreIT.java` |
| Added | `services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/OutboxPublisherDisabledIT.java` |
| Added | `services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/OutboxPublisherKafkaIT.java` |
| Added | `services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/OutboxPublisherPropertiesTest.java` |
| Added | `services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/OutboxPublisherTest.java` |
| Added | `services/payment-service/src/test/java/com/project/paymentservice/scheduler/OutboxPublisherJobTest.java` |
