# Project architecture master guide

Historical takeover guide: planned/absent features and the 43-test baseline below describe the initial snapshot. Use [Phase 3 architecture defence](PHASE-3-ARCHITECTURE-DEFENCE.md) and [current validation](../PHASE-3-VALIDATION-REPORT.md) for the implemented worker, shared fulfillment and 80-test evidence.

2026-11-14. Use this guide to reconstruct the design, not to memorize claims. Current evidence: 43 tests run, 42 pass, one staging-safety failure; no worker acceptance tests, live Stripe verification or hosted CI result. See [takeover report](../PROJECT-TAKEOVER-REPORT.md), [hardening audit](../PHASE-2.1-HARDENING-AUDIT.md) and [Phase 3 plan](../PHASE-3-IMPLEMENTATION-PLAN.md). Statements about future workers/reconciliation below are design intent unless explicitly identified as implemented.

## Reconstruct the system from its invariants

One Stripe event is identified by account, mode and event ID. One business purchase is identified by Checkout Session ID. One durable inbox row has its own UUID, also used as task instance ID. Those three identities answer different questions: “have we accepted this event?”, “have we granted this purchase?” and “which persisted work item is this?”

For a newly supported event, TX1 commits inbox plus scheduler instruction together before HTTP acknowledgement. For unsupported event/account context, it commits an IGNORED audit row without scheduling. Duplicate event inserts use PostgreSQL uniqueness and do not enqueue again. The scheduled instruction is durable intent, not completed fulfillment.

```mermaid
flowchart LR
    A[Raw UTF-8 webhook body] --> B[SDK signature verification]
    B --> C[Envelope classification]
    C --> D[TX1 inbox insert and task enqueue]
    D --> E[HTTP acknowledgement after commit]
    D --> F[db-scheduler execution: partial worker]
    F --> G[Short claim transaction]
    G --> H[Stripe Session retrieval outside transaction]
    H --> I[Planned merchant validation and database fulfillment]
```

Database uniqueness proves at most one row per key. It does not prove that a remote API, email, license issuer or human shipment ran only once. Durability also depends on PostgreSQL configuration, storage and backup/recovery assumptions.

## Decision dossier

| Decision | Problem / requirement / fit | Alternatives and trade-off | Failure / evidence / reconsider when |
|---|---|---|---|
| PostgreSQL inbox | durable event identity plus transactional scheduler handoff; both tables share one database | memory loses restart state; separate broker needs an outbox/recovery protocol; PostgreSQL adds operational load | DB outage rejects ingress; T06/repository tests; reconsider for independently scaled consumers or measured capacity constraints |
| db-scheduler | persist executable intent without a second infrastructure commit | Quartz is valid with broader scheduling requirements; Kafka/outbox is valid for fan-out; scheduler polling adds DB work | no-op completion can delete tasks; real engine not yet tested here; reconsider if execution semantics cannot meet measured requirements |
| JdbcTemplate | make unique conflict and conditional claim SQL explicit | JPA supports native SQL and can be correct; JDBC adds manual mapping | wrong predicates can corrupt lifecycle; repository tests cover a subset; reconsider if a larger domain benefits from ORM |
| Separate identities | multiple events can concern one purchase | event-only dedup leaves business duplication; business-only dedup loses provider audit | unique entitlement/session tests; worker cross-event convergence absent; change key only when business operation changes |
| Authoritative retrieval | webhook snapshots can precede current payment state | payload-only is cheaper but may be stale; API adds latency/outage dependency | gateway code exists, acceptance tests absent; reconsider with a validated immutable event contract |
| Short transactions | avoid holding locks/connections during remote calls | one long transaction is simpler but ties DB capacity to network behavior | partial templates/assertion exist; no outer-transaction test; adjust boundaries only with evidence |
| Real PostgreSQL tests | rely on conflict/locking/transaction behavior | H2/mocks useful for local logic, insufficient proof of PostgreSQL semantics | current 37 starter tests pass; suite not fully green; expand matrix before claiming other versions |
| Typed deterministic services | payment rules are fixed application logic | tool-selection agents/MCP do not solve this domain requirement | no LLM dependency needed; reconsider only for a separate justified feature outside payment correctness |

## Interview questions and evidence

Each entry gives a short answer, an expanded answer, a reconstruction detail, and a code/ADR/test trail. Planned tests are explicitly labeled.

### 1. Why build this?

**20 seconds:** To durably accept Stripe events and separate receipt from recoverable merchant fulfillment.

**90 seconds:** A short synchronous handler can be adequate. This component targets operations that must survive crashes and duplicate triggers across several business steps. Acknowledgement follows persisted intent, while fulfillment can be retried independently.

**Deep detail:** Derive the crash windows around each database commit and HTTP response. Current proof stops largely at acceptance and repository idempotency.

**Trail:** `starter/.../service/StripeInboxIngestionService.java`; ADR-001/002; T06. **Trade-off/follow-up:** extra DB state and operations; when is Stripe redelivery alone sufficient?

### 2. What merchant problem does it solve?

**20 seconds:** A customer payment event must become durable, auditable business work even if the receiving process fails.

**90 seconds:** Receipt, scheduling, payment validation and entitlement granting have different failure boundaries. Persisting event identity and execution intent together removes one dangerous gap; a separate business key prevents different events duplicating a purchase.

**Deep detail:** Event identity is transport history; Session identity is merchant operation history. Both must survive process memory loss.

**Trail:** provider identity model, V1, sample V100; ADR-003/004; repository and entitlement tests. **Trade-off/follow-up:** more persistence; why are two unique constraints needed?

### 3. When should a merchant not use it?

**20 seconds:** When a simple idempotent webhook handler is sufficient, or PostgreSQL-backed scheduling does not fit the deployment.

**90 seconds:** Short single-stage fulfillment may not justify a second lifecycle. This implementation also does not support Connect fulfillment, multiple providers or a general streaming platform. There is no measured requests-per-second adoption threshold.

**Deep detail:** Start from recovery and operational requirements, then compare cost. Do not use the old 2,000 events/second statement as evidence.

**Trail:** WHEN-NOT-TO-USE; classifier; ADR-001/007; EventClassifierTest. **Trade-off/follow-up:** simplicity versus recoverability; what does the merchant already operate?

### 4. What if the same event arrives twice?

**20 seconds:** The database provider-identity constraint permits one row; duplicate delivery skips task enqueue.

**90 seconds:** Two application threads may both see no row. INSERT ON CONFLICT lets PostgreSQL arbitrate rather than trusting an existence check. The losing insert is an expected duplicate outcome, not a transaction-aborting unique exception.

**Deep detail:** The key includes normalized account and mode. Different event IDs still need business idempotency. Current duplicate response UUID is incorrect and flagged for repair.

**Trail:** JdbcStripeInboxRepository INSERT_SQL; ADR-003; concurrentDuplicateDeliveryRaceSafety and ingestion duplicate test. **Trade-off/follow-up:** retained identity consumes storage; what happens after payload purge?

### 5. Crash after commit but before response?

**20 seconds:** Work is already durable; a repeated delivery conflicts with the stored identity and creates no second task.

**90 seconds:** The sender cannot infer whether the server committed from a missing response. Durable identity lets the receiver resolve that uncertainty on redelivery. HTTP success means acceptance, not entitlement completion.

**Deep detail:** The task survives only under database durability assumptions. T06 proves rollback/commit, not an actual process-kill/HTTP-redelivery scenario.

**Trail:** ingestion service, V1/V2; ADR-002/003; T06 plus duplicate ingestion test. **Trade-off/follow-up:** cannot atomically commit a database and network response; how should retrying clients interpret acknowledgement?

### 6. Why schedule in the same transaction?

**20 seconds:** Separate commits create a crash window that can leave accepted events without work instructions.

**90 seconds:** Committing the inbox then publishing elsewhere can strand a row. Publishing first can expose uncommitted or rolled-back work. A shared PostgreSQL transaction makes the initial two records visible together.

**Deep detail:** TransactionAwareDataSourceProxy binds scheduler JDBC calls to the Spring-managed connection. This requires compatible transaction-manager/DataSource wiring.

**Trail:** auto-configuration/client factory; ADR-002; T06. **Trade-off/follow-up:** same-database coupling; what would an outbox change?

### 7. How did you prove atomicity?

**20 seconds:** Real PostgreSQL, actual SchedulerClient, forced rollback and independent post-transaction queries.

**90 seconds:** T06 commits one insert-plus-schedule case and confirms both records. It throws after scheduling in another case and confirms neither record. A mock call assertion would not prove the scheduler's transaction participation.

**Deep detail:** Independent JdbcTemplate uses raw unmanaged connections. The remaining gap is equivalent proof through the actual proxied production ingestion bean.

**Trail:** T06AtomicRollbackIntegrationTest; ADR-002/010. **Trade-off/follow-up:** integration tests need Docker; could a test accidentally read its own uncommitted writes?

### 8. Why not Kafka?

**20 seconds:** This scope needs a single database acceptance transaction; Kafka would need a reliable bridge such as an outbox.

**90 seconds:** Kafka is useful for streaming and independent consumers. A PostgreSQL insert followed by Kafka publish still has two commits. An outbox plus relay/CDC is a valid architecture if those benefits justify additional operations.

**Deep detail:** Broker delivery semantics do not atomically update merchant SQL state on their own. Compare requirements rather than product reputations.

**Trail:** ingestion service; ADR-001/002, which should expand the explicit Kafka/outbox rationale; T06. **Trade-off/follow-up:** limited fan-out; when would independent replay become a requirement?

### 9. Why not Redis?

**20 seconds:** A Redis write does not automatically share the PostgreSQL inbox transaction.

**90 seconds:** Redis supports transactions and useful queue patterns. The relevant issue is recovery across two systems, plus persistence configuration and operational ownership. This project can keep intent and event identity in the existing SQL database.

**Deep detail:** Do not describe Redis as lacking transactions or assert universal persistence defaults. Evaluate a concrete deployment and bridge protocol.

**Trail:** scheduler enqueue; ADR-001/002; T06. **Trade-off/follow-up:** PostgreSQL load versus another service; how would a relay recover interrupted delivery?

### 10. Why PostgreSQL?

**20 seconds:** Durable relational constraints and transactions match this inbox plus scheduler model.

**90 seconds:** Composite uniqueness handles concurrent duplicate arrival. ON CONFLICT provides a normal duplicate outcome. SQL transactions bind event and task creation; row locks and conditional updates can later protect fulfillment.

**Deep detail:** Durability depends on storage/configuration; “ACID” is not a claim of immunity to database loss. Tested server major is 16, not an established 14+ support range.

**Trail:** V1–V3; ADR-001/003; migration/repository/T06 tests. **Trade-off/follow-up:** database operation/maintenance; what is the backup and recovery objective?

### 11. Why JdbcTemplate?

**20 seconds:** Critical conflict and conditional-update SQL is explicit and easy to inspect.

**90 seconds:** JPA could run native SQL. For these small persistence paths, JdbcTemplate keeps row counts, RETURNING and lock predicates visible without an ORM lifecycle. The cost is manual SQL and mapping maintenance.

**Deep detail:** Correctness comes from constraints and transactional predicates, not from choosing JDBC as a brand. V3 also demonstrates why row mapping must evolve with schema.

**Trail:** JdbcStripeInboxRepository; ADR-003, plus a dedicated persistence ADR is proposed; repository tests. **Trade-off/follow-up:** boilerplate; when would richer aggregate mapping justify ORM?

### 12. Why db-scheduler?

**20 seconds:** It persists task intent in PostgreSQL and supplies execution, locking and recovery APIs.

**90 seconds:** SchedulerClient enqueues; Scheduler polls and executes. Keeping them distinct allows ingestion before worker activation. We should use its engine rather than independently poll scheduled_tasks.

**Deep detail:** In 15.4.2 normal one-time completion removes the task, default failure retries after five minutes, and dead-execution revival is separate from application DEAD. These semantics explain the current staging bug.

**Trail:** StripeInboxTaskDefinitions/auto-config; ADR-002/008; T06 passes, UnfinishedWorkerSafetyTest fails. **Trade-off/follow-up:** polling load; what is the failure handler contract?

### 13. Why retrieve Stripe state outside the transaction?

**20 seconds:** Remote latency must not hold database locks or connections needed by other work.

**90 seconds:** Commit a short claim, retrieve current state, then open a short fulfillment transaction. The gap introduces concurrency to handle explicitly, but avoids coupling database capacity to API responsiveness.

**Deep detail:** REQUIRES_NEW does not prevent an outer transaction resuming around retrieval. Gateway asserts no transaction; the orchestration contract still needs tests and correction.

**Trail:** processing service/gateway; planned transaction-boundary ADR; gateway/worker integration tests planned. **Trade-off/follow-up:** state may change between retrieval and commit; which monotonic business rule remains safe?

### 14. How do you handle asynchronous payment?

**20 seconds:** Checkout completion is not proof of settlement; authoritative payment state controls entitlement eligibility.

**90 seconds:** An unpaid completed Session remains unfulfilled. A later success event goes through the same operation. Failure observations do not regress an already fulfilled order, and free orders require an explicit merchant policy.

**Deep detail:** Stripe's [fulfillment guidance](https://docs.stripe.com/checkout/fulfillment) describes delayed success and repeated concurrent triggers. Current worker has branches, but the sample's validated merchant implementation and payment tests are absent.

**Trail:** EventClassifier/CheckoutEventProcessingService; ADR-006 plus payment-state ADR planned; delayed/reordered payment tests planned. **Trade-off/follow-up:** dependency on later events; how does reconciliation cover missing fulfillment?

### 15. How prevent duplicate entitlement records?

**20 seconds:** Unique checkout_session_id plus INSERT ON CONFLICT DO NOTHING.

**90 seconds:** Duplicate event delivery and different events for one Session can both reach fulfillment. Business identity must therefore be checked by a database constraint independent of event identity. The operation returns granted versus already granted.

**Deep detail:** One entitlement row does not ensure it was associated with the correct order or that an external action occurred once. Merchant validation and transaction composition remain required.

**Trail:** SampleCheckoutRepository, V100; ADR-004; CheckoutEntitlementIdempotencyIntegrationTest. **Trade-off/follow-up:** one entitlement per Session is a domain choice; how would multiple products change the key?

### 16. What if two workers process the same event?

**20 seconds:** Scheduler ownership is the first layer; database business uniqueness remains the final duplicate-write authority.

**90 seconds:** Current code additionally increments generation at claim and locks the inbox before fulfillment. It can reclaim PROCESSING without expiry evidence, so it is not yet a proven safe ownership protocol. Different events for one Session still contend on business identity.

**Deep detail:** Define what happens when a claim loses: returning normally completes a one-time task. That must be safe under the scheduler's real execution model, not assumed.

**Trail:** processing service/repository SQL; Phase 3 lifecycle ADR planned; concurrent worker tests planned. **Trade-off/follow-up:** complexity versus protection; which exact writes need ownership?

### 17. What if a stale worker resumes?

**20 seconds:** It must not commit protected writes after ownership has advanced; current protection is incomplete.

**90 seconds:** TX3 compares captured generation under row lock. But retry updates currently omit the token, and permanent-error persistence failures can be swallowed. Every mutation must obey the same ownership contract.

**Deep detail:** Pause A after retrieval, let B claim a newer generation, resume A and assert both merchant and inbox writes remain safe. A generation field without this test is not evidence.

**Trail:** lockAndReadLeaseGeneration/markRetrying; fencing ADR planned; coordinated stale-worker test planned for Phase 5. **Trade-off/follow-up:** additional state; can monotonic updates eliminate this risk instead?

### 18. What does fencing protect?

**20 seconds:** Cooperating database writes guarded by a current ownership token.

**90 seconds:** A newer claim increases generation. A transaction checks the expected token before committing protected writes. The token is application state, distinct from scheduler picked/version/heartbeat fields.

**Deep detail:** The check and protected writes must be atomic under the same database lock or conditional update; checking before a remote call does not fence a later write.

**Trail:** repository claim/lock SQL; Phase 5 comparison ADR/test planned. **Trade-off/follow-up:** ownership protocol complexity; what if only the inbox update checks the token?

### 19. What does fencing not protect?

**20 seconds:** Unguarded writes and external systems that do not enforce that token.

**90 seconds:** A row lock or generation comparison cannot retract an email or stop an independent API call that already occurred. Uniqueness/monotonic operations may already make some local fencing redundant.

**Deep detail:** Compare optimistic locking, row locks, conditional transitions and generation fencing for each protected operation. Require test evidence before claiming superiority.

**Trail:** SPI transaction contract; ADR-004 and future fencing matrix; external-effect/fencing tests not implemented. **Trade-off/follow-up:** outbox or downstream idempotency; where is the actual side-effect boundary?

### 20. What can reconciliation recover?

**20 seconds:** Planned reconciliation retries fulfillment for known merchant orders with stored Session IDs.

**90 seconds:** Select a bounded aged/cooldown-eligible set, retrieve Stripe state outside transactions and invoke the shared service. This can cover delayed or missed normal processing without duplicating grants.

**Deep detail:** Proposed 50/30-minute/6-hour settings are initial configurable design values, not proven universal defaults. Persist eligibility/cooldown consistently across failures.

**Trail:** future sample reconciliation service; ADR/test planned for Phase 6. **Trade-off/follow-up:** extra API traffic; how avoid repeatedly selecting the same failing orders?

### 21. What cannot reconciliation recover?

**20 seconds:** Unknown Sessions or orders the merchant never recorded.

**90 seconds:** A known-order scan is not a replay of all Stripe history. It cannot infer missing order association safely or restore arbitrary external effects. Recovery scope must match stored identifiers and merchant authorization.

**Deep detail:** “Reconciliation” describes this bounded query's coverage, not guaranteed complete payment discovery.

**Trail:** future known-order query; Phase 6 ADR/test planned. **Trade-off/follow-up:** bounded scope; what independent accounting process would detect unknown payments?

### 22. What happens at the retry limit?

**20 seconds:** There is currently no configured application retry limit; bounded DEAD handling belongs to Phase 4.

**90 seconds:** The intended policy persists a terminal failure before safely removing/completing its task. Retry timing belongs to the scheduler; application attempts should count claims once. A DB failure while recording DEAD must preserve retryability.

**Deep detail:** Pinned MaxRetriesFailureHandler uses prior consecutiveFailures plus one and a strict greater-than comparison. Characterize exact counting and crash paths before integrating it with inbox DEAD.

**Trail:** Tasks defaults, InboxStatus.DEAD; retry ADR/tests planned. **Trade-off/follow-up:** finite retries require operator recovery; what is safe manual replay?

### 23. What are the limitations?

**20 seconds:** Current proof covers acceptance and repository idempotency; one test fails and worker behavior is incomplete.

**90 seconds:** Connect fulfillment, bounded retries, reconciliation, external effects, live Stripe E2E, broader version support and capacity claims lack evidence. The sample does not yet validate and fulfill paid orders end to end.

**Deep detail:** A supported engine and compiling worker are code presence. They are not passing crash/concurrency evidence. The unborn Git repository also lacks reproducible commit provenance.

**Trail:** takeover/audit; all current reports; UnfinishedWorkerSafetyTest failure. **Trade-off/follow-up:** controlled scope; what exact evidence permits worker activation?

### 24. What assumptions apply to merchant downstream systems?

**20 seconds:** Database fulfillment must join the intended transaction; external systems need independent idempotency or an outbox.

**90 seconds:** Merchant code must validate stored order ownership, amount, currency and customer association, avoid network calls inside TX3, and keep transitions monotonic. An SPI implementation using a separate transaction can break atomic entitlement/inbox completion.

**Deep detail:** Sharing a method invocation is insufficient: same transaction manager/DataSource and propagation determine atomicity. An outbox record can join TX3; its delivery remains repeatable.

**Trail:** CheckoutFulfillmentSpi, planned shared service; ADR-004 and transaction ADR planned; rollback-composition tests planned. **Trade-off/follow-up:** strict contract; how prove a merchant integration follows it?

### 25. What changes at much higher scale?

**20 seconds:** Measure the workload and bottlenecks before choosing additional infrastructure.

**90 seconds:** Inspect DB write/lock pressure, scheduler polling, API rate limits and operational needs. Tune batches/indexes and retention with measurements. If independent consumers or sustained scale justify a broker, retain reliable handoff through an outbox/CDC design.

**Deep detail:** More threads can exhaust API/connection capacity without improving throughput. Ordering per business operation and downstream idempotency survive any transport change.

**Trail:** scheduler properties, SQL indexes; future measured capacity ADR/benchmark; no existing performance evidence. **Trade-off/follow-up:** operational complexity; which measured requirement is the current design failing?

## How to keep this guide honest

For each future milestone, replace planned trails with actual test names/results and record the commit. Update related ADRs when a decision changes rather than inventing a justification afterward. The existing older defence guide still has unsupported timing/exactly-once language; this guide and the audit explicitly flag those statements for correction. Do not quote its claims as established behavior.
