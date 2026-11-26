ALTER TABLE stripe_inbox_events
    ADD COLUMN failure_category VARCHAR(32),
    ADD COLUMN failure_code VARCHAR(64),
    ADD COLUMN failure_stage VARCHAR(32),
    ADD COLUMN last_failure_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN next_attempt_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN dead_at TIMESTAMP WITH TIME ZONE,
    ADD COLUMN dead_reason VARCHAR(32),
    ADD CONSTRAINT chk_inbox_attempt_count CHECK (attempt_count >= 0),
    ADD CONSTRAINT chk_inbox_lease_generation CHECK (lease_generation >= 0);

-- Legacy terminal rows may lack diagnostics; no historical timestamps are invented.
CREATE INDEX idx_stripe_inbox_dead_at ON stripe_inbox_events (dead_at, id) WHERE status = 'DEAD';
