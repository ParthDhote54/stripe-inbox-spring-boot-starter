# ADR-009: Flyway Schema Ownership and Migration Boundaries

## Status
Accepted

## Context
In a multi-module Spring Boot application, schema ownership must be clearly partitioned between the reusable library (`starter`) and the merchant application (`sample-checkout-app`).

## Decision
- `starter` owns:
  - `V1__create_stripe_inbox_table.sql`: `stripe_inbox_events` table, indexes, check constraints, and provider uniqueness.
  - `V2__create_db_scheduler_table.sql`: `scheduled_tasks` table and indexes matching pinned `db-scheduler` v15.4.2 DDL.
- `sample-checkout-app` owns:
  - `V100__create_sample_checkout_tables.sql`: `orders` and `entitlements` merchant business tables.

## Consequences
- Starter migrations never create merchant business tables.
- Merchant applications retain full ownership over their business schema while inheriting the inbox and scheduler tables.
- Version numbering convention (`V1..V99` for starter, `V100+` for application) prevents migration version collisions.
