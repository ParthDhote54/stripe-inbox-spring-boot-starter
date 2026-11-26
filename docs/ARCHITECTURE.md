# Architecture

The starter accepts Stripe Checkout snapshot events durably, then processes them through db-scheduler. Provider identity is `(stripe_account_id, livemode, stripe_event_id)`; the platform account is normalized to `_platform_`. Inbox UUID identifies a task. Checkout Session ID identifies merchant fulfillment. These keys remain separate.

```mermaid
sequenceDiagram
    participant Stripe
    participant HTTP as Webhook controller
    participant DB as PostgreSQL
    participant Worker as db-scheduler / worker
    participant API as Stripe Session API
    participant Merchant as CheckoutFulfillmentService
    Stripe->>HTTP: raw body and signature
    HTTP->>HTTP: bounded UTF-8 body, SDK verify, classify
    HTTP->>DB: TX1 inbox INSERT + scheduler enqueue
    DB-->>HTTP: commit
    HTTP-->>Stripe: acknowledgement of acceptance
    Worker->>DB: TX2 claim, increment attempt/generation; commit
    Worker->>API: retrieve Session outside transaction
    API-->>Worker: authoritative Session view
    Worker->>DB: TX3 lock/check generation and PROCESSING
    Worker->>Merchant: join transaction, validate merchant contract
    Merchant->>DB: entitlement UPSERT, monotonic order update
    Worker->>DB: inbox outcome; commit TX3
    Worker->>DB: scheduler completion/removal separately
```

Unsupported event/account contexts commit an IGNORED audit record without a task. Duplicate provider identity returns the persisted inbox UUID and skips enqueue. HTTP 2xx acknowledges acceptance after commit, not fulfillment. Persistence failures propagate rather than acknowledging partially accepted work.

The enqueue SchedulerClient alone uses TransactionAwareDataSourceProxy. Boot retains the application's DataSource and transaction manager. When both enqueue client and execution Scheduler exist, the transactional client is primary. The engine starts only on explicit `stripe.inbox.scheduler-execution-enabled=true`, requires a processing service, and waits for database initialization. Missing worker dependencies fail startup. Without a worker, the task definition throws; no successful no-op can discard staged work. Each engine has a unique instance name. There is no application polling loop against scheduled_tasks.

Worker entry rejects ambient database transactions. TX2 commits ownership before network access. Scheduler dead-execution redelivery can reclaim PROCESSING, advancing generation; a prior worker may still be alive, so TX3 and failure-state writes lock/check generation. All merchant writes use the same transaction manager. Failed conditional completion rolls back entitlement/order writes. Failed terminal persistence propagates. Scheduler completion is separate from TX3; terminal replay is safe.

The sample owns orders and entitlements. CheckoutFulfillmentService is shared by webhook TX3, browser returns and future reconciliation. It validates the stored Session/order association, both client_reference_id and metadata.order_id against internal order UUID, mode, expected amount/currency and expected customer. This fixed one-time entitlement sample requires a non-null Stripe customer and a complete Session; it does not implement subscription lifecycle or guest entitlements. Paid state grants once; no_payment_required grants only for a zero-cost order. Unpaid observations grant nothing, and delayed failure cannot regress a fulfilled order.

Browser return is an optional POST `/checkout/orders/{orderId}/return` with `X-Checkout-Return-Token`. A trusted server-side caller issues the random capability after associating an order with Checkout; only its SHA-256 digest is stored. There is no public issuance endpoint. The browser supplies no trusted Session ID: retrieval uses the stored order. Tokens are reusable, rotatable, and have no expiry in this sample. Set `sample.checkout.return-enabled=true` only when integrating that issuance flow. Stripe API credentials are still required for retrieval.

## Modules and migrations

- `starter`: controller, classification/signatures, transactional ingestion, inbox repository, task definition/engine, SDK gateway, processing lifecycle and merchant SPI. V1/V2 create inbox/scheduler, V3 permits retained-payload purge and records purge time. No purge job exists.
- `sample-checkout-app`: merchant repository/domain, shared fulfillment, capability return service/controller. V100 creates merchant tables; V101 adds payment/customer fields; V102 adds per-order mode and return-token digest.
- Both migration locations resolve through `classpath:db/migration` in the sample. Applied migrations remain unchanged. Starter V4 adds safe latest-failure diagnostics, retry due/dead timestamps, dead reason and nonnegative counters. The sample explicitly enables Flyway out-of-order processing so V4 can follow an existing V102 merchant history; consumers must review this upgrade policy themselves.

Official SDK 26.1.0 uses per-request credentials with 5-second connect and 15-second read timeout and zero internal retries. Safe codes distinguish network, rate limit, server and repairable credential failures. HTTP 404 and accepted-work validation mismatches become DEAD for investigation; valid unpaid observations remain IGNORED/PAYMENT_PENDING. Missing merchant state returns NOT_READY and consumes the same bounded retry budget.

## Bounded processing and scheduler handoff

TX2 locks current state and checks terminal status, reservation budget and database-time due eligibility before incrementing once. Default maximum is eight committed reservations, including initial and interrupted reservations. On failure, a separate guarded transaction records RETRYING with a database-relative due time or DEAD with safe diagnostic fields. Equal jitter uses half-to-full capped exponential delay, initially 30s, factor 2, cap 30m. Failure hooks never increment inbox attempts or make terminal decisions based on scheduler failure counts.

The supported failure hook reads the durable due time and reschedules using captured scheduler execution/version. Dead-execution recovery reuses it or persists a recovery delay without charging another reservation. Admission before due raises a safe deferred signal instead of completing the one-time task. Lost terminal commit acknowledgements are resolved by reading the row; scheduler cleanup is never allowed before a durable terminal decision.

If recovery finds the budget already exhausted, it commits DEAD and advances generation before any additional retrieval. A reservation that committed but never reached HTTP is not refunded. Stale outcomes cannot mutate the newer generation. Terminal rows are safe to replay for cleanup. The native MaxRetriesFailureHandler is not used: its stop/remove precedes its callback, which cannot safely persist DEAD.

Malformed and orphan tasks are retained with safe fingerprint diagnostics and capped scheduling delays. They have no valid inbox budget and are an explicit operational exception to finite scheduler invocation counts. There is no replay API, custom polling loop or reconciliation job. Reconciliation is not relied on to repair a lost instruction. See [ADR-012](adr/ADR-012-bounded-retries-and-terminal-handoff.md) and [operations](PHASE-4-OPERATIONS.md).

See [ADR-011](adr/ADR-011-checkout-worker-transactions-and-merchant-contract.md), [guarantees](GUARANTEES.md), [failure modes](FAILURE-MODES.md), [test mapping](CLAIMS-TO-TESTS.md) and [Stripe evidence](OBSERVED-STRIPE-BEHAVIOR.md). No performance or broad supported-version claim follows from these tests.
