# Incremental development infrastructure

Run Spring Boot applications from IntelliJ on the host. Docker runs infrastructure only.
No application images or production consumers are included here. Booking and Payment
Publishers are disabled by default; starting infrastructure alone does not publish events.

## Existing data stays where it is

The reviewed machine uses Windows `postgresql-x64-17` on `localhost:5432`.
Auth, Flight, Booking and Payment already target that server. Gateway has no database.
Leave those configurations and databases unchanged to keep using existing development data.

Compose project `airline-dev-infra` creates **separate, initially empty** databases on
15432–15435 and separately named volumes. The optional `databases` profile makes the
choice explicit. No host data directory, existing volume, dump, restore or init SQL is used.
Do not switch an existing IDE run configuration to these databases unintentionally.

| Application | Host app port | Existing DB | Optional Docker URL | Docker user |
|---|---:|---|---|---|
| Auth | 7171 | `localhost:5432/auth_service` | `jdbc:postgresql://localhost:15432/auth_service` | `auth_owner` |
| Flight | 7172 | `localhost:5432/flight_db` | `jdbc:postgresql://localhost:15433/flight_db` | `flight_owner` |
| Booking | 7173 | `localhost:5432/booking_db` | `jdbc:postgresql://localhost:15434/booking_db` | `booking_owner` |
| Payment | 7174 | `localhost:5432/payment_db` | `jdbc:postgresql://localhost:15435/payment_db` | `payment_owner` |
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
Publisher alongside BookingCleanupJob. Published events are retained; no retention worker,
DLQ or Notification consumer is installed. Payment has its own equivalent Publisher.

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

Payment's Windows database at `localhost:5432/payment_db` is still unbaselined and has NOT
been migrated by this work. Do not start the new Payment service against it yet. The
[separate adoption procedure](../../docs/SPRINT-6/PAYMENT_DATABASE_ADOPTION.md) requires
explicit approval and a backup/restore rehearsal. Publisher code completion does not
mean that the existing Windows database has been upgraded.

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
No production consumer or Payment-to-Booking Kafka synchronization is installed.
