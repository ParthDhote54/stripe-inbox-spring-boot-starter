-- V1__create_stripe_inbox_table.sql
-- Stripe Inbox events table for durable event deduplication and lifecycle tracking.

CREATE TABLE stripe_inbox_events (
    id UUID PRIMARY KEY,
    stripe_account_id VARCHAR(255) NOT NULL,
    livemode BOOLEAN NOT NULL,
    stripe_event_id VARCHAR(255) NOT NULL,
    event_type VARCHAR(255) NOT NULL,
    resource_id VARCHAR(255),
    status VARCHAR(50) NOT NULL,
    payload TEXT NOT NULL,
    payload_digest VARCHAR(64) NOT NULL,
    received_at TIMESTAMP WITH TIME ZONE NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    lease_generation BIGINT NOT NULL DEFAULT 0,
    last_error TEXT,
    ignored_reason VARCHAR(255),
    completed_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT chk_stripe_inbox_status CHECK (
        status IN ('PENDING', 'PROCESSING', 'RETRYING', 'COMPLETED', 'DEAD', 'IGNORED')
    ),
    CONSTRAINT uq_stripe_inbox_provider_event UNIQUE (stripe_account_id, livemode, stripe_event_id)
);

CREATE INDEX idx_stripe_inbox_status ON stripe_inbox_events (status);
CREATE INDEX idx_stripe_inbox_resource_id ON stripe_inbox_events (resource_id);
CREATE INDEX idx_stripe_inbox_received_at ON stripe_inbox_events (received_at);
