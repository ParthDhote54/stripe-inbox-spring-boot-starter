# Phase 3 architecture defence

The historical takeover/master-guide documents describe the pre-implementation snapshot. Current behavior and evidence are in ADR-011, ARCHITECTURE and PHASE-3-VALIDATION-REPORT.

## Explain the transaction protocol from first principles

**20 seconds:** We commit receipt and executable intent together, retrieve Stripe state without holding database resources, then commit validated merchant writes and the inbox outcome together.

**90 seconds:** TX1 removes the insert/enqueue dual-write gap using a transaction-aware scheduler client. TX2 records an attempt before remote work. TX3 checks the claim generation under a row lock, validates the stored merchant order and writes entitlement/order/inbox outcome atomically. Scheduler removal happens afterward, so a crash there must safely replay a terminal inbox. Attempts can repeat; one entitlement row comes from a separate business unique key.

**Deep reconstruction:** Draw every commit and ask what persists if the process dies immediately after it. After TX2 the scheduler revives a dead execution and a newer claim supersedes its generation. All outcome/error writes check ownership. After TX3, terminal replay does no business work. Never infer that a unique row made an external API call exactly once.

Code: StripeInboxIngestionService, StripeInboxTaskDefinitions, CheckoutEventProcessingService, CheckoutFulfillmentService. Evidence: T06, ProductionIngestionAtomicityTest, CheckoutProcessingIntegrationTest. Follow-up: what happens when recording RETRYING fails? Failure propagates; PROCESSING can be reclaimed after scheduler redelivery. Retry limits remain Phase 4.

## Why the task definition matters

In db-scheduler 15.4.2, normal one-time handler return produces OnCompleteRemove. Logging and returning without fulfillment is successful completion to that engine. The initial failing safety test exposed a real conditional execution risk, not default automatic consumption: background execution was disabled by default. Both static and auto-configured staging definitions now throw, and an actual scheduler test verifies the task survives failed premature execution.

SchedulerClient only enqueues; Scheduler also executes. Both implement the client interface, so the transactional enqueue client is primary when the engine is enabled. Wrapping only enqueue access preserves Boot's application DataSource and transaction-manager wiring. Explicit execution without complete worker dependencies fails startup. Engine initialization waits for migrations and uses a unique instance name.

## Why authoritative payment state and merchant validation are separate

The event says that a provider event occurred. The retrieved Session supplies current state. Neither alone proves the Session belongs to this merchant order. The sample compares stored Session ID, order UUID in client_reference_id and metadata.order_id, customer, mode, expected total and currency. It requires complete/paid, or complete/no_payment_required for a zero-cost order. Its contract requires a Stripe customer and one fixed entitlement product. Delayed failure never regresses a fulfilled order; unpaid observations grant nothing.

Browser returns require an order capability and retrieve the stored Session ID, then invoke the same transactional merchant operation. A browser-supplied Session ID is not permission to grant an entitlement. Future known-order reconciliation can reuse that operation without an inbox identity. Token issuance must remain trusted server-side integration; sample tokens are reusable and have no expiry.

## Why retain generation checks without claiming universal fencing superiority?

PROCESSING can survive a worker crash, and the old process can resume after the scheduler considers it dead. A generation guards mutable lifecycle/error state as well as merchant completion. The controlled stale-worker test pauses retrieval with latches, lets another attempt complete, then proves the old attempt cannot overwrite it. This is evidence for this transaction protocol, not proof that fencing beats monotonic insert-only writes or optimistic locking in every system. No remote system enforces this token.

## Alternatives and limits

PostgreSQL makes identity and executable intent share one transaction. Kafka/Redis plus an outbox is valid for other requirements; separate writes introduce a recovery gap. JdbcTemplate makes conflict predicates and row counts visible; JPA can execute native SQL too. A long transaction across Stripe retrieval wastes connection/lock capacity and increases failure coupling. LLM/MCP orchestration has no role in these deterministic payment rules.

Current tests use real PostgreSQL and actual scheduler engines but modeled Stripe Sessions. Scheduler restart is in one JVM with persisted dead-worker state. No live Stripe payment, OS process-kill, hosted Linux CI, benchmark, production adoption or external-effect guarantee is claimed. Bounded retries/DEAD handling are the next milestone; reconciliation comes later.
