# Phase 3 implementation plan

Historical proposal. The implemented contract, results and remaining limits are in [the Phase 3 report](PHASE-3-VALIDATION-REPORT.md) and [ADR-011](adr/ADR-011-checkout-worker-transactions-and-merchant-contract.md).

2026-11-14. **Proposed, not implemented.** Start only after [Phase 2.1 exit criteria](PHASE-2.1-HARDENING-AUDIT.md) pass. The repository already contains partial worker code; refine it in small milestones rather than replace it wholesale. No worker acceptance tests currently exist.

## Design and responsibility boundaries

Keep PostgreSQL, JdbcTemplate and db-scheduler. Starter owns verified ingestion, inbox lifecycle, task execution and the Stripe gateway. Merchant sample owns expected order association, payment contract and transactional entitlement/order writes. A shared merchant `CheckoutFulfillmentService` is the only path to those business writes, whether triggered by webhook, authenticated browser return or later known-order reconciliation.

Provider identity remains `(stripe_account_id, livemode, stripe_event_id)`, business identity is `checkout_session_id`, and task instance identity is the inbox UUID under the permanent task name `stripe-inbox-process-event`. Connect remains audited/ignored; do not accidentally imply worker support for account-scoped retrieval. One deployment's API key and mode must match the configured merchant context.

```mermaid
sequenceDiagram
    participant S as db-scheduler engine
    participant W as CheckoutEventProcessingService
    participant P as PostgreSQL
    participant G as Stripe gateway
    participant F as Merchant CheckoutFulfillmentService
    S->>W: execute inbox UUID
    W->>P: TX2 claim / increment attempt and generation
    P-->>W: commit ownership token
    W->>G: retrieve authoritative Session outside DB transaction
    G-->>W: immutable current Session view
    W->>P: TX3 lock inbox and validate token/state
    W->>F: validate stored order and apply idempotent writes in TX3
    F->>P: entitlement UPSERT and monotonic order update
    W->>P: inbox terminal transition; commit TX3
    W-->>S: success only after durable application outcome
    S->>P: scheduler completion/removal (separate operation)
```

TX3 and scheduler removal are not one atomic commit. If the process dies between them, the task can run again and must observe a terminal inbox without duplicating business writes.

## Exact pinned APIs and source evidence

The resolved `com.github.kagkarlsson:db-scheduler:15.4.2` binary and its [published source artifact](https://repo.maven.apache.org/maven2/com/github/kagkarlsson/db-scheduler/15.4.2/db-scheduler-15.4.2-sources.jar) were inspected, with javap checks of the binary signatures. Do not copy APIs from current master documentation into this version.

| API in 15.4.2 | Intended use / observed semantics |
|---|---|
| `Tasks.oneTime(String)` | returns `Tasks.OneTimeTaskBuilder<Void>`; builder is nested, not a top-level OneTimeTaskBuilder |
| builder `.execute(VoidExecutionHandler<T>)` | registers the typed handler used by the actual engine |
| builder `.onFailure(FailureHandler<T>)` | supported custom retry hook |
| builder `.onDeadExecution(DeadExecutionHandler<T>)` | supported dead-execution recovery hook |
| `OneTimeTask.execute(...)` | normal handler return yields `CompletionHandler.OnCompleteRemove`; do not swallow a failed persistence operation |
| default one-time failure handler | `OnFailureRetryLater`, five-minute delay, no retry maximum |
| default dead-execution handler | `ReviveDeadExecution`, reschedules using current time; this is not inbox DEAD |
| `FailureHandler.onFailure(ExecutionComplete, ExecutionOperations<T>)` | failure callback; do not independently increment application attempts here |
| `ExecutionOperations.reschedule(...)`, `.remove()`, `.stop()` | available lifecycle operations; do not directly poll/update scheduler internals |
| `MaxRetriesFailureHandler` | compares existing consecutiveFailures + 1 with maxRetries using `>`; characterize initial-attempt/retry count before using it |
| `SchedulerClient.Builder.create(DataSource, Task<?>...)` | existing transactional enqueue factory, verified by T06 |
| `Scheduler.create(DataSource, tasks).pollingInterval(...).build()` | existing supported engine; start/stop via lifecycle with Flyway ready first |

The scheduler's JDBC helper avoids committing externally managed transactions, including the usual autoCommit=false case unless explicitly configured otherwise. T06 verifies the behavior under this project's proxy wiring. Exact DDL was fetched at [release commit ab9801c](https://github.com/kagkarlsson/db-scheduler/blob/ab9801c1f7f916d408e52a815a720a31622a1d8c/db-scheduler/src/test/resources/postgresql_tables.sql); it matches V2's columns and indexes.

## Transaction contract

- TX1 remains the proxied `StripeInboxIngestionService.ingest`: insert and enqueue, commit before HTTP acknowledgement. External calls never occur here.
- The worker entry must reject or suspend any caller transaction before the full processing orchestration. The current pair of REQUIRES_NEW templates alone is insufficient: an outer transaction resumes between the two templates. Prefer an explicit no-ambient-transaction contract on the worker and a properly proxied NOT_SUPPORTED orchestration for browser/service entry points, with tests for both paths.
- TX2 is a short claim transaction. Only a successful claim increments application attempt_count once and issues a generation. Define precisely which scheduler-owned recovery execution may replace a PROCESSING owner; do not treat any PROCESSING read as proof of expiry. If reclaims are permitted, every state write must be generation-conditional and TX3 must check status as well as generation under a row lock.
- Stripe retrieval follows TX2 commit with no active transaction or held connection/row lock. Bound HTTP timeouts deliberately after checking pinned RequestOptions behavior; do not assume SDK retry defaults.
- TX3 includes merchant validation, entitlement insert, monotonic order transition and inbox outcome on the same transaction manager/DataSource. Merchant SPI must join this transaction, not use REQUIRES_NEW or external side effects. Check affected-row counts; a failed conditional terminal update must roll back business writes.
- Failure persistence uses short independent transactions with the captured token. If recording a required outcome fails, propagate failure so the scheduler retains recoverability. Replace current catch/log/return permanent-error handling. Error storage must use bounded safe codes/messages rather than raw payloads or credentials.

## Payment contract

[Stripe's fulfillment guidance](https://docs.stripe.com/checkout/fulfillment) recommends one idempotent fulfillment function for repeated/concurrent Session triggers, current Session retrieval, payment checks and webhook support for delayed settlement. This project's contract should additionally validate the stored merchant order and Session completion state. Real test-mode observation is still required; fixtures are not live Stripe evidence.

| Trigger and retrieved state | Proposed outcome |
|---|---|
| completed, Session complete and paid | validate association/amount/currency/mode/customer, then grant once |
| completed, complete and no_payment_required | grant only if the merchant explicitly permits free orders and expected amount is zero |
| completed, unpaid | record processed/deferred event with explicit reason; no entitlement; later success event/reconciliation can fulfill |
| async success, complete and paid | same shared service and validations; no event-type-only grant |
| async success, unpaid/incomplete | no grant; classify inconsistent observation as recoverable under the agreed policy, rather than silently dropping it |
| async failure, unpaid | record failure observation without granting; do not regress an already fulfilled order |
| async failure but current state paid | current validated Session state wins for fulfillment eligibility; do not blindly mark a paid order failed |
| open/expired/unknown payment state | no entitlement; distinguish final ineligibility from retriable inconsistency |
| association/amount/currency/customer/mode mismatch | reject/quarantine visibly; no entitlement |

For compatibility with current statuses, deferred events can be IGNORED with a precise payment-pending reason while the merchant order stays pending. Decide/document this semantic before implementation; IGNORED must not mean unrecoverable business operation. API authentication/configuration errors are operational failures, not unsupported provider events.

## Milestones and concrete changes

### 3.1 — Real engine and bean activation

Refine `starter/.../scheduler/StripeInboxTaskDefinitions.java` and `config/StripeInboxAutoConfiguration.java`. Reuse `buildProcessEventTask`, permanent name and UUID instance mapping. Keep fail-safe staging and disabled default from Phase 2.1. Fail configuration when execution is requested without complete dependencies. Use distinct scheduler instance names per node and lifecycle ordering after migrations. Invalid UUIDs/missing inbox rows must have explicit diagnostic policy; completed/ignored/dead records are safe terminal no-ops.

Add `SchedulerExecutionIntegrationTest` and auto-config tests using real PostgreSQL and the actual Scheduler. Prove enqueue, handler invocation, successful removal, thrown failure retained/rescheduled, and shutdown. No custom polling loop. Gate: relevant tests plus full verification.

### 3.2 — Lifecycle, duplicate execution and crash contract

Refine `worker/CheckoutEventProcessingService.java`, repository interface and JDBC SQL. Make claim/reclaim rules explicit, check generation and status for all writes, remove unfenced best-effort retry updates and check affected counts. Preserve retry ownership in the engine; inbox attempts count claims, not both claim and callback. Keep preliminary generation mechanism only to the extent necessary for safe ownership; comparative fencing claims belong to Phase 5.

Add `CheckoutProcessingLifecycleIntegrationTest`: concurrent claim races, terminal replay, rollback, failure after TX2, recovery of PROCESSING by scheduler redelivery, and failure after TX3 before scheduler removal. Coordinate transactions/latches rather than relying on arbitrary sleeps. Do not activate a recoverable worker without a defined crash path.

### 3.3 — Authoritative retrieval

Refine `StripeCheckoutSessionGateway`, `StripeCheckoutSessionView` and exception classification. Extend projection with client_reference_id; validate returned Session ID and mode. Keep per-request RequestOptions; do not mutate static global credentials. Introduce a narrow injectable retrieval seam only if needed to test real adapter behavior without live secrets. Validate null HTTP status handling, timeouts, 429/5xx/network failures, 404 and recoverable credential repair. Do not terminally discard all 401/403 events.

Add gateway tests using controlled HTTP responses or a typed transport seam and transaction assertions. Add worker tests proving no DB transaction is active during network retrieval, including invocation with an ambient transaction. Live Stripe test-mode verification is an explicit separate step requiring configured credentials.

### 3.4 — Shared merchant fulfillment

Add `sample/.../service/CheckoutFulfillmentService.java` implementing/refining `CheckoutFulfillmentSpi`, plus repository order lookup/locking/conditional update methods. Extend `Order` mapping to V101's payment/customer fields. Validate known stored Session/order identity and reference/metadata, amount in minor units, currency, customer where expected and mode before grant. Any new schema fields use a forward migration; do not modify V100/V101 casually.

The same transactional domain operation accepts an authoritative Session for browser and reconciliation callers without a synthetic inbox UUID. Refine the current SPI signature if necessary to distinguish event bookkeeping from business identity. A generic “fulfill” method must not ambiguously mean “payment failed”.

Add `CheckoutFulfillmentIntegrationTest`: paid grants once; wrong order/customer/amount/currency/mode rejects; multiple event IDs and concurrent operations produce one entitlement; injected completion failure rolls back entitlement and order changes together. Existing repository uniqueness tests remain useful but insufficient.

### 3.5 — Delayed and reordered payments

Implement the payment table above in typed deterministic code, reducing duplicated event-specific fulfillment logic. Test unpaid completion, async success, async failure, free-order policy, incomplete Sessions, reordered failure after paid success, and invalid observations. Assert both entitlement count and final order/inbox state. Update payment-state documentation with fixture provenance, distinguishing modeled expectations from observed test-mode payloads.

### 3.6 — Browser convergence and restart acceptance

Add a merchant return endpoint only with an explicit ownership contract. Prefer an order access token bound server-side to the stored order, or existing authenticated ownership; a query Session ID is not authorization. Browser retrieves authoritative state outside transactions and invokes the same service; webhook operation remains sufficient if the browser never returns. Authentication details are an unresolved merchant integration choice, not grounds to introduce Spring Security or a new identity system speculatively.

Add `CheckoutReturnConvergenceIntegrationTest` for concurrent browser/webhook, unauthorized/mismatched Session input, and repeat return. Add restart integration tests using scheduler stop/start and the same PostgreSQL data, including committed fulfillment before task removal. Process termination testing can follow in Phase 5, but do not substitute a unit mock for the Phase 3 restart requirement.

## Retry boundary and alternatives

Current default retries are unbounded at five minutes. Phase 3 may prove transient recovery under a clearly labeled development policy, but worker activation for a release requires Phase 4's maximum attempts, backoff, durable terminal failure and redaction. Do not implement an accidental retry framework in a Phase 3 patch. Characterize callback counting and failure of terminal persistence before deciding whether to use MaxRetriesFailureHandler or an application-aware FailureHandler.

Alternatives: a stateless handler with monotonic business updates reduces ownership machinery but gives weaker attempt observability; optimistic conditional updates can replace generation checks when they protect the same writes; a row lock across Stripe retrieval violates the short-transaction requirement. Kafka plus an outbox is valid if independent consumers/scale justify it; direct PostgreSQL-plus-Kafka dual writes do not preserve TX1. An outbox is required for recoverable external effects beyond this database transaction. No technology migration is presently justified.

## Remaining uncertainty and exit evidence

Still to characterize: exact scheduler dead-execution timing and multi-node startup behavior, bounded retry off-by-one semantics, SDK timeout/internal retry settings, Stripe test-mode delayed-payment observations, merchant free-order and browser authorization policy, and supported version range. Source inspection alone does not settle deployment behavior.

After every milestone, record files/design changes, commands and passed/failed/skipped counts, risks, docs and recommended commit. Run relevant tests after each cohesive change and full Maven verification before calling Phase 3 complete. Update ARCHITECTURE, GUARANTEES, FAILURE-MODES, CLAIMS-TO-TESTS, related ADRs and the master guide alongside implementation. Suggested first worker commit: `feat(worker): verify db-scheduler execution and activation lifecycle` after Phase 2.1 is green. This plan adds no Phase 3 code.
