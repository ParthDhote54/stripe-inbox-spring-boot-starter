# Failure modes

| Failure window | Current behavior | Evidence / limit |
|---|---|---|
| Invalid signature, malformed header, oversized body | reject before persistence | verifier/controller tests; SDK age check is not full replay prevention |
| Unsupported event or Connect account | persist IGNORED without scheduler task | classifier/ingestion tests |
| Failure during inbox/task acceptance | rollback both inserts; do not acknowledge successful acceptance | T06 and production Spring ingestion tests, including scheduler DB failure |
| Commit succeeds but acknowledgement is lost | redelivery conflicts with persisted identity; returns stored inbox UUID and no second task | commit + duplicate tests; no process-kill/HTTP-redelivery test |
| Unconfigured worker executes staging definition | throws, allowing engine failure handling; never successful no-op removal | static and production staging-bean safety tests |
| Explicit execution requested without dependencies | application startup fails | auto-configuration test |
| Worker dies after claim | PROCESSING remains durable; scheduler dead-execution revival redelivers, new claim advances generation | persistent dead-worker state and real scheduler recovery test |
| Stripe network/429/5xx/auth failure | persist safe classified RETRYING and durable due, or DEAD at budget; schedule through supported hook | gateway, budget and actual engine failure tests |
| Stripe resource returns 404 | persist DEAD resource diagnostic for investigation, then complete task | adapter classification and child-process DEAD-commit/cleanup recovery |
| Fulfillment or inbox outcome update fails | TX3 rolls back all business writes; retry bookkeeping is separate and token-checked | failed completion integration test |
| Process dies after TX3 commit before task removal | scheduler replay observes terminal inbox, removes task without a second grant | reinserted task across scheduler restart test |
| Stale worker returns after a newer JVM takes over | generation/state checks reject stale application outcomes and the scheduler version rejects stale task mutations | Phase 5 stale success and stale failure tests |
| Delayed dead callback runs after a newer claim | captured task version and picked state must match before the callback creates a recovery due time | Phase 5 competing detector regression |
| Paused worker holds an inbox row lock | conflicting recovery waits or times out until PostgreSQL releases the transaction lock | Phase 5 open-transaction test, including commit and forced rollback |
| Different event IDs/browser return race on same Session | order row lock serializes merchant validation; entitlement UNIQUE remains authority | multiple-event and concurrent browser/webhook tests |
| Unpaid completion or async failure | no entitlement; pending order is retained; fulfilled order never regresses | payment-state and delayed failure tests |
| Browser submits another Session ID or invalid token | invalid capability rejected; Session query input is not trusted; retrieve stored order's ID | browser HTTP and convergence tests |
| Database unavailable during error recording | propagate failure; committed PROCESSING can later be reclaimed | no generic catch-and-ignore; outage/process tests remain future work |
| Repeated poison accepted work | at most configured reservations, then durable DEAD before cleanup | bounded poison and actual-engine tests |
| Exhausted final reservation interrupted | recovery commits DEAD, advances generation, no extra retrieval | actual process termination/restart case |
| Failure persisting DEAD or lost commit acknowledgement | retain task; reload durable state; do not refund count or assume rollback | SQL failure injection and post-commit acknowledgement injection |
| Reschedule/completion interrupted | reuse persisted due or terminal state through engine recovery | database trigger failure and process-kill tests |
| Invalid UUID or missing inbox | retain task with fingerprint diagnostic and capped delay; no fabricated DEAD | malformed/orphan integration test; exceptional retention can be indefinite |

The sample records unpaid async failure as a non-fulfilling event outcome; it does not send customer notifications or maintain a separate final failure state for the order. Current authoritative paid state can fulfill even if a delayed failure event triggered retrieval. Reconciliation for missed later events remains Phase 6.

No claim is made that Stripe redelivery recovers arbitrary database loss. Operators remain responsible for durable PostgreSQL configuration, backups, application/SDK credentials and monitoring retained failures. External side effects require their own protocol. See [ADR-011](adr/ADR-011-checkout-worker-transactions-and-merchant-contract.md).

Phase 4 details and safe investigation SQL are in [operations](PHASE-4-OPERATIONS.md) and [ADR-012](adr/ADR-012-bounded-retries-and-terminal-handoff.md). The native maximum-retry callback is deliberately not used because its removal-first order can strand a nonterminal inbox. Reconciliation is not implemented and cannot be assumed to repair that loss. Future known-order reconciliation could recover business fulfillment, but would not automatically reconstruct provider-event processing history.
