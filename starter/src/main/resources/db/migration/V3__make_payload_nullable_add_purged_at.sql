-- V3__make_payload_nullable_add_purged_at.sql
-- Phase 2.1 Payload Retention Correction
--
-- Corrects the Phase 1 contradiction: V1 declared payload TEXT NOT NULL,
-- but ADR-005 and the architecture design always intended that payload can be
-- nulled out after processing completes (privacy / data-minimisation policy).
--
-- Design rationale:
-- 1. payload_digest (sha256hex, 64 chars) is immutable and NOT NULL — it identifies
--    the specific byte sequence originally received for audit and verification.
-- 2. payload itself is nullable after purge. The inbox row remains as a durable
--    deduplication record. The unique constraint on (stripe_account_id, livemode,
--    stripe_event_id) still fires even if payload is null, preventing re-delivery.
-- 3. payload_purged_at records when purge occurred for audit trails.
-- 4. Only COMPLETED or IGNORED records are eligible for purge (enforced by application).
--    The constraint in Phase 4 will enforce this in a retention job.
--
-- Forward-only: does not modify V1. Safe to run against an existing schema
-- because we only DROP a constraint and ADD a column.

ALTER TABLE stripe_inbox_events ALTER COLUMN payload DROP NOT NULL;

ALTER TABLE stripe_inbox_events ADD COLUMN IF NOT EXISTS payload_purged_at TIMESTAMP WITH TIME ZONE;
