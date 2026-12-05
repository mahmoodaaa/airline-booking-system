# Incremental development infrastructure

Run Spring Boot applications from IntelliJ on the host. Docker runs infrastructure only.
No application images or production deployment are included here. Booking and Payment
Publishers are disabled by default; starting infrastructure alone does not publish events.

## Existing data stays where it is

The reviewed machine uses Windows `postgresql-x64-17` on `localhost:5432`.
Auth, Flight, Booking and Payment already target that server. Gateway has no database.
Leave those configurations and databases unchanged to keep using existing development data.

Compose project `airline-dev-infra` creates **separate, initially empty** databases on
15432–15435 and separately named volumes. Sprint 7 adds a NEW Notification database on
15436 under the separate `notifications` profile. The optional profiles make the choice
explicit. No host data directory, existing volume, dump, restore or init SQL is used.
Do not switch an existing IDE run configuration to these databases unintentionally.

| Application | Host app port | Existing DB | Optional Docker URL | Docker user |
|---|---:|---|---|---|
| Auth | 7171 | `localhost:5432/auth_service` | `jdbc:postgresql://localhost:15432/auth_service` | `auth_owner` |
| Flight | 7172 | `localhost:5432/flight_db` | `jdbc:postgresql://localhost:15433/flight_db` | `flight_owner` |
| Booking | 7173 | `localhost:5432/booking_db` | `jdbc:postgresql://localhost:15434/booking_db` | `booking_owner` |
| Payment | 7174 | `localhost:5432/payment_db` | `jdbc:postgresql://localhost:15435/payment_db` | `payment_owner` |
| Notification | 7175 | none; new service | `jdbc:postgresql://localhost:15436/notification_db` | `notification_owner` |
| API Gateway | 8080 | none | none | none |

Each service gets its own PostgreSQL container, credentials and volume. These are isolated
local development database owners, not a production least-privilege role setup.
PostgreSQL and Kafka published ports bind to loopback only.

## Start and inspect (PowerShell, repository root)

Start Docker Desktop, then:

```powershell
# Kafka only: continue using your existing Windows PostgreSQL databases.
docker compose -f infra/dev/compose.yml config --quiet
docker compose -f infra/dev/compose.yml up -d --wait kafka

# Optional: provision NEW isolated databases as well.
& ./infra/dev/Initialize-Secrets.ps1
docker compose -f infra/dev/compose.yml --profile databases config --quiet
docker compose -f infra/dev/compose.yml --profile databases up -d --wait

docker compose -f infra/dev/compose.yml --profile databases ps
docker compose -f infra/dev/compose.yml logs --tail 50 kafka
docker compose -f infra/dev/compose.yml exec -T booking-db pg_isready -U booking_owner -d booking_db
```

Password files live in ignored `infra/dev/.secrets/`; Compose mounts them using secrets and
PostgreSQL reads `POSTGRES_PASSWORD_FILE`. The initialization helper never overwrites a file.
Existing PostgreSQL volumes retain their initialized password: changing a file does not
change an existing database role password. Do not delete volumes to resolve a mismatch.
Keep secrets private; local Compose secrets are file mounts, not an encrypted secret vault.
Do not print resolved passwords or add password files to Git.

Optional non-secret overrides are listed in `.env.example`. If needed, copy it to
`infra/dev/.env` and consistently add `--env-file infra/dev/.env` to Compose commands.
Keep the project name fixed and never point these volume declarations at unrelated data.

## Kafka connectivity and topics

Host applications use **`localhost:19092`**. Container clients use `kafka:9092`.
Both listeners are advertised separately; the controller port is not exposed to the host.
Single-node KRaft and replication factor 1 are for development only.

Provision and inspect both topics (safe to repeat; mismatched existing partitions require review):

```powershell
& ./infra/dev/Initialize-Topics.ps1
```

Booking's producer uses `localhost:19092`, overridable with `KAFKA_BOOTSTRAP_SERVERS`.
After Kafka is healthy and the topic exists, keep the existing Booking IntelliJ run
configuration (including its selected database) and add these environment variables:

```text
KAFKA_BOOTSTRAP_SERVERS=localhost:19092
OUTBOX_PUBLISHER_ENABLED=true
```

Start Booking from IntelliJ. `OutboxPublisherJob` invokes a bounded batch with configurable
fixed delay; there is no HTTP trigger. Enabling it processes pending Outbox rows in the
database selected by that run configuration. Leave `OUTBOX_PUBLISHER_ENABLED` unset/false
to start Booking without Kafka and leave those events pending.

The Store commits claims before sending. Kafka sends and ACK waits run outside database
transactions; success/retry updates are fenced by the claim token. Expired leases are
recovered at the start of each batch. A shared two-thread scheduler lets the existing
Booking cleanup job run while Publisher is waiting for Kafka. Local overlapping batches
are also rejected by the Worker; multiple instances coordinate through PostgreSQL.
Do not increase the topic's partition count with an active backlog without reviewing key ordering.

## Optional IntelliJ database switch

Create a **new** IDE run configuration instead of overwriting the one using existing data.
Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, and
`SPRING_DATASOURCE_PASSWORD` to the selected Docker URL/user and that service's private
password file value. Spring environment overrides work even with the existing local profile.
Retain the service's current JWT, internal-service and Stripe settings; this setup does not
generate or rotate them. Gateway's downstream host URLs remain on 7171–7174.

Pointing a service at a NEW Docker database allows that service's normal schema initialization
to run there. Booking uses existing Flyway V1/V2/V3; no migration is executed by Compose.
Payment uses its own Flyway V1/V2 with explicit baseline only for reviewed legacy schemas; Auth/Flight retain their settings. This does not copy existing data.
Any actual migration from Windows PostgreSQL needs a separate reviewed backup/restore plan
and explicit approval before execution. It is not part of this setup.

## Stop without losing data

```powershell
docker compose -f infra/dev/compose.yml --profile databases stop
# To remove this project's containers/network while retaining named data volumes:
docker compose -f infra/dev/compose.yml --profile databases down
```

Never add `-v` / `--volumes`, run volume prune, or reset a database as part of this workflow.
Restart with the same startup commands; named volumes retain data. Do not change PostgreSQL
major versions or Kafka cluster identity on existing volumes as an implicit upgrade.

## Tests and packaging

```powershell
# Refresh the local parent POM before packaging other existing modules that resolve it from Maven's cache.
mvn -N install
mvn -pl services/booking-service,services/payment-service -am verify
```

Surefire runs `*Test`; Failsafe runs `*IT`. PostgreSQL tests create disposable Testcontainers
databases, never the host databases or these Compose volumes. Docker must be running.
Worker unit tests use controlled Kafka futures. `OutboxPublisherKafkaIT` uses a separate real
Kafka Testcontainer, PostgreSQL 17.12, the actual Worker/Store, and a test-only consumer.
It covers all three Booking events, broker pause/recovery, real ACK-update SQL failure and
same-ID redelivery, concurrent instances, ordering and stale tokens. The broker outage
affects only its disposable Testcontainer, never the Compose broker.
Scheduler unit tests use Spring's actual scheduling configuration. A full disabled-startup
test uses an unreachable Kafka address and proves pending rows remain unclaimed.

Default settings: Publisher disabled, fixed delay 1s, initial delay 1s, scheduler pool 2;
batch 5, lease 300s, ACK wait 35s, lease margin 30s, exponential
retry 1s–60s with jitter. Startup validates the entire batch budget against the actual
producer timeouts, including `max.block.ms`. The worker rejects ambient database transactions,
stops starting sends when its monotonic lease budget is insufficient, and leaves interrupted
or unrecorded ACK outcomes for lease recovery. An ACK recording failure never causes a blind
immediate resend. Producer idempotence does not remove the need for at-least-once handling.

Timing can be changed through `booking.outbox.publisher.*` Spring properties (including
`fixed-delay` and `initial-delay`). Keep the scheduling pool at least 2 when enabling the
Publisher alongside BookingCleanupJob. Published events are retained; no retention worker
or DLQ is installed. Payment has its own equivalent Publisher. Notification ingestion is
an independently enabled application introduced in Sprint 7 Phase 2, described below.

The publisher store deliberately fences ACK/retry using `PROCESSING + lockToken`, not
the lease deadline. An expired but unrecovered claim may still record its real ACK,
avoiding an unnecessary duplicate. Recovery clears the old token under a row lock;
after recovery or reclaim, both old ACK and old failure updates affect zero rows.
Lease expiry makes a row recoverable; it does not itself change its owner.
Database fencing cannot cancel a Kafka request already in flight. Delivery remains
at least once, and delayed duplicates need not retain physical arrival order.

Parent JAR configuration excludes private `application-local.properties/yml/yaml` resources
from newly packaged artifacts while retaining IDE/local configuration. Old JARs and ZIP
archives are not sanitized retroactively; rebuild before sharing and rotate credentials if
an old artifact containing them was distributed. Infrastructure secrets are outside module resources.

## Payment Publisher and canonical Sprint 6 documentation

The current reference is [SPRINT6_REFERENCE.md](../../docs/SPRINT-6/SPRINT6_REFERENCE.md),
with the [failure matrix](../../docs/SPRINT-6/SPRINT6_FAILURE_MATRIX.md) and
[validation evidence](../../docs/SPRINT-6/SPRINT6_VALIDATION.md). Both publishers use the
same proven protocol, but each reads only its own service database and uses its own key/topic.

`Initialize-Topics.ps1` provisions `booking.events.v1` and `payment.events.v1`, each with
three partitions and RF1 for local development. It never alters existing partition counts
or deletes records. If using an env file, pass the same file explicitly:

```powershell
& ./infra/dev/Initialize-Topics.ps1 -EnvFile ./infra/dev/.env
```

The original Sprint 6 verification did not migrate Windows `payment_db`. On 2026-12-04,
the user's separate approved local reset initialized that canonical database with the
official Flyway V1/V2 migrations, then passed Hibernate validation and Payment health.
No automatic baseline was used. This machine-specific result does not migrate another
developer's database: follow the [separate adoption procedure](../../docs/SPRINT-6/PAYMENT_DATABASE_ADOPTION.md)
or use a new isolated database with explicit approval. Existing backups remain outside Git.

For an intentionally NEW isolated development Payment database, create a separate IDE
run configuration, using the Docker database URL and its privately stored password:

```text
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:15435/payment_db
SPRING_DATASOURCE_USERNAME=payment_owner
SPRING_DATASOURCE_PASSWORD=<value from your private payment_db_password.txt>
KAFKA_BOOTSTRAP_SERVERS=localhost:19092
OUTBOX_PUBLISHER_ENABLED=true
```

Retain the existing private Stripe/JWT/internal-service configuration; never put secrets
in documentation or committed run configurations. Keep `spring.flyway.baseline-on-migrate=false`.
An empty database runs V1/V2 normally; a populated schema with no history must fail rather
than silently baseline. These instructions do not authorize resetting any populated database.

To run both publishers locally after selecting ready databases, start Kafka, provision both
topics, then launch Booking and Payment in separate IntelliJ run configurations. Add
`KAFKA_BOOTSTRAP_SERVERS=localhost:19092` and `OUTBOX_PUBLISHER_ENABLED=true` to each.
Leave the toggle false/unset to start either service without Kafka. Spring also supports
service-specific `booking.outbox.publisher.*` / `payment.outbox.publisher.*` properties;
for example `PAYMENT_OUTBOX_PUBLISHER_BATCHSIZE`, `PAYMENT_OUTBOX_PUBLISHER_LEASE`,
`PAYMENT_OUTBOX_PUBLISHER_ACKTIMEOUT`, and `PAYMENT_OUTBOX_PUBLISHER_FIXEDDELAY`.
Kafka producer overrides must still pass whole-batch lease/ACK timeout validation.
Environment names remove hyphens within a property element, following
[Spring Boot environment binding](https://docs.spring.io/spring-boot/reference/features/external-config.html#features.external-config.typesafe-configuration-properties.relaxed-binding.environment-variables).
Enabling a publisher drains real pending rows in the selected database: verify that database
selection before enabling it. Payment → Booking confirmation remains synchronous REST.

The Payment Kafka integration tests include verified signed Checkout success, duplicate
webhook handling, an unresolved refund followed by a GET-verified success without another
refund creation, and real Kafka delivery of both committed financial events. Broker outage,
ACK persistence failure, multiple instances, ordering and fencing use isolated containers.
Payment-to-Booking synchronization remains synchronous REST. Notification consumption is
introduced separately in Sprint 7 Phase 2; it does not replace financial commands.

## Notification foundation (Sprint 7 Phase 1)

The approved plan is [SPRINT7_REFERENCE.md](../../docs/SPRINT-7/SPRINT7_REFERENCE.md).
Phase 1 provides the module, three Notification-owned tables, Flyway V1, local Mailpit,
and configuration guards. Phase 2 adds durable Kafka ingestion and V2's semantic envelope.
It does **not** implement Auth contact resolution, rendered templates, an email worker or
delivery scheduler. Both execution flags are false by default; explicit consumer
enablement now works, while enabling delivery is still rejected.

Start only the NEW Notification database and Mailpit, leaving existing service databases
and volumes unchanged:

```powershell
& ./infra/dev/Initialize-Secrets.ps1
docker compose -f infra/dev/compose.yml --profile notifications config --quiet
docker compose -f infra/dev/compose.yml --profile notifications up -d --wait notification-db mailpit
docker compose -f infra/dev/compose.yml --profile notifications ps notification-db mailpit
```

The password helper also knows Notification and never overwrites existing secret files.
This profile reuses the existing PostgreSQL 17.12 image, adds `notification_data` and
`mailpit_data` volumes, and pins Mailpit to `axllent/mailpit:v1.34.0`. No forwarding or
relay configuration is supplied. New named volumes retain their own data across restarts.
It does not initialize, baseline or migrate the Windows Payment database.

Use a **new** IntelliJ run configuration for `NotificationServiceApplication`, or run
from the repository root after setting these environment variables:

```powershell
$env:NOTIFICATION_DB_URL = 'jdbc:postgresql://127.0.0.1:15436/notification_db'
$env:NOTIFICATION_DB_USERNAME = 'notification_owner'
$env:NOTIFICATION_DB_PASSWORD = [System.IO.File]::ReadAllText((Join-Path (Get-Location) 'infra/dev/.secrets/notification_db_password.txt')).Trim()
mvn -pl services/notification-service spring-boot:run
```

The password is assigned to the process environment without printing its value. Do not
paste it into committed files or command-line arguments. There is no default database
password. Keep the configured database set to the new Notification database.
Flyway baseline-on-migrate is false; clean is disabled; V1/V2 run on an empty Notification
database. Existing Notification V1 applies V2 without resetting rows. V1 was not edited.
A nonempty schema with no history is rejected rather than baselined.

Default application address: `http://127.0.0.1:7175/actuator/health`. Only health is exposed,
without details; no notification/customer API is implemented. SMTP and Kafka are not
required for disabled startup, but Notification PostgreSQL is required for Flyway/persistence.
No Auth URL, JWT, Stripe settings or real SMTP credentials are needed in Phase 1.

Mailpit UI: `http://127.0.0.1:8025`; host SMTP: `127.0.0.1:1025`; container SMTP: `mailpit:1025`.
The application accepts only loopback/`mailpit` SMTP host names and `MAILPIT` /
`local-mailpit` settings, with bounded connection/read/write timeouts. A remote SMTP
host, real destination or startup SMTP connection probe is rejected. This guard prevents
accidental remote configuration; it does not prove a loopback process is Mailpit. Keep
Mailpit relay/forwarding disabled. Real SMTP is a PLANNED final Sprint 7 phase, requiring
Mailpit E2E approval first; it is not implemented or enabled in the current service.

If `.env` changes Notification DB or Mailpit host ports, set `NOTIFICATION_DB_URL` and
`NOTIFICATION_SMTP_PORT` consistently for the application. `.env.example` lists the safe
non-secret defaults. Use `--env-file infra/dev/.env` consistently when selected.

Verify the current Notification suite, including Phase 1 regression:

```powershell
mvn -pl services/notification-service -am verify
```

Surefire runs configuration, validation and listener unit tests; Failsafe runs
`NotificationFoundationIT`, `NotificationIngestionIT` and `NotificationKafkaIngestionIT`
after packaging. Failsafe uses the original main classes
directory because the executable Boot JAR nests its classes. Testcontainers starts
PostgreSQL 17.12 and Mailpit on random ports, never the Compose or Windows databases.
The Spring application is tested with deliberately unreachable Kafka and SMTP addresses.
A separate test-only sender checks actual Mailpit capture; this is not a production worker.
Phase 2 tests also use a real isolated Kafka 4.2.1 container. No domain-email delivery
pipeline is implemented or claimed yet.

Stop these two services without deleting data:

```powershell
docker compose -f infra/dev/compose.yml --profile notifications stop notification-db mailpit
```

Do not run `down --volumes`, volume prune or change existing IDE service database URLs.

## Notification durable Kafka ingestion (Sprint 7 Phase 2)

Select the NEW Notification database as described above. Start the existing local Kafka
infrastructure and provision the two existing topics safely:

```powershell
docker compose -f infra/dev/compose.yml up -d --wait kafka
& ./infra/dev/Initialize-Topics.ps1
$env:KAFKA_BOOTSTRAP_SERVERS = 'localhost:19092'
$env:NOTIFICATION_CONSUMER_ENABLED = 'true'
$env:NOTIFICATION_CONSUMER_GROUP_ID = 'notification-service-local-v1'
$env:NOTIFICATION_DELIVERY_ENABLED = 'false'
mvn -pl services/notification-service spring-boot:run
```

Keep the group stable across restarts and shared by instances using the SAME Notification
database. Different environments need separate stable groups and separate databases.
Do not reset offsets on startup, create a random group per instance, or reuse committed
group offsets with a lost/empty Notification database without a reviewed restore/replay plan.

Explicit enablement now creates the raw-byte listener for `booking.events.v1` and
`payment.events.v1`. It validates the five existing v1 contracts and commits one inbox
entry plus one PENDING email intent before acknowledging the Kafka offset. PostgreSQL
unique constraints arbitrate concurrent duplicate eventIds. Matching semantic replays
create no extra intent; conflicts and invalid input are durably quarantined. The original
payload remains intact, while V2 stores a separately normalized semantic envelope for
comparison, including precise timestamps. Pre-existing/manual NULL comparison rows are
quarantined as `LEGACY_INBOX_UNVERIFIABLE` on replay rather than guessed to match.

Malformed UTF-8/JSON, tombstones, unsupported contracts and identity mismatches are stored
as raw bytes in `rejected_messages`, idempotently by topic/partition/offset. A reused
coordinate with different bytes is not acknowledged and does not overwrite evidence.
Database/COMMIT failures are never converted into invalid-input quarantine or a successful
error-handler recovery. They retry with a one-second pause by default, indefinitely,
without acknowledging or skipping the failed record. The resume timer is internal Kafka
backoff infrastructure, not an email scheduler.

The custom factory forces byte-array deserializers, auto-commit off, one record per poll,
manual immediate/synchronous acknowledgements, no asynchronous ACKs and no assignment
offset commits. Boot properties attempting to enable auto-commit or String deserialization
do not override these safety settings. `notification.consumer.retry-delay` is configurable
between 1ms and 60s; use its 1s default for normal local operation.

Inspect metadata without printing payloads or private recipient data:

```sql
SELECT event_id, event_type, topic, partition_id, offset_value, received_at
FROM consumed_events ORDER BY received_at;

SELECT status, count(*) FROM email_notifications GROUP BY status;

SELECT topic, partition_id, offset_value, reason_code, rejected_at
FROM rejected_messages ORDER BY rejected_at;
```

This stage performs no Auth lookup, recipient resolution, template rendering or SMTP
delivery. Intents have no recipient/content snapshot yet. Mailpit sending remains disabled;
trying to enable delivery still fails startup. Stop ingestion with a normal service shutdown
or restart with `NOTIFICATION_CONSUMER_ENABLED=false`, retaining both database and group.

The Kafka tests inspect committed broker offsets, force real PostgreSQL insertion and
deferred COMMIT failures, and exceed the default error-recovery threshold without skipping.
They stop/recreate consumers after a DB commit but before ACK for both valid and quarantined
records, verify replay idempotency, and coordinate two real consumers on duplicate identity.
All resets, SQL fault triggers and fixture schemas are confined to disposable test databases
and the disposable Kafka broker, never the development Compose broker or Windows databases.
