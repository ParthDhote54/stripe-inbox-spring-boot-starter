# SOL — FINAL PHASE 4 ENGINEERING DECISION

2026-11-15, Asia/Calcutta. Final local acceptance assessment. [Approved design and alternatives](PHASE-4-DESIGN-DECISIONS.md), [ADR-012](adr/ADR-012-bounded-retries-and-terminal-handoff.md), [operations/upgrade](PHASE-4-OPERATIONS.md), [test mapping](CLAIMS-TO-TESTS.md).

## 1. Executive Decision

- Final readiness decision: **PHASE READY WITH CONDITIONS**. The conditions were concrete implementation/failure-evidence gates within Phase 4, not a new user permission requirement. They have been satisfied to the scope stated here.
- Implementation proceeded. All twelve reserved decisions were resolved before implementation and are summarized below.
- Phase 4 acceptance: **COMPLETE WITH DOCUMENTED LIMITATIONS**.
- Phase 5 technical readiness: **READY WITH CONDITIONS**. **Phase 5 is not authorized or implemented in this assignment.**

The implemented protocol bounds accepted-inbox processing by committed reservations, durably records retry eligibility and terminal failures, and never relies on a removal-first scheduler exhaustion callback. Local verification includes real PostgreSQL, real scheduler engines, concurrent workers, injected database failures and four actual child-JVM termination/restart cases. It does not establish broad production deployment readiness.

## 2. Repository State

| Component | Actual baseline |
|---|---|
| Java / Maven used locally | Temurin 21.0.11 / Maven 3.9.9 |
| Spring Boot / Framework | 3.3.5 / 6.1.14 |
| Stripe Java / db-scheduler | 26.1.0 / 15.4.2 |
| PostgreSQL / JDBC | PostgreSQL 16.14 in Testcontainers; JDBC 42.7.4 |
| Flyway / Testcontainers | 10.10.0 / 1.19.8 |
| Modules | starter jar; sample-checkout-app jar depending on starter |
| Git | unborn `master`, no commit SHA, no remote, project files untracked |

The complete preimplementation review, all twelve final recommendations, Phase 3 report, ADR-011, production worker, repository SQL, state machine, configuration, SDK adapter, shared fulfillment, migrations and existing tests were inspected. Exact library source entries inspected include FailureHandler, ExecutionOperations, OneTimeTask, ExecutePicked, DeadExecutionHandler and Scheduler.

The original 80-pass report was historical evidence. The first fresh baseline attempt in this assignment failed because Docker was stopped. Docker Desktop was started in the background, daemon availability was confirmed, and subsequent PostgreSQL tests ran. That initial environment failure is not reported as a passing baseline.

No dependency version, historical migration, Git metadata, unrelated controller, merchant entitlement schema or external service was changed. `mvn dependency:tree` after acceptance confirms the same dependency baseline. Old provider identities and attempts remain intact.

**Working-tree review:** `git status`, `git diff --stat` and `git diff --check` were inspected. Since every initial project file is untracked and there are no commits, Git has no tracked before/after patch; an empty Git diff is not evidence of no changes. A 95-file pre-change SHA-256 inventory was retained, compared with final file hashes, and affected source contents were read directly. The attempted source snapshot in temporary runtime storage became unavailable across execution calls; it is not presented as a complete automated patch baseline. The resulting inventory is generated under `target/phase4-change-inventory.json`, with original hashes in `target/phase4-baseline-hashes.json`. Creating an initial commit/reviewable Git baseline remains a repository maintenance task; no commit was created here.

## 3. Twelve Reserved Decisions

The detailed alternative comparisons, failure consequences, compatibility, rejected options and implementation/testing consequences for every decision are in PHASE-4-DESIGN-DECISIONS. These are final selections, not an unresolved menu.

| Decision | Final Decision | Reason | Evidence | Status |
|---|---|---|---|---|
| D1 Retry authority | Inbox owns reservation budget/outcomes; supported engine hooks own execution timing | scheduler counters include infrastructure and revival; dual independent removal ceilings are unsafe | claim SQL, pinned source, engine tests | APPROVED |
| D2 Attempt definition | Default eight total committed reservations, initial/crashes included; only claim increments | no exact count of unacknowledged external execution is possible; no refunds on uncertain commit | limits/commit-uncertainty/concurrency tests | APPROVED |
| D3 Final interrupted reservation | Exhausted recovery commits DEAD, revokes generation and makes no new retrieval | explicit hard bound; an extra hidden recovery would violate it | actual killed final-reservation JVM and recovery assertions | APPROVED |
| D4 Terminal/ignored | Permanent accepted-work validation/404 and exhaustion DEAD; expected unsupported/pending IGNORED | operational failure must remain distinguishable from intentionally ignored work | validation tests, SDK cases, DEAD process test | APPROVED |
| D5 Merchant readiness | NOT_READY retries under the same budget; permanent REJECTED terminal | missing order can become ready; all rejections are not transient | missing-order recovery test; shared service | APPROVED |
| D6 Classification | Allowlisted category/code/stage, CONFIGURATION distinct; safe scheduler signals | preserves useful diagnostics without raw messages/causes or generic framework | provider status tests, SQLSTATE/lock tests, captured logs | APPROVED WITH CONDITIONS — scoped redaction checks passed; third-party logging boundary documented |
| D7 Backoff | 30s initial, factor 2, 30m cap, equal jitter; persisted DB-relative due; recovery reuses due | spreads retries and closes record/reschedule crash window | pure policy tests; real early-delivery/revival test | APPROVED |
| D8 Terminal ordering | Guarded application terminal commit precedes normal removal; cleanup retries preserve work | stock callback removes first and can lose the instruction | native unsafe-wrapper proof; failed safe DEAD write; four process cases | APPROVED WITH CONDITIONS — terminal/recovery tests passed |
| D9 Diagnostics/schema | Latest safe failure snapshot, next/dead time and separate dead reason; no raw history or request-ID store | minimal useful operational evidence; preserve previous diagnostic during claim | V4 migration, row assertions, operations SQL; explicit sample out-of-order upgrade test | APPROVED |
| D10 Malformed/orphans | Retain both with fingerprint diagnostics and capped delay; no fabricated DEAD/quarantine table | no silent task deletion or new durable admin lifecycle | actual malformed/orphan engine test | APPROVED WITH CONDITIONS — exceptional indefinite retention documented/tested |
| D11 Replay/rollout | No replay API/count reset; consistent upgraded workers; existing budget applies next admission | replay requires audited authorization and atomic enqueue, beyond this scope | high-count/redelivery tests; guarded generic status update; runbook | APPROVED |
| D12 Acceptance evidence | PostgreSQL/engine/fault/concurrency/OS process evidence plus full clean verification | passing count alone cannot prove recovery | evidence table below and traceability | APPROVED WITH CONDITIONS — local gates met; external release validation remains explicit |

## 4. Critical Architecture Findings

### Scheduler exhaustion and transaction boundaries

In 15.4.2, MaxRetriesFailureHandler computes prior consecutiveFailures+1, calls stop/remove when the maximum is exceeded, then invokes the exhaustion callback. Removal and callback are not automatically inside an application transaction. The PostgreSQL reproduction observes the task absent before the callback attempts a DEAD update; a forced constraint failure leaves the inbox PENDING and the task absent. A thrown callback cannot rely on normal dead revival because its instruction is already removed. This wrapper is not used by the production Phase 4 task.

TX1 still commits inbox plus enqueue together using the transaction-aware enqueue client. The execution Scheduler retains the application DataSource and supported engine lifecycle. TX2 locks/reloads application state and checks terminal status, maximum and database-time due before a guarded claim. Only that committed claim increments attempts/generation. The maximum applies per inbox event.

Stripe retrieval runs outside database transactions. TX3 locks/checks generation and PROCESSING, invokes the merchant operation on the same transaction manager, and commits entitlement/order/inbox completion together. Rejected validation throws inside TX3 so any business writes roll back. A separate outcome transaction records RETRYING/due or DEAD/diagnostics. Terminal writes advance generation; callbacks never infer authority from a larger scheduler failure count.

### Terminal failure and recovery windows

- A failed ordinary reservation below the budget commits its safe failure and due once. The hook reschedules that due through captured, versioned ExecutionOperations. An early execution defers without another reservation.
- A permanent accepted-work failure or exhausted last failure commits DEAD before normal task return/removal. A failed or uncertain outcome commit throws a sanitized signal and retains recoverable work. Failure to write the terminal record does not permit one more business reservation beyond an exhausted count.
- A lost TX3 commit acknowledgement triggers a terminal re-read, preserving committed success instead of overwriting it as failure. Tests inject an exception after a real commit; this is not a claim of a real network disconnection experiment.
- If the process dies after a terminal commit but before removal, revival reads the terminal row and removes the instruction without retrieval/count/grant. Four child-JVM cases cover selected boundaries, including an exhausted reservation with no extra restarted retrieval.
- Dead-worker revival can occur while the former worker is alive. Existing generation protection is maintained and extended to bounded outcomes; stale failures cannot terminalize or reschedule application state for a newer generation. Phase 5 comparative fencing work has not been added.
- Malformed and orphan targets are retained rather than deleted. They have no valid accepted-inbox reservation budget and are an explicit exception to finite scheduler-invocation counts.

### Schema and upgrade consequence

V4 adds failure_category/code/stage, last_failure_at, next_attempt_at, dead_at, dead_reason, nonnegative counters and an index for DEAD inspection. Existing V1–V3 and V100–V102 files remain unchanged. Historical DEAD timestamps are not invented.

The sample shares Flyway history with merchant migrations reaching V102. Default ordering correctly refuses a newly introduced V4. The sample now explicitly enables out-of-order processing, and an upgrade test proves controlled V102-to-new-release migration preserving a merchant row. The library does not silently change every consumer's Flyway settings. Adoption must review all pending lower migrations and stop mixed old/unbounded workers first.

### Reconciliation responsibility

No reconciliation job was implemented or relied on. The native removal-first failure would not be repaired automatically by this library. Future known-order reconciliation could validate current Stripe state and converge business fulfillment, but would not necessarily reconstruct the missing provider-event lifecycle. Manual replay is also absent; redelivery deduplicates and does not reopen DEAD.

## 5. Implementation Summary

Paths are repository-relative. Grouped rows enumerate actual source/test files; no production fault-injection flags were added.

| Component | Change | Reason | Verification |
|---|---|---|---|
| `starter/src/main/java/com/stripe/inbox/worker/CheckoutRetryPolicy.java` | new validated budget and deterministic-testable equal-jitter calculator | bounded admission/timing without another scheduler | CheckoutRetryPolicyTest |
| `worker/FailureCode.java`, `FailureStage.java`, `ProcessingFailure.java` under the same prefix | typed safe diagnostics and sanitized exception boundary | distinguish errors without raw payment/SQL text | unit, SDK, lock and captured-output tests |
| `worker/CheckoutEventProcessingService.java` | locked budget/due admission, guarded failure/terminal transaction, uncertain-success re-read | bounded recoverable execution and no terminal-before-record loss | Phase4RetryIntegrationTest and existing processing tests |
| `worker/StripeCheckoutSessionGateway.java`, `TransientStripeException.java`, `PermanentStripeException.java` | safe provider classifications and cause-free compatibility wrappers | auth/rate/network/server distinctions without exposing provider bodies | ten gateway cases |
| `worker/CheckoutFulfillmentSpi.java` | NOT_READY; documented DEAD rejection semantics | temporary readiness differs from permanent mismatch | absent-order and mismatch tests |
| `starter/src/main/java/com/stripe/inbox/domain/InboxProcessingState.java`, `InboxStatus.java` | payload-free processing projection; explicit exhausted legacy admission transition | current state/diagnostics and state-machine consistency | schema, state and concurrency tests |
| `starter/src/main/java/com/stripe/inbox/repository/StripeInboxRepository.java`, `JdbcStripeInboxRepository.java` | guarded claim/outcome/recovery methods and safe diagnostic persistence; prohibit generic DEAD/replay mutation | atomic counters and terminal invariants | real PostgreSQL migration, lock, commit and budget tests |
| `starter/src/main/java/com/stripe/inbox/scheduler/StripeInboxFailureHandler.java`, `StripeInboxTaskDefinitions.java` | supported failure/dead hooks, reuse due, retain corrupt targets, canonical UUID check | safe lifecycle handoff with captured scheduler version | real engine, callback fault and invalid-target tests |
| `starter/src/main/java/com/stripe/inbox/config/StripeInboxProperties.java`, `StripeInboxAutoConfiguration.java` | retry properties/policy/handler beans; wire approved task | activate approved behavior through production wiring | startup and production engine tests |
| `starter/src/main/resources/db/migration/V4__add_bounded_processing_outcomes.sql` | additive diagnostic/due/dead columns and constraints/index | durable latest outcome and operational lookup | fresh, V3 upgrade and V102 merchant upgrade |
| `sample-checkout-app/src/main/java/com/stripe/sample/service/CheckoutFulfillmentService.java` | missing order returns NOT_READY | bounded readiness convergence | real merchant retry-to-success test |
| `sample-checkout-app/src/main/resources/application.yml` | explicit reviewed Flyway out-of-order policy | compatible shared-history V4 upgrade | Phase4UpgradeIntegrationTest |
| starter tests: `worker/CheckoutRetryPolicyTest.java`, `worker/StripeCheckoutSessionGatewayTest.java`, `repository/BoundedRetryMigrationIntegrationTest.java`, `config/StripeInboxAutoConfigurationTest.java`, `domain/InboxStatusTest.java` | new/extended policy, classification, upgrade/startup/state assertions | validate exact changed contracts | all included in clean verification |
| sample tests: `Phase4RetryIntegrationTest.java`, `Phase4UpgradeIntegrationTest.java`, `Phase4ProcessTerminationIntegrationTest.java`, `testutil/Phase4ProcessWorker.java` | DB fault, native behavior, parallel budget and real child-process tests | prove failure windows, not just method invocation | 14 retry cases, one merchant upgrade, four killed-process cases |
| sample tests: `CheckoutProcessingIntegrationTest.java`, `SchedulerActivationIntegrationTest.java` | intentionally adapt expected mismatch/orphan behavior; production registration uses a real terminal target | approved semantic changes, no assertion suppression | all 23 processing cases and activation test pass |
| README; ARCHITECTURE, GUARANTEES, FAILURE-MODES, CLAIMS-TO-TESTS, WHEN-NOT-TO-USE; design, operations, ADR-011 amendment/ADR-012 and Phase 4 interview guide | describe actual implemented scope/limits and upgrade requirements | avoid stale unbounded/ignored-validation claims | links and source/test mapping checked |

No POM/dependency changes, broad formatting pass, new service infrastructure, replay API, purge job, reconciliation or Phase 5 comparison matrix was implemented.

## 6. Test and Verification Evidence

Final command: `mvn clean verify --batch-mode`, **BUILD SUCCESS**, 2026-11-15 **13:30:23 +05:30**. Root raw evidence: `phase4-acceptance-verification.log`. Machine-generated results: both modules' `target/surefire-reports/TEST-*.xml`.

| Verification | Result | Evidence | Limitation |
|---|---|---|---|
| Full clean reactor | **111 executed; 111 passed; 0 failures; 0 errors; 0 skipped** | final Maven log and XML reports | local Windows/Java 21/Docker environment |
| Starter module | 57 passing tests across 13 classes | starter reports | includes isolated tests as well as PostgreSQL |
| Sample module | 54 passing tests across nine classes | sample reports | gateway fixtures, not live Stripe |
| PostgreSQL schema | fresh V4, old starter V3 and old merchant V102 upgrade pass | BoundedRetryMigrationIntegrationTest, Phase4UpgradeIntegrationTest | shared-history out-of-order policy must be adopted deliberately |
| Native scheduler exhaustion | actual deletion-before-failing-callback reproduced | pinnedMaxWrapperRemovesBeforeItsFailingExhaustionCallback | deliberate unsafe fixture, not production registration |
| Safe DEAD persistence failure | retained task, no excess business work; recovery finalizes after DB restriction removed | failureToPersistDeadRetainsInstructionAndNeverAdmitsExtraBusinessWork | controlled DB constraint fault |
| Reschedule callback failure | actual trigger ran and raised; picked instruction/due survive, dead recovery reschedules same due | failedRescheduleLeavesPickedTaskAndDurableDueForRecovery; sequence advancement survives rollback | controlled DB trigger, not general DB outage |
| Database failures | real PostgreSQL lock timeout before claim and during merchant fulfillment, safe classification and recovery | two lock-timeout integration tests | deadlock/serialization SQLSTATE mapping is not a separately reproduced full deadlock experiment |
| Commit acknowledgement uncertainty | real committed claim retained; committed fulfillment not overwritten | two after-commit exception-injection tests | not a cut network connection |
| Concurrency | six worker calls, three-reservation budget; stale outcomes cannot replace terminal state; entitlement uniqueness preserved | concurrentReservationsNeverExceedBudgetAndStaleFailuresCannotOverwriteDead; existing browser/stale tests | one parent JVM with real concurrent DB transactions; not a two-live-JVM suspension/resumption comparison |
| Actual OS process termination | **four child JVMs forcibly terminated and restarted using same PostgreSQL**: retrieval, COMPLETED-before-removal, DEAD-before-removal, final interrupted reservation | Phase4ProcessTerminationIntegrationTest; child exit/nonalive assertions and durable state checks | test-only gateway/barriers; not live Stripe, power failure or SIGSTOP/SIGCONT |
| Diagnostic privacy | canonical persisted code and cause/suppressed-free signals; representative secrets absent from application/scheduler logs | policy, poison, terminal-write and malformed-target captured-output cases | not a universal guarantee for driver/debug logs or maliciously corrupted scheduler metadata |
| Production acceptance regressions | actual proxied TX1 commit/rollback and real engine registration remain passing | T06, ProductionIngestionAtomicityTest, SchedulerActivationIntegrationTest | production deployment topology still needs validation |
| Dependencies | tree command passed after final verification; versions unchanged | `phase4-dependency-verification.log`, module `target/phase4-acceptance-dependency-tree.txt` | no vulnerability/support-range assessment or upgrade performed |

Development failures were investigated rather than hidden: the initial Docker outage; one lock-timeout translated as uncategorized SQL (fixed through a tested SQLSTATE allowlist); a test using MIN over nullable failure counters that could complete before both tasks ran (replaced by explicit processed-row count); and the old registration fixture's orphan-removal assumption (changed to a real terminal target under approved D10). A first successful 111-test run was followed by stronger actual-reschedule-failure instrumentation and another full clean pass. Current reports above are the acceptance run, not stale results.

Warnings inspected: existing scheduler deprecated instance API calls, Java annotation-processing notice, Mockito dynamic-agent/CDS warnings, explicit Flyway out-of-order warnings, expected negative-startup configuration warnings and deliberate failure logs. No warning was treated as evidence of passing a skipped test. No unexplained skip remains.

## 7. Outstanding Risks

| Severity | Remaining risk / consequence | Phase acceptance impact |
|---|---|---|
| High | Hosted Linux CI and live Stripe test-mode E2E have not run in this assignment; real provider/account/API-version behavior remains an external release gate | documented release limitation; does not invalidate local Phase 4 DB protocol evidence |
| High | Shared Flyway history requires explicit reviewed out-of-order adoption and consistent worker rollout; a blind mixed-version upgrade can violate the admission contract | upgrade procedure/test mitigate it; blocks blind production adoption, not scoped acceptance |
| Medium | Permanent DB outage can retain picked/tasks indefinitely; malformed/orphan work also requires investigation, not automatic deletion | intentional safety trade-off, explicit exception to finite scheduler invocation counts |
| Medium | Strict reservation budgets can abandon an unused final reservation after false worker suspicion; repair/replay is not implemented | approved hard-bound cost; no hidden extra attempt or fabricated payment failure |
| Medium | No supported replay endpoint, automated reconciliation or complete production alerting; DEAD is visible through safe SQL and retained-target logs | explicit non-goals; operational adoption must provide investigation/monitoring |
| Medium | Network partitions, storage/power failure, every commit ambiguity and two-live-process suspension/resumption have not been demonstrated | no broader crash/fencing claims; inherited Phase 5/release validation work |
| Medium | Application failure signals are sanitized, but infrastructure/debug logging and old payload/free-text retention need deployment controls | representative scoped tests pass; no blanket logging/retention claim |
| Low | No commit baseline/remote; temporary before-image snapshot unavailable, although hashes/current source were reviewed | limits automated patch/provenance review; establish Git history before external release |
| Low | Fixed merchant sample requires customer association and one entitlement product; browser capability expiry, subscriptions/refunds and external effects remain outside scope | existing documented domain limits; no exactly-once external-effects claim |
| Low | Pinned dependency maintenance/security support and broader compatibility range remain unevaluated; no gratuitous upgrade was made | release maintenance work, not evidence that current local tests cover other versions |

No known Critical architecture defect remains in the scoped terminal/budget protocol. These limitations are not silently converted into completed features.

## 8. Phase 4 Acceptance

**COMPLETE WITH DOCUMENTED LIMITATIONS**

All twelve decisions are resolved; the approved budget, classifications, backoff, durable failure state, guarded DEAD transition, safe scheduler integration, minimal investigation documentation and failure evidence are implemented. The native callback flaw is independently reproduced and avoided. Existing acceptance/fulfillment regressions pass under the intentional new validation/orphan contract. Fresh/upgrade migrations work. Full clean verification has no failures, errors or skips. Source contents, configuration, original hashes and actual Git state were reviewed, with the lack of a tracked diff disclosed rather than hidden.

The acceptance is for Phase 4's local implementation and evidence. It is not a production endorsement of the entire starter or a claim that all external validations/recovery products exist.

## 9. Phase 5 Readiness

**READY WITH CONDITIONS**

The next phase can inherit a finite reservation protocol, safe terminal handoff, stored retry eligibility and tested existing generation checks. Before Phase 5 implementation is authorized, define exactly which mutable writes need fencing, compare row locks/optimistic/monotonic alternatives, and specify coordinated two-live-process suspension/resumption experiments and liveness expectations. Preserve the Phase 4 count/due/terminal invariants and separate provider identity from Session business identity.

No Phase 5 implementation, benchmark or fencing superiority claim was started here. Technical readiness is a recommendation; this assignment does not grant automatic phase advancement.

## 10. Final Recommendation

The scoped retry/terminal protocol meets the Phase 4 engineering criteria and is supported by meaningful database, concurrency and process evidence. I would not yet endorse unrestricted production deployment of the whole project. Release still needs real Stripe account verification, hosted CI, reviewed migration/backlog rollout, independent review, durable PostgreSQL/backup configuration and operational monitoring/repair ownership. The lack of those external results should neither be concealed nor used to discard the verified local protocol.

Review and establish the untracked repository baseline next. Suggested cohesive commit subjects once the owner chooses to commit: `feat(worker): bound reservations and persist terminal outcomes`; `test(recovery): prove scheduler failure and process restart boundaries`; `docs(retries): define upgrade and failure investigation contract`. No commit or external publication was made.
