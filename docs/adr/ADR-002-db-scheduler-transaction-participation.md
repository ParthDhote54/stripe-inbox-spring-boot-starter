# ADR-002: db-scheduler Participation in Spring-Managed Database Transactions

## Status
Accepted

## Context
When an incoming Stripe webhook is accepted, two state mutations must occur:
1. The event is recorded into `stripe_inbox_events`.
2. A processing instruction is scheduled for asynchronous execution.

If these two actions do not share the exact same database transaction, dual-write failure modes occur:
- If the inbox row commits but the scheduler fails or process crashes, an orphan unprocessable event is left behind.
- If the scheduler task commits but the inbox insert rolls back, a phantom task attempts to process a nonexistent event.

## Decision
We select **kagkarlsson/db-scheduler (v15.4.2)** wrapped with Spring's **`TransactionAwareDataSourceProxy`**.

## Alternatives Evaluated
1. **External Message Broker (Kafka / RabbitMQ):**
   - *Why rejected:* Enqueueing to an external broker from a relational database transaction is a classic distributed transaction problem requiring either two-phase commit (XA) or an outbox polling publisher pattern. Dual writes cannot achieve atomic commit across network boundaries without outbox table complexity.
2. **Spring `@Scheduled` or `@Async`:**
   - *Why rejected:* In-memory scheduling loses tasks on JVM restart and lacks durable persistence, heartbeats, bounded retries, and cluster-wide polling coordination.
3. **Quartz Scheduler:**
   - *Why rejected:* Quartz introduces heavy schema footprints (11+ tables), archaic clustering models, and complex configuration compared to db-scheduler's single minimal table (`scheduled_tasks`).

## Technical Reasoning
- `db-scheduler` stores task instances directly in a PostgreSQL table (`scheduled_tasks`).
- By wrapping the application's `DataSource` in `TransactionAwareDataSourceProxy`, `db-scheduler`'s JDBC connection acquisition via `dataSource.getConnection()` returns the thread-bound Spring transaction connection managed by `DataSourceTransactionManager`.
- Both `stripe_inbox_events` and `scheduled_tasks` are modified on the **same physical JDBC connection**.
- If either operation fails or an unhandled exception occurs before transaction commit, both writes are rolled back atomically by PostgreSQL.

## Consequences & Trade-offs
- Task scheduling adds a small overhead to the webhook acceptance transaction (one additional SQL `INSERT`).
- The database acts as both storage and task queue; this is optimal for merchant webhook throughput (tens to hundreds of requests per second) but not intended as a multi-million-event-per-second streaming pipeline.

## Evidence & Verification
- Release blocker **T06 Atomic Rollback Test** (`T06AtomicRollbackIntegrationTest`) directly proves against real PostgreSQL:
  - On transaction commit: both `stripe_inbox_events` and `scheduled_tasks` persist.
  - On forced failure/rollback: both records are completely wiped by PostgreSQL.
