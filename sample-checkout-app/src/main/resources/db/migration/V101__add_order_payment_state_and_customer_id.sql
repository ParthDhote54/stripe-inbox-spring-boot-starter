-- V101__add_order_payment_state_and_customer_id.sql
-- Add payment_status to orders to track authoritative payment state
-- Add customer_id to orders for customer consistency validation

ALTER TABLE orders ADD COLUMN IF NOT EXISTS payment_status VARCHAR(50) DEFAULT 'unpaid';
ALTER TABLE orders ADD COLUMN IF NOT EXISTS customer_id VARCHAR(255);
