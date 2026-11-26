# ADR-011: Checkout worker transactions and merchant contract

Status: accepted for Phase 3 implementation, 2026-11-14. Phase 4 retry bounds remain separate.

Phase 4 amendment (2026-11-15): bounded policy, DEAD validation outcomes, durable due times and error diagnostics supersede the Phase 3 retry/404 descriptions below. See [ADR-012](ADR-012-bounded-retries-and-terminal-handoff.md).

## Problem and requirement

Durable acceptance must become a validated merchant entitlement without holding database locks during Stripe HTTP calls. Repeated tasks and different events for the same Checkout Session must converge. Merchant writes and inbox completion must roll back together.

## Decision

Use the registered db-scheduler OneTimeTask and its supported Scheduler engine. Keep its permanent task name and inbox UUID instance identity. Default execution remains disabled. A staging handler throws rather than returning successful completion. Explicit execution without worker dependencies fails startup. The enqueue-only SchedulerClient wraps the application DataSource in TransactionAwareDataSourceProxy; it is primary when an execution Scheduler also implements SchedulerClient. Boot's application DataSource/transaction manager remain intact. Scheduler initialization depends on database initialization.

Processing entry rejects an ambient Spring transaction. A short claim transaction increments attempts and generation. Stripe retrieval runs after claim commit, outside a transaction. TX3 locks the inbox, checks generation and PROCESSING state, then calls a merchant SPI on the same transaction manager. Entitlement, order transition and inbox outcome commit together. A failed outcome update rolls them back. The task's subsequent completion/removal is a separate scheduler operation; terminal inbox replay therefore returns safely.

Scheduler dead-execution redelivery may reclaim PROCESSING. This does not prove the former process is stopped. Generation checks therefore guard both fulfillment and retry/error writes. Concurrent retrieval is possible; stale protected database commits are rejected. Generation is not a remote API fencing token and is not the scheduler's internal version. Attempts count successful claims, including recovery claims; they are not incremented by scheduler callbacks.

The sample's shared CheckoutFulfillmentService requires stored Session association, internal UUID in both client_reference_id and metadata.order_id, matching mode/amount/currency, matching expected customer when present, and a non-null Stripe customer. Its fixed one-time PRO_MEMBERSHIP contract grants only for a complete Session that is paid, or no_payment_required with zero expected amount. It does not handle guest entitlements, variable products, subscription lifecycle, refunds or disputes. Unpaid observations grant nothing and cannot regress a fulfilled order. Event type is a trigger, not payment proof; current validated Session state controls the operation even for a delayed failure event.

Webhook calls join TX3 using MANDATORY propagation. Browser/future reconciliation callers invoke the same domain logic through a transactional overload. Browser returns authenticate an order-bound random 256-bit capability whose SHA-256 digest is stored; they retrieve the Session ID from the order, never from browser input. The optional POST endpoint is disabled by default. Token issuance is a trusted server-side method, not a public HTTP endpoint. Tokens are reusable for idempotent returns and can be rotated by reissuance; expiry and full merchant identity integration are outside this sample.

Official SDK RequestOptions use per-request credentials, 5-second connection and 15-second read timeouts and zero internal network retries so scheduler attempts have clear ownership. HTTP 404 records an ignored missing resource. Network/429/5xx and repairable credential/permission failures propagate for scheduler retry. Error persistence uses fixed codes, not SDK payloads. Default scheduler retries remain unbounded at five-minute intervals until Phase 4.

## Alternatives and trade-offs

- One transaction across HTTP would simplify local ordering but couple locks/connections to network delays. Rejected.
- Stateless insert-only fulfillment plus monotonic writes could avoid generation state in simpler domains. Here existing attempt/lifecycle state also needs protection during reclaim. The broader fencing comparison remains Phase 5.
- An ORM can execute the same SQL. JdbcTemplate keeps conflict predicates, locks and affected counts explicit in this small persistence layer.
- Kafka or Redis with a PostgreSQL outbox is valid when independent consumers justify it. Direct writes to both systems add a commit gap. Neither additional service is required here.
- An external-effect outbox would be appropriate for email/provisioning. No external side effect is performed by TX3 in this sample.

## Failure scenarios and evidence

ProductionIngestionAtomicityTest exercises the proxied ingestion bean with real scheduler insertion and independent PostgreSQL queries. CheckoutProcessingIntegrationTest covers payment states, mismatches, concurrent browser/webhook fulfillment, failed inbox outcome rollback, transient recovery, terminal replay and durable scheduler restart states. A coordinated stale-attempt test checks that a superseded worker cannot regress a newer outcome. SchedulerActivationIntegrationTest exercises production engine startup/registration. Gateway tests inspect SDK projection, transaction rejection and failure classification without using Stripe credentials.

The restart test models persisted dead-worker state and restarts real scheduler instances in one JVM; it is not an operating-system process-kill test. Test-mode Stripe E2E, process suspension/termination testing, retry bounds and hosted Linux CI remain separate validation work. Reconsider the contract if the merchant needs guest Checkout, subscriptions, multiple product entitlements, Connect, external effects or measured independent scaling.
