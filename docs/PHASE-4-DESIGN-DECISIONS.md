# Phase 4 approved design and implementation gate

2026-11-15. This supersedes the recommendations, not the historical evidence, in PHASE-4-PREIMPLEMENTATION-ENGINEERING-REVIEW. Readiness: **PHASE READY WITH CONDITIONS**. Implementation is authorized; acceptance requires the tests below and full clean verification. Phase 5 implementation is not authorized.

The repository remains Java 21 / Boot 3.3.5 / PostgreSQL 16 / Stripe 26.1.0 / db-scheduler 15.4.2. No dependency upgrade, new infrastructure, reconciliation job or replay API is in scope. The unborn master branch has no commit baseline. Pre-change SHA-256 hashes were retained for change inventory; the attempted temporary source snapshot did not survive the execution runtime boundary, so it is not claimed as an available automated patch baseline. Git status/diff, hash deltas and affected source contents were reviewed explicitly.

## Final decisions

### D1 — Retry authority: APPROVED

Problem: scheduler failures and inbox attempts have different histories. Scheduler-only bounds are simpler but include no-claim failures and revival; dual limits can remove a task before application terminal state. Custom polling duplicates existing infrastructure. Choose inbox authority for reservations/outcomes and supported scheduler hooks for timing. It fits existing TX1 and task identities. Cost: two-commit recovery must be explicit. Reject the stock maximum wrapper as the business authority. Verify actual library ordering, independent counters and durable outcomes with PostgreSQL.

### D2 — Reservation definition and maximum: APPROVED

Choose eight total committed claims by default, including the initial reservation, configurable from 1 to 1000. Counting HTTP starts or reported failures cannot count crashes reliably; refunding uncertain commits invents history. Admission locks current state, checks budget and due time and conditionally increments once. A rolled-back claim consumes nothing; committed but unused reservations remain consumed. No callback increments application attempts. Preserve existing counts across upgrades. Test limits 1/N, rollback, uncertain commit acknowledgement and concurrent admission. Budget is per inbox event, not Session/browser/reconciliation.

### D3 — Last interrupted reservation: APPROVED

An exhausted recovery commits DEAD with RECOVERY_LIMIT, invalidates the prior generation and performs no further Stripe retrieval. An extra uncounted recovery would violate the maximum; a separate crash budget adds unnecessary semantics. A falsely suspected live worker may lose its final opportunity, but cannot commit protected writes after supersession. This is the explicit cost of the hard reservation bound. Test actual process termination and a paused stale attempt at the budget boundary. No lease redesign or comparative Phase 5 work is included.

### D4 — Terminal versus ignored: APPROVED

Choose DEAD for accepted-work Session/mode/merchant mismatch, missing Stripe resource and exhausted failures. Keep unsupported ingress and valid payment-pending observations IGNORED. Keeping every rejection ignored hides operational failure; retrying every mismatch wastes reservations. A 404 can reflect wrong account/mode, so DEAD is an investigation state, not a declaration that payment failed. Existing ignored rows are not rewritten. Tests asserting old ignored validation outcomes must intentionally change, with the reason documented. Entitlement/order rollback and monotonic state remain required.

### D5 — Merchant readiness: APPROVED

Add NOT_READY to the typed fulfillment outcome for temporary merchant readiness. In the sample, an absent order returns this outcome; permanent validation remains REJECTED. Retrying all rejection is unsafe and treating all missing orders as permanent loses legitimate early events. The extension preserves the existing SPI shape and browser/shared service convergence. The worker applies the same finite budget to NOT_READY. Test order arrival followed by success and permanent rejection without grant.

### D6 — Classification: APPROVED WITH CONDITIONS

Use small allowlisted failure-code/category/stage values, adding CONFIGURATION for credential failures. Gateway preserves safe network/rate-limit/server/auth distinctions, not provider text, request bodies or cause chains. Transient Spring database failures are classified by type, not message. Unknown runtime failures retry within the same finite budget; stale ownership is control flow and cannot mutate a newer row. A broader generic hierarchy is rejected. Condition: hostile messages/cause chains must be absent from application persistence and scheduler-boundary logs in tests; third-party infrastructure logging is a documented deployment boundary.

### D7 — Timing: APPROVED

Choose initial 30s, multiplier 2, maximum 30m and equal jitter, configurable with validated bounds. Native fixed timing is synchronized; native exponential lacks the required cap/jitter and uses the wrong authority. Persist due time relative to database time once per failed reservation and compare eligibility using database time. Dead revival reuses due time or persists a recovery due time without incrementing attempts. Hooks call only supported ExecutionOperations. Early delivery is deferred, never acknowledged as complete. Test deterministic policy bounds, saturation, early delivery and replay of the same timestamp.

### D8 — Terminal persistence before removal: APPROVED WITH CONDITIONS

Commit a locked, generation-conditional application outcome first; return success only after a terminal commit or terminal re-read. A failure signal lets the scheduler reschedule; removal failure leaves a harmless terminal task for revival. Never use MaxRetriesFailureHandler to write DEAD: source calls stop/remove before its exhaustion callback. Broad scheduler transaction coupling is unnecessary and unproven. Condition: reproduce removal-first loss and terminal commit/cleanup failure against PostgreSQL, including rollback and commit-response uncertainty. Scheduler persistence unavailable means cleanup may retry indefinitely; business admission remains bounded.

### D9 — Diagnostics: APPROVED

Add a latest-failure snapshot (category, code, stage, time), next due, dead time and dead reason. Keep canonical last_error for compatibility; no arbitrary strings or full attempt ledger. A separate dead reason distinguishes exhausted retryable errors from permanent validation without erasing the actual last failure. No provider request-ID storage is justified. Preserve diagnostics through claims. Use read-only bounded investigation SQL, no dashboard/public admin API. Test migration/round-trip, safe values, retained diagnostic history and error recording failure.

### D10 — Corrupt/orphan tasks: APPROVED WITH CONDITIONS

Retain both malformed UUID and missing-inbox tasks with safe fingerprint diagnostics and capped retry delays. Do not silently delete an orphan or fabricate an inbox DEAD record. Quarantine would add a separate durable lifecycle without a current accepted-event requirement; reject it for this phase. Condition: explicitly distinguish bounded accepted-inbox processing from potentially indefinite infrastructure/corrupt-task retention, with tests for both. Operators must repair these exceptional tasks; no automatic replay/repair loop is added.

### D11 — Replay and rollout: APPROVED

Do not implement replay or reset counts. Stop/drain older unbounded workers before running the bounded protocol; existing counts apply on next admission and high-count rows can become DEAD. Snapshot-per-row policies and automatic grandfathering add complexity without an evidenced requirement. A future replay needs authorization, audited retry-cycle semantics and atomic re-enqueue; generic DEAD-to-PENDING mutation is not an approved API. Document that provider redelivery deduplicates and does not reactivate DEAD. Test legacy migration and preexisting exhausted rows.

### D12 — Acceptance evidence: APPROVED WITH CONDITIONS

Required: policy/classification unit tests, real PostgreSQL admission/outcome/cleanup/ordering tests, actual scheduler failure/revival, bounded concurrency, sanitized diagnostics/log tests, migration upgrade, child-JVM process termination/restart, and full mvn clean verify. OS termination is distinguished from modeled dead-state tests. Hosted Linux CI and live Stripe tests require unavailable external validation and remain explicit release limitations; they do not justify pretending they ran. No phase acceptance based on count alone. Phase 5 may be recommended after an independent acceptance report, but not implemented in this assignment.

## Transaction and recovery contract

Implementation clarification for D9: starter V4 may follow merchant V102 in the existing shared migration history. The sample explicitly sets Flyway out-of-order=true; consuming applications must review pending migrations and opt in deliberately. The library does not silently change Flyway policy. Tests cover starter V3 upgrade and previous sample V102 upgrade with preserved rows.

TX1 remains inbox plus enqueue. TX2 reloads/locks current inbox state; terminal returns, exhausted state is terminalized with generation revocation, future due defers without count, otherwise one reservation is committed. Retrieval runs outside transactions. TX3 locks/checks generation and PROCESSING and commits merchant writes plus inbox completion together. Exceptions roll back TX3 before a separate failure-outcome transaction records RETRYING or DEAD. Failed/uncertain outcome persistence retains the task; later reads resolve the durable result. Outcome commits and scheduler lifecycle commits remain separate. Reconciliation is absent and is not relied on to repair lost scheduler instructions.

## Incremental implementation plan

| Milestone | Components / behavior | Failure tests and acceptance |
|---|---|---|
| 4.1 Policy and schema | failure codes, validated retry properties, pure delay policy, forward V4, processing-state projection | deterministic delay/validation; fresh + upgrade migration and existing tests |
| 4.2 Bounded worker | locked budget/due admission, safe classified failure outcome, DEAD/recovery generation revocation; NOT_READY | limits, merchant readiness, retry success, rollback, stale failure and maximum concurrent reservations |
| 4.3 Engine adapter | onFailure/onDeadExecution reschedule persisted due; durable terminal removal; retain invalid targets | actual engine, terminal-write failure, completion/reschedule failure, library removal-first reproduction |
| 4.4 Recovery evidence | child JVM at controlled durable boundaries; no production fault switches | process kill during retrieval and after terminal commit, restart with same PostgreSQL; commit ambiguity and DB failure injections |
| 4.5 Acceptance/docs | traceability, guarantees, runbook, actual snapshot diff and final report | full clean verify, dependency comparison, no unexplained skips; classify limitations and Phase 5 readiness explicitly |

No current phase is complete at this design freeze. Conditions are implementation acceptance gates, not requests for another user approval.
