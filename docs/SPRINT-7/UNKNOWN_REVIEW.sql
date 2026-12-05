-- Manual recovery for a SINGLE immutable destination; NOT a migration or automatic worker.
-- Run with psql against notification_db ONLY. Do not touch Kafka offsets/inbox/domain databases.
-- 1. Disable delivery in ALL instances and stop/wait for old workers/SMTP operations to end.
--    An expired lease alone does not prove the old SMTP request stopped.
-- 2. Inspect the committed UNKNOWN row and Mailpit using the ORIGINAL message_id, recipient
--    and send_started_at. Mailbox absence after deletion/retention is NOT proof of non-acceptance.
-- 3. Select ONE reviewed decision: SENT (proven acceptance, no resend), PENDING (proven
--    non-acceptance OR explicit acceptance of duplicate risk), SKIPPED (suppress uncertain email).
--    Otherwise leave UNKNOWN. SMTP Message-ID is not an idempotency guarantee.
-- 4. Supply psql variables explicitly; do not put email bodies/secrets in the evidence reference:
-- psql ... -v notification_id=UUID -v decision=SENT -v operator=NAME
--   -v reason='Evidence/ticket reference and decision rationale' -v accepted_at='2026-12-02T10:00:00Z'
--   -v expected_updated_at='COPY THE EXACT UTC updated_at FROM THE REVIEWED UNKNOWN ROW'
--   -v destination_id='local-mailpit OR THE EXACT REGISTERED real-smtp-... ID'
--   -f docs/SPRINT-7/UNKNOWN_REVIEW.sql
-- accepted_at is required by this script; used ONLY for SENT (verified provider acceptance time).
-- expected_updated_at binds this decision to the reviewed row version. An earlier UNKNOWN
-- attempt must not authorize changes to a later attempt. A zero-row update requires fresh review.
-- 5. Confirm exactly one returned row and the decision before resuming delivery. Requeue preserves
--    destination, event identity, Message-ID, recipient and content; it never queries Auth again.
-- Keep the execution/result in your operator audit record; row review fields store the latest review.
\set ON_ERROR_STOP on
-- Preserve the local runbook default; real destinations require explicit selection.
\if :{?destination_id}
\else
\set destination_id local-mailpit
\endif
BEGIN;
SELECT notification_id, event_id, destination_id, message_id, status, send_started_at, updated_at, last_error_code
FROM email_notifications
WHERE notification_id=:'notification_id'::uuid AND destination_id=:'destination_id'
FOR UPDATE;

UPDATE email_notifications
SET status=:'decision',
    sent_at=CASE WHEN :'decision'='SENT' THEN :'accepted_at'::timestamptz ELSE NULL END,
    next_attempt_at=clock_timestamp(), lock_token=NULL, locked_until=NULL,
    reviewed_by=:'operator', reviewed_at=clock_timestamp(), review_reason=:'reason',
    last_error_code='MANUAL_UNKNOWN_REVIEW', updated_at=clock_timestamp()
WHERE notification_id=:'notification_id'::uuid AND destination_id=:'destination_id' AND status='UNKNOWN'
    AND (:'destination_id'='local-mailpit' OR EXISTS (
        SELECT 1 FROM notification_destinations d WHERE d.destination_id=:'destination_id' AND d.mode='REAL_SMTP'))
    AND updated_at=:'expected_updated_at'::timestamptz
    AND :'decision' IN ('SENT','PENDING','SKIPPED')
    AND length(btrim(:'operator')) BETWEEN 1 AND 200 AND length(btrim(:'reason')) > 0
RETURNING notification_id, event_id, message_id, status, reviewed_by, reviewed_at, last_error_code;
COMMIT;
