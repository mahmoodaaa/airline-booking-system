-- Keep V1 unchanged. Preserve the full semantic comparison basis, including timestamp
-- precision beyond PostgreSQL's microseconds, independently of the original payload.
-- Phase 1 had no consumer. Any pre-existing/manual inbox rows remain unverifiable:
-- an eventId replay against a NULL envelope is quarantined, never blindly processed.
ALTER TABLE consumed_events ADD COLUMN semantic_envelope JSONB;
ALTER TABLE consumed_events ADD CONSTRAINT ck_consumed_semantic_envelope
    CHECK (semantic_envelope IS NULL OR jsonb_typeof(semantic_envelope) = 'object');
