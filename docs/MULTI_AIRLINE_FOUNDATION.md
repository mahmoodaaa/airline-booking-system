# Multi-Airline Foundation

Scope: Flight Airlines, scheduled-flight identity/timezones, clean-schema Flyway,
trusted Booking snapshots and the post-reservation failure boundary.
Canonical database reset, migrations and seed were approved and completed on 2026-12-07.
One Stripe Test Mode Checkout is prepared; financial E2E confirmation awaits the user's browser payment.
Auth, Payment financial behavior, Kafka infrastructure and Notification schemas are unchanged.

## Domain and contracts

- Airline has an immutable internal uppercase alphanumeric code (2–8 characters),
  name and ACTIVE/INACTIVE status. The code is not an IATA certification and does
  not impose a flight-number prefix.
- Airline administration is ADMIN-only in Flight and Gateway. Inactive Airlines
  cannot schedule new flights; existing Flight statuses remain authoritative.
- Flight creation requires airlineId and offset-aware ISO departureTime/arrivalTime.
  Schedule timestamps are stored as UTC; public Flight times include the UTC offset.
- serviceDate is the original departure-airport local date, calculated on the server.
  departureTimezone records the validated IANA zone used for that calculation.
- DB uniqueness is (airline_id, flight_number, service_date), including cancelled flights.
  Search date means the local service date, not a UTC calendar day.
- Internal reserve retains UTC LocalDateTime fields and adds airlineId/code/name.
  Booking persists these trusted values without an additional HTTP call and returns
  airlineSnapshot. All-null historical/IN_PROGRESS snapshots remain readable.
- Snapshot validation/mapping and finalization share the existing compensation boundary.
  Confirmed non-finalization permits one release; ambiguous persistence or release
  requires reconciliation and never triggers a blind retry.
- Booking requests, idempotency hashing, ownership, PENDING-only cancellation, Payment
  amount ownership, verified Stripe handling and atomic state/Outbox writes are unchanged.

## Migrations and rehearsals

Flight has a new fresh-schema V1. Booking keeps V1–V3 and adds V4 snapshots.
Payment V1–V2 remain unchanged. Hibernate validates and automatic baselining is disabled.
The old populated Flight schema is deliberately not auto-adopted.

infra/dev/Test-MultiAirlineFoundation.ps1 creates uniquely named flight_foundation_test_*,
booking_foundation_test_* and payment_foundation_test_* databases on localhost:5432.
Tests reject other JDBC URLs and never fall back to application datasource settings.
Credentials stay in a process-only environment variable; the result manifest is under
ignored target/. Rehearsal databases are retained for review; the script never drops one.

## Reset approval boundary

Only flight_db, booking_db and payment_db on localhost:5432, owner postgres, may be
recreated. auth_service, notification_db and notification_brevo_review are excluded.
The exact proposed commands are in infra/dev/Reset-MultiAirlineDatabases.sql.

Before execution: explicit user approval, successful rehearsal reports, stopped business
services/publishers, stopped Notification consumers/email workers, stopped Stripe forwarding
and no connections to the three disposable databases. The script refuses unexpected
targets or open connections and never terminates sessions.

Do not start the changed applications on the old canonical schemas before approved cutover.
After recreation run Flight V1, Booking V1–V4 and Payment V1–V2; verify Flyway SQL history
and Hibernate validation, then explicitly seed. Keep publishers/consumers/delivery disabled.

## Reuse existing infrastructure

No new Compose project, Kafka broker/cluster, Notification DB or Stripe Sandbox is needed.
Booking/Stripe financial verification can run with publishers and Notification disabled;
the committed Outbox rows remain durable PENDING.

Before later resuming Notification, stop old producers and verify quiescence. Record broker
cluster/topic identities, all partitions and exact end offsets for both existing topics.
Initialize a fixed new local consumer group at those boundaries while consumers are stopped,
and verify every committed partition offset before enabling it. Preserve old groups/topics.
A new group alone is unsafe: the current consumer forces auto.offset.reset=earliest.
If the broker cannot be inspected, keep consumption disabled.
Reuse notification_db and Mailpit without deleting historical records/messages; enable only
LOCAL_MAILPIT with real SMTP disabled and never load the Brevo review configuration.

Reuse existing Stripe Test Mode. Pause old forwarding during reset, use a new Checkout after
cutover and verify its Payment/Attempt/Booking correlation. Do not resend old events or reuse
old Checkout URLs. Current inbox registration precedes domain correlation: an old signed
event can create a failed inbox row, but missing old Payment/Attempt IDs must never recreate
financial state. Test this invariant without redesigning Payment.

## Seed and verification

infra/dev/seed-multi-airline.sql requires new Flight V1 and empty master/flight tables.
It creates two fictional Airlines, AMM/DXB with valid zones, two aircraft, six flights
starting 30 days after execution and twelve USD fares. No bookings, payments or events
are seeded. It is explicit, transactional and refuses to overwrite existing data.

Verified on 2026-12-06 against Windows PostgreSQL 17.5:

| Check | Passed | Failures/errors/skips |
|---|---:|---:|
| Flight unit tests | 8 | 0 |
| Booking unit/regression tests | 134 | 0 |
| Payment unit/regression tests, including two stale-webhook cases | 133 | 0 |
| Flight PostgreSQL/HTTP integration tests, including seed and last-seat race | 10 | 0 |
| Booking V1–V4 and Payment V1–V2 migration rehearsals | 2 | 0 |
| Booking Hibernate/Feign/PostgreSQL snapshot integration | 3 | 0 |

Total: 275 unit/regression cases and 15 integration/rehearsal cases, all passed.
Gateway compilation and git diff whitespace checks also passed. This is not a claim
that the complete pre-existing Testcontainers suites were executed: Docker was not used.

Rehearsal databases retained on localhost:5432:

- flight_foundation_test_20261206165907_810426
- booking_foundation_test_20261206165907_810426
- payment_foundation_test_20261206165907_810426

Logs and reports are under target/foundation-*.log and the module surefire/failsafe reports.
Final read-only verification confirmed canonical Flight still has 4 flights and its old schema,
Booking still has 3 rows/V1–V3 without snapshot columns, and Payment still has 1 payment,
1 attempt, 1 webhook and 6 Outbox rows. No canonical migration/reset/seed was executed.
Real local Booking/Stripe verification remains pending the explicitly approved reset.

Final read-only review on 2026-12-07 rechecked the current diff, XML test reports,
rehearsal manifest and all six scoped business/rehearsal database schemas. The reports
still total 290 passing cases; the three rehearsals have no failed migrations, and
canonical database counts/versions remain unchanged. No further code blocker was found
within the tested scope. Tests were not rerun merely to repeat existing successful results.
No reset, canonical seed, commit or push was performed.

## Approved local cutover — 2026-12-07

The user subsequently approved the exact three-database reset. The initial target guard
correctly stopped before deletion but exposed an IPv6 text-cast issue (::1/128 versus ::1).
The guard now compares inet values; unsupported psql quit exit-code arguments were replaced
with ON_ERROR_STOP exceptions. The corrected script recreated only flight_db, booking_db,
payment_db on localhost:5432 as postgres. Only their idle VS Code SQL sessions were closed;
the editor and protected databases were not stopped/reset.

Flight V1, Booking V1–V4 and Payment V1–V2 applied successfully and Hibernate validated.
The explicit seed created 2 fictional Airlines, 2 airports, 2 aircraft, 6 future flights,
12 USD Fare Classes. Auth runs with Hibernate validate and bootstrap disabled.

Seventeen live API checks passed through the actual Gateway and Flight/Booking services:
two-airline search, ADMIN protection, trusted snapshots for both carriers, idempotent booking,
changed-payload rejection, inventory decrement once, idempotent cancellation, exact inventory
restoration and two durable non-duplicate BookingCancelled Outbox records. Those QA bookings
are CANCELLED; their events remain PENDING because publishers are disabled.

A single manual flow is prepared for CDA101 / Cedar Demo Air / ECONOMY / one passenger / 150 USD:

- Booking: 7f0479f7-4235-4d79-b32f-c8b61b8ea5e8
- Payment: ac53d938-f3cf-42ca-a4b7-26c0a547fb9c
- Before payment: Booking PAYMENT_PENDING, Payment PENDING, Attempt OPEN, Stripe cs_test session.
- Fare inventory: total 168, available 167, one reservation.
- No success Outbox events exist for this manual flow before verified payment.

Existing Stripe Test Mode and its CLI listener are reused; the listener signing secret is
passed privately to the Payment process. No card submission/payment confirmation was automated.
Runtime manifests, test reports and the manual session are under ignored target/.
Notification was not started; consumers and external email delivery remain disabled.
Booking/Payment publishers also remain disabled, so expected success events will stay durable PENDING.
Swagger is available on ports 7171–7174. Checkout redirects back to Payment Swagger for this local run.
The user must complete the prepared Checkout; then verify financial state, Booking confirmation,
Airline snapshot, inventory and exactly one success event per aggregate without creating another payment.

## Final Kafka / Notification verification - 2026-12-07

This section supersedes the pending runtime statuses in the earlier cutover record.

The user completed the existing Stripe TEST Checkout. Its original paid test event
`evt_1UjpIbDMK7TQCRelWuW7SkqD` was retrieved and verified against the stored Checkout
session, then resent through the existing CLI listener because forwarding had been off
at payment time. The webhook inbox is PROCESSED. No second payment was created.

Final read-only financial verification:

- Payment `ac53d938-f3cf-42ca-a4b7-26c0a547fb9c`: SUCCEEDED; booking confirmation CONFIRMED; no refund.
- Booking `7f0479f7-4235-4d79-b32f-c8b61b8ea5e8`: CONFIRMED, linked to that payment.
- Airline snapshot: `770283e5-2037-4ba9-add4-8827ba4c843b`, CDA, Cedar Demo Air.
- Fare class `4f427a58-76e2-4bae-a34c-82cede15ec03`: total 168, available 167.
- Exactly one PaymentSucceeded and one BookingConfirmed durable outbox event for this flow.

### Historical-event boundary

Only the installed Docker Desktop and the existing `airline-dev-infra-kafka-1` and
`airline-dev-infra-mailpit-1` containers were started. No container, cluster, Compose
project, topic or database was created/recreated. Both business topics already had
three partitions, replication factor 1 and healthy leadership/ISR.

Booking/Payment processes were paused before starting the broker and committing the
new group `notification-foundation-mailpit-20261207-v1` at all six verified log ends.
Both prior groups had zero active members and were left unchanged:
`notification-local-smoke-61c5bccd-01e8-4abd-b9e9-f569174fee75` and
`notification-brevo-review-v1`.

| Topic | Partition | Boundary / next offset before publishing | Final committed / log-end offset |
| --- | --- | --- | --- |
| booking.events.v1 | 0 | 0 | 2 |
| booking.events.v1 | 1 | 1 | 2 |
| booking.events.v1 | 2 | 0 | 0 |
| payment.events.v1 | 0 | 2 | 3 |
| payment.events.v1 | 1 | 2 | 2 |
| payment.events.v1 | 2 | 3 | 3 |

The existing production outbox publishers were enabled through temporary process
overrides, without changing application configuration files. Four current-database
events were published and consumed; the two additional cancellation events came from
the earlier successful live Booking checks, not historical Kafka replay.

| Event ID | Type | Kafka partition:offset | Outbox | Notification | SMTP submissions |
| --- | --- | --- | --- | --- | --- |
| 3535076d-c99a-4d33-a23d-a6af2a7e6218 | BookingConfirmed | booking 0:1 | PUBLISHED | SENT | 1 |
| af11e404-fb4a-403d-b1b0-0c6245219075 | PaymentSucceeded | payment 0:2 | PUBLISHED | SENT | 1 |
| 187fafbf-a7fb-4ac9-b15c-7e63e7bd6bd9 | BookingCancelled | booking 1:1 | PUBLISHED | SENT | 1 |
| d095ceb1-64b2-43b0-aea9-279869d48d3e | BookingCancelled | booking 0:0 | PUBLISHED | SENT | 1 |

The first delivery preparation attempt returned AUTH_CONTACT_UNAVAILABLE because
Auth was no longer listening on 7171. No SMTP submission occurred. The existing Auth
service was restarted with Hibernate validate and bootstrap password disabled; the
four existing PENDING intents then succeeded through the normal delivery worker.
Their attempt_count is 2 (one contact preparation failure plus one SMTP acceptance).
No terminal intent was manually reset, and no delivery row was edited directly.

Mailpit increased from one historical message to five. Each of the four new captured
messages matched its durable Message-ID, recipient, subject and body. Running the
worker again created no extra email. Notification retained its historical SENT row,
added exactly four inbox/intent rows, and still has zero rejected messages. The
separate Brevo review database and all its existing history were read-only throughout.

The temporary Notification harness used real application consumer, transaction proxies,
Auth contact resolver, template service, worker and SMTP sender. Ingestion and sending
were deliberately separate phases; delivery scheduling and external SMTP activation
were disabled. The harness closed after verification. The final group has zero lag
on every partition and zero active consumers; no Notification worker remains running.

Evidence: `target/foundation-notification-e2e/result.json`,
`target/foundation-kafka-boundary-before.txt`,
`target/foundation-kafka-boundary-committed.txt`,
`target/foundation-kafka-final-offsets.txt`. These ignored runtime files contain no
API keys, JWTs, SMTP credentials or recipient addresses.

### Controlled Brevo 465 test - prepared, not activated

Read-only preflight of the existing private configuration confirmed Brevo host
`smtp-relay.brevo.com`, port 465, authenticated implicit TLS, STARTTLS disabled,
hostname verification enabled, verified-sender flag, credentials present, and exactly
one existing allowlist entry. This does not claim a fresh SMTP authentication check.
No Brevo connection or external email was attempted in this verification.

The paid booking owner is outside that allowlist. An existing ACTIVE Auth user
`2d04b95f-8b11-4690-ac2c-70a47d81a76d` matches the allowlist. Do not change the
allowlist or replay the current paid booking into a real destination.

After explicit approval of one real email:

1. Recheck services and quiet publishers while capturing all six current end offsets.
   Commit these to a distinct inactive Brevo test group; never reset either older group.
2. Use the existing `notification_brevo_review` database, a new immutable destination
   `real-smtp-brevo-foundation-20261207-v1`, and a fixed approval-time UTC cutoff.
   Do not rebind any existing destination or process its pending/failed history.
3. Generate exactly one new legitimate BookingCancelled event by creating and canceling
   one test booking for the existing allowlisted user. Verify exact seat restoration;
   create no payment. Record its real event ID before starting its one-event consumer.
4. Ingest only the expected event into one new pending intent with automatic delivery
   disabled, verify identity/time/destination/recipient, then stop that consumer.
5. Only under the user's real-email approval, enable the existing guarded SMTP 465
   sender and run the worker once for the new destination. Verify the durable result
   and Message-ID; SMTP acceptance alone does not establish Gmail inbox receipt.
   UNKNOWN must not cause a blind retry.
6. Close the temporary process immediately. Preserve Auth, Notification history,
   Kafka topics/groups, existing payments, and the allowlist.

No Brevo event or intent has been created yet. The only remaining approval gate is
the controlled real-email test; no local Kafka/Mailpit correctness blocker remains.
Booking/Payment are currently running with publishers enabled; Auth is running on
7171. Stop these temporary processes before launching duplicate IntelliJ instances.
Kafka/Mailpit remain healthy. No reset, new payment, commit or push occurred in this stage.
