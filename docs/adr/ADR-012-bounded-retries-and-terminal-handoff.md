# ADR-012: Bounded reservations and terminal-before-removal handoff

Status: accepted design for Phase 4, 2026-11-15. Acceptance evidence is in [the final report](../SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md). All twelve decisions and alternatives are in [the design baseline](../PHASE-4-DESIGN-DECISIONS.md).

## Problem and requirement

Phase 3 had durable instructions and recoverable claims but no finite application retry limit. Provider failure, missing merchant readiness and interrupted reservations needed explicit accounting and terminal diagnostics. A scheduler callback must not delete the only execution instruction before the application records its terminal outcome.

## Library evidence and rejected shortcut

In the exact [db-scheduler 15.4.2 source artifact](https://repo.maven.apache.org/maven2/com/github/kagkarlsson/db-scheduler/15.4.2/db-scheduler-15.4.2-sources.jar), MaxRetriesFailureHandler compares prior consecutiveFailures+1 with maxRetries, calls executionOperations.stop(), then invokes its exhaustion callback. stop() removes the execution. A failing callback cannot restore that instruction automatically. The PostgreSQL native-wrapper test observes deletion from an independent query before a forced failing DEAD write; the inbox remains nonterminal and the task is gone. This is not a safe application terminal protocol.

Scheduler failures also include no-claim errors and dead-execution revival. They cannot serve as committed business reservation counts. Reconciliation is absent and is not accepted as a repair for removal-first instruction loss. Future known-order recovery would not reconstruct provider history automatically.

## Decision

Keep existing Scheduler/OneTimeTask execution and atomic TX1. Admission TX2 locks/reloads the row, handles terminal/exhausted/future-due state and increments one reservation and generation only when admitted. The SQL repeats budget and due guards. Default budget is eight total committed reservations; no refunds after crashes or uncertain commits.

Stripe retrieval remains outside transactions. TX3 locks/checks generation/status, joins merchant writes and commits the inbox outcome. Failure rolls back merchant writes before a separate locked failure transaction records RETRYING/due or DEAD/safe diagnostics. Permanent rejection now rolls back any merchant writes and records DEAD; NOT_READY gets the same finite retry budget. Expected payment pending remains IGNORED.

Failure and dead-execution hooks only apply supported versioned ExecutionOperations. Durable due time is reused, not resampled. Recovery with no plan persists a database-relative due without adding attempts. Exhausted recovery terminalizes and revokes generation before another retrieval. A failed or uncertain terminal commit retains work. A successful terminal decision precedes normal one-time removal; failed removal is safely replayed from terminal state.

Retry timing is capped exponential equal jitter. No new scheduler, generic retry framework, infrastructure dependency or remote side effect is introduced. A safe exception boundary strips arbitrary merchant/SQL/SDK messages and cause chains before handing control to the engine. Whitelisted SQLSTATE classification follows the [PostgreSQL error-code reference](https://www.postgresql.org/docs/16/errcodes-appendix.html); it does not parse localized messages.

## Trade-offs and operational consequences

Hard bounds count reserved-but-unused attempts and can revoke a falsely suspected worker's final opportunity. This is documented instead of adding an uncounted last retry. Business budget is per provider event, distinct from Session entitlement uniqueness. Cleanup/database failures and corrupt/orphan targets may be retained indefinitely; accepted business admissions remain bounded under a consistent deployment. No automatic replay or quarantine table was added.

V4 stores a latest-failure snapshot, next due, terminal time/reason and counter constraints. It does not fabricate historical diagnostics or erase old counts. The sample shares Flyway history with V100+ merchant migrations, requiring an explicit reviewed out-of-order policy for a V4 upgrade. A separate library-owned Flyway history is a valid future compatibility redesign if shared-history integration proves unacceptable; it was not silently introduced here.

## Verification and change conditions

Policy tests cover jitter, caps, configuration and safe classification. PostgreSQL tests cover upgrade, budget boundaries, rollback, real lock timeout, uncertain commit acknowledgement, concurrent/stale outcomes, native unsafe exhaustion, failed safe terminal persistence and failed reschedule. Child-JVM tests kill actual processes at controlled durable boundaries and recover using the same database. The final report distinguishes these from fixtures and unverified live Stripe/hosted CI.

Reconsider the policy for merchant-specific recovery objectives, separate retry cycles, audited manual replay or cross-event rate limits. Reconsider infrastructure only for a demonstrated independent requirement. Do not weaken terminal ordering or claim exactly-once external effects.
