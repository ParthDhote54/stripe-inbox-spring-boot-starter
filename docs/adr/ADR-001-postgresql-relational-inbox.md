# ADR-001: PostgreSQL Relational Inbox for Durable Event Ingestion

## Status
Accepted

## Context
When webhooks arrive from Stripe, the application must acknowledge receipt reliably while guaranteeing that the event is neither lost nor processed as multiple independent events. We evaluated whether to use PostgreSQL, a NoSQL document database (e.g. MongoDB), Redis, or an in-memory queue.

## Decision
We select **PostgreSQL 16+** as the relational storage engine for the Stripe Inbox and scheduled tasks.

## Alternatives Evaluated
1. **In-Memory Queue (JVM memory / ConcurrentLinkedQueue):**
   - *Why rejected:* Process restarts, crashes, or deployments permanently destroy uncommitted and unprocessed events, causing silent lost events that violate merchant financial durability requirements.
2. **Redis:**
   - *Why not selected:* Redis supports transactions, but a Redis queue write would not join the existing PostgreSQL inbox transaction. A durable outbox/relay is a valid alternative if a separate queue is required. Persistence trade-offs depend on Redis deployment configuration.
3. **MongoDB / Document Store:**
   - *Why not selected:* MongoDB supports multi-document transactions and compound unique indexes. This repository already uses relational merchant tables and a JDBC scheduler; changing stores would require a different atomic handoff design without a demonstrated requirement. No comparative latency claim has been measured.

## Technical Reasoning
- Relational transactions allow separate inbox and scheduler insert statements to commit or roll back together on the same managed connection. This is one transaction, not one network round-trip.
- Database-enforced composite unique constraints (`uq_stripe_inbox_provider_event`) serve as the single source of truth for concurrency control.
- PostgreSQL native `INSERT ... ON CONFLICT DO NOTHING` allows race-safe deduplication without transaction aborts.

## Consequences & Trade-offs
- Requires a PostgreSQL database instance in development, testing, and production.
- Database connection pool sizing must account for peak webhook ingress concurrency.

## Verification
- Verified in `FlywayMigrationIntegrationTest` and `StripeInboxRepositoryIntegrationTest` using real PostgreSQL via Testcontainers.
