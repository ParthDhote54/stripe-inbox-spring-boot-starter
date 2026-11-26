# Phase 1 & 2 Architecture Defence Guide

Historical design notes. Timing, throughput and broad exactly-once statements below were not validated and are superseded by [the current defence](PHASE-3-ARCHITECTURE-DEFENCE.md), [guarantees](../GUARANTEES.md) and [validation report](../PHASE-3-VALIDATION-REPORT.md). Do not cite those historical estimates as evidence.

This document prepares the engineer to defend every major technical and architectural decision of `stripe-inbox-spring-boot-starter` in a senior backend or Stripe engineering interview. Every answer is grounded directly in the actual implemented code, verified tests, and database evidence.

---

## 1. Why an Inbox Pattern?

### A. Short Answer (30s)
The inbox pattern decouples synchronous HTTP webhook ingestion from asynchronous business fulfillment. It establishes a durable boundary where a webhook is persisted and scheduled in a database transaction before returning HTTP 200 to Stripe, preventing event loss from crashes, timeouts, or slow downstream systems.

### B. Deep Answer (2m)
Webhooks are push notifications over public HTTP with at-least-once delivery semantics. If an application attempts to execute order fulfillment, call third-party APIs, or send confirmation emails synchronously within the webhook HTTP handler:
1. Downstream latency can cause the HTTP request to exceed Stripe’s webhook timeout threshold (typically 10-15 seconds), prompting Stripe to retry and flood the server.
2. If the application crashes during execution, the partial state is unknown, and the event may be dropped if acknowledged or double-executed if retried.
The inbox pattern turns an ephemeral network call into an ACID-guaranteed local event record. By acknowledging receipt only after the event and its scheduled processing task are durably committed in PostgreSQL, we guarantee that accepted events survive restarts and can be processed reliably by background workers.

### C. Alternatives Evaluated
- Direct synchronous fulfillment in HTTP controller (causes timeouts and lost events on crash).
- In-memory event bus/queues (lost on restart or deployment).
- Direct publish to external message broker like Kafka (introduces dual-write inconsistency).

### D. Trade-offs
- Adds database write latency (~5-15ms) to the webhook response path.
- Requires dedicated database storage and background worker polling infrastructure.

### E. Failure Scenarios
- Database outage: Ingestion endpoint fails with HTTP 500; Stripe automatically backs off and retries until the database recovers.
- Process crash before commit: Transaction rolls back, Stripe receives connection drop or timeout, and redelivers.

### F. Evidence
- Implemented in `StripeInboxIngestionService.java`.
- Proven in `StripeInboxIngestionIntegrationTest.java`.

### G. Challenging Follow-Up Questions
1. *Q: How does this differ from the Outbox pattern?*
   - *A:* The Outbox pattern persists outgoing integration events destined for external systems alongside local domain state. The Inbox pattern persists incoming external events before executing local domain side-effects. Both solve the dual-write problem at boundary crossings.
2. *Q: Does an inbox guarantee exactly-once processing?*
   - *A:* No. The inbox guarantees *at-least-once durable acceptance* and *provider-event deduplication*. End-to-end exactly-once business fulfillment requires downstream business-operation idempotency (Phase 3).
3. *Q: How do you prevent the inbox table from growing infinitely?*
   - *A:* Through retention and compaction policies (Phase 7), where payloads of completed events are pruned after a compliance period (e.g., 30 days) while retaining the composite event key for deduplication.

---

## 2. Why Not Call the Business Handler Directly in the Webhook Request?

### A. Short Answer (30s)
Calling business logic directly tightly couples external HTTP response times to internal service availability. If downstream fulfillment takes 12 seconds or throws a transient exception, Stripe retries the webhook, risking thundering herds, duplicate fulfillment races, and timeouts.

### B. Deep Answer (2m)
Stripe requires webhook endpoints to acknowledge receipt with a 2xx HTTP status within a strict timeout window. Real-world business fulfillment often involves multiple operations: provisioning database rows, issuing license keys, updating CRM systems, and sending emails. If any of these operations blocks, experiences connection pool starvation, or times out, the entire HTTP connection to Stripe fails. Furthermore, if the request fails after partial fulfillment, Stripe will redeliver the event, resulting in duplicate side-effects unless every individual step is strictly idempotent.
Separating ingestion from fulfillment keeps the ingress endpoint ultra-fast (<25ms), highly available, and resilient to downstream service degradation.

### C. Alternatives
Synchronous execution with distributed locks. Rejected due to lock contention, timeout risk, and operational brittleness.

### D. Trade-offs
Fulfillment becomes asynchronous; the user's browser frontend must poll or listen to WebSocket/SSE events if immediate UI update is required.

---

## 3. Why PostgreSQL?

### A. Short Answer (30s)
PostgreSQL provides ACID transactions across relational tables, database-enforced composite unique constraints, atomic `INSERT ... ON CONFLICT DO NOTHING`, and reliable row-level locking needed for both event deduplication and scheduled task coordination.

### B. Deep Answer (2m)
Our architecture requires atomic multi-table mutation: persisting the inbox event in `stripe_inbox_events` and staging the job in `scheduled_tasks` must commit or abort together on a single connection. PostgreSQL offers mature, battle-tested transactional guarantees, predictable connection pooling via HikariCP, and native `ON CONFLICT` support.
Unlike NoSQL document stores or distributed key-value caches, PostgreSQL guarantees strict serializability where needed, zero phantom task scheduling on rollback, and straightforward relational schema migrations via Flyway.

### C. Alternatives
- MongoDB: Cross-collection transactions exist but add high latency, memory overhead, and lack native composite key conflict ergonomics.
- MySQL: Has `INSERT IGNORE`, but gap locking and transaction isolation quirks can cause deadlocks under high concurrent unique-key inserts.

### D. Trade-offs
- Relational storage requires schema management and vertical scaling limits for write-heavy workloads compared to partitioned NoSQL clusters.

### E. Evidence
- All migrations and tests execute against real PostgreSQL 16 via Testcontainers (`PostgresIntegrationTestBase`).

---

## 4. Why db-scheduler?

### A. Short Answer (30s)
`db-scheduler` is a lightweight, zero-dependency, table-backed task scheduler for Java that persists tasks in PostgreSQL. Because it uses standard JDBC, it natively participates in the exact same database transaction as the inbox record.

### B. Deep Answer (2m)
`db-scheduler` creates a single table (`scheduled_tasks`) and executes tasks using standard SQL queries (`SELECT ... FOR UPDATE SKIP LOCKED` semantics or heartbeat-based polling). By configuring it with Spring's `TransactionAwareDataSourceProxy`, calling `schedulerClient.schedule()` inside a `@Transactional` boundary enlists the task insertion into the active Spring transaction.
This eliminates external messaging infrastructure, simplifies local development and testing, and provides built-in heartbeats, execution tracking, and retry capabilities.

### C. Alternatives
- **Kafka/RabbitMQ:** Solves distributed messaging but introduces dual-write complexity at the webhook boundary.
- **Quartz:** Overly complex (11+ tables, legacy threading model, clumsy programmatic API).
- **Custom polling thread:** Reinventing heartbeat management, backoff, and cluster leasing from scratch wastes engineering time and introduces concurrency bugs.

### D. Trade-offs
- Polling generates periodic read queries against the database. Not suited for millions of events per second, but ideal for merchant webhook volumes (1 to 500 req/sec).

### E. Evidence & Tests
- release-blocking test `T06AtomicRollbackIntegrationTest` proves atomic commit and rollback with `SchedulerClient`.

---

## 5. Why Not Kafka or RabbitMQ?

### A. Short Answer (30s)
Publishing to Kafka from an HTTP handler while saving to a database is an uncoordinated dual write. If the database write succeeds but the Kafka publish fails (or vice versa), the system enters an inconsistent state unless an Outbox pattern with a database-polling publisher is added, which adds infrastructure complexity without solving the core problem better than db-scheduler.

### B. Deep Answer (2m)
To reliably publish to Kafka from a database transaction, an application must implement the Transactional Outbox pattern: write event to an outbox table, commit, and have Debezium/CDC or a background poller read the outbox and push to Kafka.
For merchant-side Stripe event processing, adding Kafka, Zookeeper/KRaft, schema registries, and consumer group rebalances introduces massive operational overhead for a problem that PostgreSQL already solves natively. `db-scheduler` essentially acts as an in-database, transactionally staged queue, giving us the exact atomicity benefits of an outbox without running a secondary distributed streaming cluster.

### C. Reconsideration Condition
If webhook volume exceeds several thousand events per second across thousands of tenants, or if fan-out to 10+ distinct microservices is required, migrating from `db-scheduler` to Kafka with Debezium CDC is justified.

---

## 6. Why Not Redis for this Initial Architecture?

### A. Short Answer (30s)
Redis lacks multi-resource ACID transaction integration with PostgreSQL. If the PostgreSQL inbox insert succeeds but Redis connection drops, the scheduled job is lost. Furthermore, Redis persistence is asynchronous by default, risking data loss on power failure or failover.

### B. Deep Answer (2m)
Redis is frequently used as a distributed cache or Celery-style queue. However, coordinating a PostgreSQL insert with a Redis `LPUSH` creates a distributed transaction without two-phase commit. If the JVM crashes after the PostgreSQL commit but before the Redis push, the event is permanently orphaned in the inbox and never processed.
Additionally, Redis persistence modes (RDB snapshots or AOF with 1-second sync) trade durability for throughput; an abrupt server crash can lose the last second of queued tasks. PostgreSQL WAL (Write-Ahead Logging) provides true durability (`fsync` on commit).

---

## 7. Why Database-Enforced Unique Constraints?

### A. Short Answer (30s)
Only the database holds the authoritative lock during concurrent writes. Application-level existence checks (`if (!exists()) insert()`) have a race condition window (Time-of-Check to Time-of-Use) that permits duplicate rows under concurrent webhook delivery.

### B. Deep Answer (2m)
Under concurrent webhook delivery (for example, Stripe delivering the same event simultaneously to two server instances), both threads execute:
`SELECT count(*) FROM stripe_inbox_events WHERE ...`
Both queries execute before either thread commits an insert. Both return 0. Both threads proceed to insert, creating two rows and scheduling two tasks.
A database unique constraint (`uq_stripe_inbox_provider_event`) leverages PostgreSQL's internal B-tree index page locking. During index insertion, PostgreSQL locks the index key; the second insert detects the duplicate key and triggers conflict resolution, guaranteeing absolute consistency regardless of thread count or application server clustering.

### C. Evidence
- Directly proven in `StripeInboxRepositoryIntegrationTest.concurrentDuplicateDeliveryRaceSafety` with 10 threads racing simultaneously.

---

## 8. Why `INSERT ... ON CONFLICT DO NOTHING` Instead of Catching Exceptions?

### A. Short Answer (30s)
In PostgreSQL, a unique constraint violation aborts the entire database transaction. Catching `DataIntegrityViolationException` in Java cannot salvage the aborted transaction. `ON CONFLICT DO NOTHING` handles duplicates gracefully inside the SQL engine without aborting the transaction.

### B. Deep Answer (2m)
When a raw `INSERT` violates a unique constraint in PostgreSQL, the backend transaction enters an aborted state:
`ERROR: current transaction is aborted, commands ignored until end of transaction block`
Any subsequent SQL command in that transaction (including audit logging, status lookups, or committing) fails immediately.
By utilizing PostgreSQL's native `ON CONFLICT (stripe_account_id, livemode, stripe_event_id) DO NOTHING`:
1. The transaction remains completely healthy and un-aborted.
2. The JDBC driver returns `rowsAffected = 0`.
3. The Java repository cleanly maps `rowsAffected == 1` to `InsertResult.INSERTED` and `rowsAffected == 0` to `InsertResult.DUPLICATE`.
4. The service knows with zero ambiguity not to schedule a task, commits cleanly, and returns HTTP 200 to Stripe.

---

## 9. Provider-Event Identity vs. Business-Operation Identity

### A. Short Answer (30s)
Provider-event identity (`stripe_event_id`) tracks the transport message from Stripe. Business-operation identity (`checkout_session_id`) tracks the merchant transaction. Multiple Stripe events can refer to the same checkout session, and reconciliation may fulfill sessions directly; decoupling them prevents duplicate fulfillment.

### B. Deep Answer (2m)
Consider a checkout scenario:
1. Stripe emits `checkout.session.completed` (`evt_101`) for session `cs_abc`.
2. A delayed synchronous payment emits `checkout.session.async_payment_succeeded` (`evt_102`) for the same session `cs_abc`.
Both events are valid, verified, and distinct provider events. Both will be accepted into the inbox with separate event IDs.
However, granting customer entitlements or provisioning an order is a single business operation. The sample business schema enforces:
`CONSTRAINT uq_entitlements_checkout_session UNIQUE (checkout_session_id)`
When the worker processes `evt_101`, it grants the entitlement. When the worker processes `evt_102`, the atomic conflict check detects that `cs_abc` already has an entitlement and skips double-granting.
Binding business fulfillment to `stripe_event_id` would fail to detect that `evt_101` and `evt_102` represent the exact same customer purchase.

---

## 10. Why Official Stripe Java SDK for Signature Verification?

### A. Short Answer (30s)
The official SDK (`Webhook.Signature.verifyHeader`) provides a vetted, constant-time HMAC-SHA256 comparison that prevents timing attacks and adheres precisely to Stripe's v1 signature specification and timestamp tolerance rules.

### B. Deep Answer (2m)
Writing custom cryptography for webhook verification introduces subtle vulnerabilities:
1. **Timing Attacks:** Comparing HMAC digests with `String.equals()` leaks timing information character by character. The official SDK uses `MessageDigest.isEqual()`, which executes in constant time.
2. **Timestamp Replay Attacks:** Stripe signatures include a timestamp (`t=...`). The official SDK verifies that the timestamp is within the configured tolerance (default 300 seconds), preventing attackers from replaying captured historical webhooks.
3. **Spec Adherence:** Stripe signatures can contain multiple space-separated signature variants (`t=...,v1=...,v0=...`). The SDK handles header parsing robustly.

---

## 11. Why Must the Original Request Body Be Preserved?

### A. Short Answer (30s)
The Stripe signature is an HMAC computed over the exact byte sequence sent over the wire. Modifying even a single whitespace character, newline, or JSON key order alters the HMAC hash, causing signature verification to fail.

### B. Deep Answer (2m)
Stripe generates:
`HMAC-SHA256(secret, timestamp + "." + raw_payload_bytes)`
If Spring MVC parses the request into a JSON object via Jackson and later reserializes it:
- Key order may shift.
- Floats or big decimals may format differently (e.g. `10.0` vs `10`).
- Whitespace or indentation changes.
- Unicode escape sequences (`\u0026` vs `&`) can differ.
Even a 1-bit difference produces a completely different cryptographic digest.
Our `StripeWebhookController` reads raw bytes directly from `HttpServletRequest.getInputStream()` into a byte array, decodes it as UTF-8, and verifies that exact string.

---

## 12. Typed Event Deserialization vs. JSON Tree Parsing

### A. Short Answer (30s)
Typed SDK deserialization (`Webhook.constructEvent`) breaks when Stripe adds new enum values, alters nested resource schemas, or when API versions differ between the Stripe account and SDK. JSON tree parsing (`ObjectMapper.readTree`) safely extracts only the needed envelope fields (`id`, `type`, `resourceId`) without brittle coupling.

### B. Deep Answer (2m)
Stripe's SDK models are tightly bound to a specific API release (e.g., `2024-06-20`). If a merchant’s webhook endpoint in the Stripe dashboard is configured on an older or newer API version:
- Polymorphic objects or added enum values cause typed Gson deserializers to throw `JsonSyntaxException`.
- A webhook with a valid signature and valid payment would be rejected with HTTP 400 simply because an unrelated nested field could not be deserialized.
By using Jackson's tree model (`readTree`), our `EventClassifier` extracts only:
- `/id`
- `/type`
- `/livemode`
- `/account`
- `/data/object/id`
This ensures extreme durability across Stripe API version upgrades.

---

## 13. Why `TransactionAwareDataSourceProxy` Is Mandatory

### A. Short Answer (30s)
Without `TransactionAwareDataSourceProxy`, `db-scheduler` calls `dataSource.getConnection()` and receives a non-transactional connection from the pool, causing task scheduling to commit immediately and independently of the Spring transaction.

### B. Deep Answer (2m)
In standard Spring JDBC, `@Transactional` binds a connection to `TransactionSynchronizationManager`. Spring's `JdbcTemplate` accesses this connection via `DataSourceUtils.getConnection(dataSource)`.
However, third-party libraries like `db-scheduler` do not depend on Spring and directly invoke `dataSource.getConnection()`. On a raw `HikariDataSource`, this returns an unmanaged connection with `autoCommit = true`.
When `TransactionAwareDataSourceProxy` wraps the DataSource:
Its `getConnection()` method overrides default behavior to return the existing transaction-bound connection if a Spring transaction is active.
This ensures `db-scheduler`'s SQL `INSERT INTO scheduled_tasks` runs on the **same physical JDBC connection** as `JdbcStripeInboxRepository`, guaranteeing atomic commit and rollback.

---

## 14. What T06 Proves and Does Not Prove

### A. What T06 Proves
1. **Proven:** Calling `repository.insert()` and `schedulerClient.schedule()` inside a Spring `@Transactional` block enlists both operations into the same physical PostgreSQL transaction.
2. **Proven:** On transaction commit, both the inbox event row and the scheduled task row are visible to external database connections.
3. **Proven:** When an exception is thrown before commit, Spring rolls back the transaction, and **neither row exists** in PostgreSQL.

### B. What T06 Does Not Prove
1. It does not prove that the downstream worker can successfully process the event (Phase 3).
2. It does not prove that network connections between Stripe and the server will never drop.
3. It does not prove that the database itself will never suffer hardware corruption.

---

## 15. Why the Phase 3 Worker Is Not Activated in Phase 2

### A. Short Answer (30s)
Phase 2 is the durable acceptance boundary. Activating a worker before authoritative business fulfillment is implemented would require either a dummy no-op handler (which silently discards real work) or marking events completed prematurely, which violates correctness.

### B. Deep Answer (2m)
In a phased production rollout, components must fail safely rather than simulate fake success:
- If we registered a task handler that returned `void` successfully, `db-scheduler` would mark the task completed and delete it from `scheduled_tasks`, permanently losing the processing instruction before Phase 3 exists.
- In our implementation, `stripe.inbox.scheduler-execution-enabled` is `false` by default, and the task definition explicitly throws `UnsupportedOperationException`.
- This ensures scheduled tasks accumulate durably in PostgreSQL with `execution_time <= NOW()`, perfectly staged for the Phase 3 worker to pick up and fulfill authoritatively.
