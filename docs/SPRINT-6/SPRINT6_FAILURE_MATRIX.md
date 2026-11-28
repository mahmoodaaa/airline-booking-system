# Sprint 6 — failure matrix

Canonical scope: [SPRINT6_REFERENCE.md](SPRINT6_REFERENCE.md). This matrix describes actual
source behavior, not a future recovery design. Detailed test execution evidence is in
[SPRINT6_VALIDATION.md](SPRINT6_VALIDATION.md).

| Boundary / failure | Durable state and response | Recovery / guarantee |
|---|---|---|
| Booking terminal transition loses CAS | No event from the losing transaction | Winning semantic transition is authoritative |
| Expiry/cancel payload serialization fails | No claim or Flight release | Caller can retry after resolving serialization |
| Ambiguous Flight release | No false terminal completion/event | Existing synchronous behavior retained; no blind release retry or recovery worker |
| Booking final append fails/conflicts | Terminal DB change rolls back | External release cannot be rolled back; existing intermediate state requires review |
| Invalid Stripe signature/identity/amount/currency | No new financial success/event | Invalid signature returns 400; verified identity rules remain authoritative |
| First canonical success append/serialization fails | Attempt/Payment transition rolls back; owned inbox FAILED if writable | Signed webhook can reprocess safely; Stripe capture itself is external truth |
| Canonical success duplicate | Existing canonical state/event retained | Same durable eventId; REST Booking synchronization may retry until completed |
| Different attempt also captured money | Attempt remains SUCCEEDED; canonical Payment unchanged | No second logical PaymentSucceeded; manual financial review, no duplicate-success auto-refund |
| Booking confirmation timeout | Financial success/event retained; confirmation pending | Retry REST; no technical refund from ambiguity |
| Definitive Booking rejection | Financial success retained; technical refund eligible | Claim commits before Stripe call |
| Refund pending/requires_action | ID retained, refund UNKNOWN, no PaymentRefunded, handler returns non-2xx | Existing retries GET the same refund; provider-directed action/manual review may be needed |
| Lost refund creation response | Claim/UNKNOWN retained; no second POST authorization | Bounded PaymentIntent list requires one exact metadata correlation; none/multiple/truncated/unmatched stays unresolved |
| Refund GET fails or is mismatched | Outcome stays unresolved; no refund-success event | Failure to read is not proof of failed refund |
| Verified refund failed/canceled | Reference retained; refund FAILED; no success event | Terminal technical failure needs manual review; financial Payment remains SUCCEEDED |
| Stripe refund succeeded, final Outbox DB write fails | Retained provider ID; terminal refund update rolls back to PENDING | Early retry gets conflict; stale claim GETs same refund, then retries atomic finalization |
| Refund reference persistence itself fails | No fabricated financial failure; previous claim remains durable | Later retry reads by correlated metadata; no blind creation |
| Duplicate webhook while owner PROCESSING | HTTP 503; no owner-state mutation or business handling by duplicate | Original owner alone completes/fails; retry later |
| Already-PROCESSED webhook duplicate | HTTP 200, no repeated business effects | Completed inbox deduplication |
| Handler fails | HTTP non-2xx; owned inbox FAILED when DB is available | FAILED is reclaimable; if marking failure also fails, manual stale-inbox recovery may be necessary |
| Process crashes with inbox PROCESSING | PROCESSING remains; later duplicate gets 503 | No inbox lease/reconciliation subsystem; manual recovery after verifying owner is dead |
| DB unavailable during publisher claim | No acknowledged claim returned; no Kafka send | Later scheduled poll retries; possible committed-but-unreturned claim expires durably |
| Two publisher instances claim | Row locks skip active heads; distinct tokens and ownership | One active DB owner per event and one claimed head per aggregate |
| Older event delayed, active or poisoned | Newer same-aggregate event cannot be claimed | Head-of-line blocking is intentional; other aggregates can progress |
| Crash after claim, before send | PROCESSING with lease/token remains | Bounded expired-lease recovery returns it to PENDING |
| Kafka unavailable/send failure | Row returns to durable PENDING with next_attempt_at, or remains leased if retry write fails | Backoff/recovery reuses original eventId and content |
| ACK wait times out | Delivery outcome is ambiguous; durable retry | First send may still arrive; duplicates are allowed and keep the same eventId |
| Kafka ACK, PUBLISHED commit succeeds | PUBLISHED with timestamp; lease cleared | Aggregate's next event becomes eligible |
| Kafka ACK, DB update fails/commit is ambiguous | No immediate resend or broker-failure classification | If commit succeeded row is PUBLISHED; otherwise lease recovery can redeliver the same eventId |
| Lease expires, ACK races recovery | Database row lock selects one winner | Expiry alone does not revoke token; recovery does |
| Old worker updates after recovery/reclaim | Fenced update affects zero rows | Current ownership/result cannot be overwritten |
| Stale Kafka request arrives late | Database fencing cannot unsend it | At-least-once; late duplicate arrival order is not guaranteed |
| Interrupted/shutting-down worker | Stops new sends; preserves interrupted flag; leaves remaining claims durable | Lease recovery; no DB transaction across network calls |
| Publisher disabled/Kafka absent | No job claims or sends; startup works with valid config | Existing pending rows retained; explicit configuration enables publication |
| Unsupported legacy Payment status during V2 | Migration aborts without rewriting financial data | Review data explicitly; do not reset, repair or silently map REFUNDED |

No row in this matrix promises automatic recovery after the Stripe retry window ends.
Manual investigation must distinguish provider truth, local financial truth, inbox state,
and outbox delivery state. Do not repair one by inventing success in another.
