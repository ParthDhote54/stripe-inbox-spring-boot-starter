-- V100__create_sample_checkout_tables.sql
-- Sample merchant domain tables owned exclusively by sample-checkout-app.
-- Enforces business-operation identity via checkout_session_id uniqueness.

CREATE TABLE orders (
    id UUID PRIMARY KEY,
    order_number VARCHAR(64) NOT NULL UNIQUE,
    checkout_session_id VARCHAR(255) NOT NULL UNIQUE,
    customer_email VARCHAR(255) NOT NULL,
    amount_cents BIGINT NOT NULL,
    currency VARCHAR(3) NOT NULL,
    status VARCHAR(50) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE entitlements (
    id UUID PRIMARY KEY,
    checkout_session_id VARCHAR(255) NOT NULL UNIQUE,
    customer_id VARCHAR(255) NOT NULL,
    entitlement_type VARCHAR(100) NOT NULL,
    granted_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_orders_checkout_session ON orders (checkout_session_id);
CREATE INDEX idx_entitlements_checkout_session ON entitlements (checkout_session_id);
