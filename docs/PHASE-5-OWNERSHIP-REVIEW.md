# Phase 5 ownership and recovery

**Verdict on November 26, 2026: complete for local acceptance.** The delayed callback race reproduced against the original handler. The recovery transaction now checks the captured scheduler version before it can create a due time. Seven focused cases passed with actual Windows process suspension. The full clean reactor passed 118 tests. Hosted Linux CI, Stripe test-mode verification and rollout remain separate release gates.

The Phase 5 preimplementation review in the project conversation recommended keeping the current per-inbox generation and PostgreSQL locks, then testing stale success and a competing dead-detector callback. It left callback ownership, explicit generation predicates on completion, the generic repository API, lock-release policy, process suspension and mixed-version rollout open. The separately named `Pasted text(20261126-170737).txt` was unavailable in the workspace and attachment directory. This review uses the full conversation review, the current source and the [Phase 4 acceptance record](SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md#9-phase-5-readiness).

The repository remains on unborn `master` with no HEAD or configured remote. The November 15 result is historical. The preceding review verified all 113 non-generated files against the retained Phase 4 inventory. A fresh starting `mvn clean verify --batch-mode` on November 26 passed all 111 tests against PostgreSQL 16.14. Maven Clean replaced previous build outputs, including the generated root `target` inventories. The dated root logs and acceptance record remain available. The repository has no commit to tie either result to.

## Implementation plan

1. Start two worker JVMs with the normal task definition, a controlled gateway and one PostgreSQL Testcontainer. Exercise stale success and the delayed recovery callback against the current production paths.
2. If the delayed callback writes to the newer generation, qualify recovery-due creation against the scheduler execution it captured. Keep the transaction boundaries and the supported scheduler mutation hooks.
3. Verify stale failure, progress after a locked fulfillment transaction, failure to persist the final DEAD outcome, and same-Session convergence. Run the full reactor and record actual results.

## Ownership decision

The inbox UUID identifies one processing state machine. A committed claim grants the next generation and consumes one reservation. A newer claim or a DEAD write advances the generation. COMPLETED and IGNORED close admission by status. A scheduler dead scan is a suspicion and does not itself revoke the inbox generation.

| Write | Key and transaction | Condition and consequence |
|---|---|---|
| Inbox insert and scheduler enqueue | Composite provider identity and inbox UUID task instance, TX1 | `StripeInboxIngestionService.ingest` inserts using provider uniqueness and enqueues only new supported rows. Both writes commit before the acknowledgement. A duplicate returns the existing inbox UUID |
| Claim/reclaim | Inbox UUID, TX2 | `processAdmitted` locks current status, budget and due, then `claimForProcessing` repeats those checks in SQL and advances count and generation. A miss consumes no reservation and performs no retrieval |
| Exhausted recovery | Inbox UUID, TX2 | `markExhausted` requires expected generation, nonterminal status and exhausted count. DEAD advances generation and clears due. A failure leaves the instruction recoverable |
| Merchant effects and completion / IGNORED | Inbox UUID and Checkout Session ID, TX3 | `processAdmitted` locks the inbox and verifies PROCESSING and the captured generation before the SPI. The sample locks the order and inserts the entitlement subject to unique Session ID. Completion/IGNORED requires PROCESSING under the same lock. A failed final write throws and rolls back TX3, including the sample merchant writes |
| Failure outcome, diagnostic and due | Inbox UUID, separate failure transaction | `recordFailure` requires PROCESSING and captured generation. A stale attempt cannot overwrite a newer outcome. A locked terminal reread preserves a success whose commit acknowledgement was lost |
| Recovery due | Inbox UUID and scheduler execution identity, recovery transaction | `StripeInboxFailureHandler` creates due only when the row is nonterminal and has no due. Application and scheduler ownership checks are needed when this callback writes |
| Pick, heartbeat, reschedule and removal | Scheduler task name and instance, engine transactions | db-scheduler owns versioned operations. A version miss cannot change a newer task. Normal removal follows a durable terminal outcome |
| Browser return | Stored Checkout Session ID, merchant transaction | The browser capability authorizes retrieval for the stored Session. The order lock and unique entitlement converge with webhook processing. The browser takes no inbox reservation |

Short locks provide atomicity within a transaction. They cannot identify ownership across the unlocked Stripe retrieval. A status predicate alone can match a newer PROCESSING claim. An optimistic generation predicate could reject a late final write and roll back the merchant effects, but the current combination of generation check and held inbox lock rejects stale workers before merchant entry. There is no need for a separate optimistic version or a migration to widen the SQL completion predicate. The generic repository status helper has no production callers and is outside the worker contract.

The merchant uniqueness constraints in `V100__create_sample_checkout_tables.sql` protect both order and entitlement by Checkout Session ID. Independent event generations are unrelated across a Session and the browser has no generation. The guarantee covers the examined merchant database effects sharing TX3. An external effect requires its own idempotency.

The pinned db-scheduler 15.4.2 source implements dead detection as a read followed by callback invocation. Reschedule and remove from `ExecutionOperations` use their captured task version. Zero affected rows throws. `MaxRetriesFailureHandler` removes before invoking its exhaustion callback, so it cannot own terminal persistence here. `OneTimeTask` removes after normal handler return. Recovery can process retained terminal work without another claim.

### Confirmed race and repair

`Phase5OwnershipIntegrationTest.delayedDeadCallbackCannotSetDueOnNewerProcessingGeneration` reproduced the race with two worker JVMs and a competing detector running a real scheduler. The detector captured the original picked version and paused before calling the recovery handler. Worker B recovered the same task and committed generation 2 with a null due time. On release, the old callback set a non-null due time on generation 2, then failed its versioned reschedule. The application update had already committed.

`StripeInboxFailureHandler.requireCurrentPick` now checks the captured task name, instance, version and picked flag with `FOR SHARE` only when recovery needs to create a due time. The recovery transaction locks the inbox first, then shares the scheduler row lock until the due write commits. This keeps the scheduler version stable across that write and prevents an intervening application claim. A miss raises the safe `STALE_LEASE` signal. The transaction rolls back before it reaches any scheduler operation. The due write retains the existing generation, state and null-due predicates. A callback that already has a durable due time only reads the inbox and uses the captured version to reschedule. Terminal and orphan cleanup or retention remain on the same supported hooks.

A current callback may commit the due time then lose its scheduler version before rescheduling. The versioned operation rejects that race. The already committed due time remains the recovery plan, and the next admission checks it using database time. The handler releases the scheduler row lock before it calls `ExecutionOperations`, avoiding a lock wait on its own separate scheduler connection. The starter uses the same PostgreSQL database and the V2 `scheduled_tasks` table. The handler now takes the matching transaction-aware `JdbcTemplate` in its constructor, wired by auto-configuration. Explicit manual constructors must supply that bean from the inbox database.

No schema migration or production setting is needed. Existing states, counts, generations and due times carry through the change. An old callback implementation can still create due using its former protocol. Drain or stop old callback implementations before relying on the new ownership guarantee. This change adds no replay or task recreation path.

When a paused process owns an inbox row lock, recovery must wait for the transaction or hit its lock/statement timeout. Generation checks cannot preempt the lock. Once the transaction commits or rolls back, recovery observes its durable result. PostgreSQL can also release locks by terminating the holding connection. The harness uses a session-scoped lock timeout for the waiter. An automatic production policy for stopping a lock holder remains a deployment decision.

## Test harness

`Phase5OwnershipIntegrationTest` starts independent JVMs against one isolated PostgreSQL database. `Phase5ProcessWorker` uses the production task factory, JDBC repository, retry policy and merchant fulfillment logic. Test barriers bracket retrieval, callback execution, merchant writes and scheduler cleanup. Each child records fixture retrieval and fulfillment counters in its own control directory. Existing Spring integration tests still exercise the production proxy boundaries.

The pinned production defaults are five-minute heartbeats, six missed heartbeats, scans every two heartbeat intervals and ten-second polling. The harness uses 100 ms heartbeats, four missed heartbeats, a 200 ms backoff cap and 20 ms polling. It permits 12 seconds of additional overhead for database and process scheduling, with a separate bound for JVM startup. The lock experiment configures a test-only 800 ms PostgreSQL lock timeout. Observations use committed snapshots and a newer task version before the former worker is released.

Linux uses SIGSTOP/SIGCONT and checks the stopped process state. Windows can use an existing Python with psutil via `-Dphase5.windows.python=<path to python.exe>`. With neither control available, the harness pauses scheduler housekeeping and the worker independently at test barriers. That mode demonstrates missed-heartbeat recovery across JVMs. The run log records the selected mode. The suite checks the former owner's heartbeat stays frozen across the missed-heartbeat threshold before starting the replacement.

The locking and pause behavior follows the platform documentation. [PostgreSQL row locking](https://www.postgresql.org/docs/16/explicit-locking.html#LOCKING-ROWS), [PostgreSQL session timeouts](https://www.postgresql.org/docs/16/runtime-config-client.html), [Linux signals](https://man7.org/linux/man-pages/man7/signal.7.html), [psutil process controls](https://psutil.readthedocs.io/stable/#psutil.Process.suspend).

| Experiment | Observations required by the test |
|---|---|
| Resumed success | B commits COMPLETED at generation/count 2 before A resumes. A reaches the failure callback with `STALE_LEASE` and never enters fulfillment. B still owns the newer picked task until cleanup. One entitlement and two fixture retrievals |
| Resumed failure | B commits RETRYING at generation/count 2. A resumes with a distinct provider error. B's code, stage, timestamp and due survive. B retains its picked execution and scheduler failure count. No grant and two fixture retrievals |
| Delayed dead callback | Old detector captures A's picked version. B claims generation/count 2 and clears due. The old callback leaves due null, and B retains its task version and finishes |
| Open TX3, commit | B is observed blocked in PostgreSQL and hits the test lock timeout. The committed state is PROCESSING at generation/count 1 and the merchant changes are invisible. A resumes and commits. One reservation, one retrieval and one entitlement |
| Open TX3, rollback | Terminate only A's isolated idle-in-transaction database connection. B claims and completes at generation/count 2 while A is still suspended. A resumes and cannot commit the earlier merchant writes. Two retrievals and one entitlement |
| Failed final DEAD write | A's final reservation remains PROCESSING at generation/count 1 after a PostgreSQL trigger rejects DEAD. The sequence proves the rejected update reached PostgreSQL. The retained task recovers to DEAD at generation 2/count 1 before removal, with no replacement retrieval or grant |
| Overlapping events for one Session | Two provider identities produce two concurrently PROCESSING inbox rows with separate picks. Each finishes at generation/count 1 and releases its task. Two fixture retrievals and one entitlement |

The full reactor also covers webhook atomic rollback, browser capability and convergence, PostgreSQL upgrade paths, exact retry-due replay, post-commit uncertainty and the Phase 4 termination cases. The fixture never contacts Stripe.

## Source changes

- [StripeInboxFailureHandler.java](../starter/src/main/java/com/stripe/inbox/scheduler/StripeInboxFailureHandler.java) adds `requireCurrentPick` inside the recovery-due transaction. [StripeInboxAutoConfiguration.java](../starter/src/main/java/com/stripe/inbox/config/StripeInboxAutoConfiguration.java) supplies its JDBC dependency.
- [Phase5OwnershipIntegrationTest.java](../sample-checkout-app/src/test/java/com/stripe/sample/Phase5OwnershipIntegrationTest.java) coordinates the experiments. [Phase5ProcessWorker.java](../sample-checkout-app/src/test/java/com/stripe/sample/testutil/Phase5ProcessWorker.java) contains the test-only child process. Phase 4 retry and termination fixtures now call the updated handler constructor.
- [Claims to tests](CLAIMS-TO-TESTS.md), [failure modes](FAILURE-MODES.md), [guarantees](GUARANTEES.md) and the [README](../README.md) describe the new evidence and the supported scope.

## Executed verification

All commands below ran locally on Windows with Java 21.0.11, Maven 3.9.9, Docker Desktop 29.4.3 and isolated PostgreSQL 16.14. The Windows suspension helper used an installed Python with psutil 7.2.2.

| Command | Result and local evidence |
|---|---|
| `mvn clean verify --batch-mode` before implementation | 111 passed on November 26 at 22:57:05 IST. `phase5-baseline-verification.log` |
| `mvn -pl sample-checkout-app -am '-Dtest=Phase5OwnershipIntegrationTest#resumedSuccessCannotFulfillAfterAnotherJvmCompletes+delayedDeadCallbackCannotSetDueOnNewerProcessingGeneration' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dphase5.windows.python=<python.exe>' test --batch-mode` before the guard | The delayed callback changed generation 2's null due to a timestamp. The stale-success fixture also paused B's retrieval and hit a barrier timeout. `phase5-reproduction.log` |
| `mvn -pl sample-checkout-app -am '-Dtest=Phase5OwnershipIntegrationTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dphase5.windows.python=<python.exe>' test --batch-mode` after the guard | First run passed all test bodies and hit Windows log-file cleanup. The next run hit a child startup timeout. The harness switched to pipe capture, bounded child resources and a separate startup deadline. The final run passed **7/7**, with zero failures, errors or skips, at 23:08:32 IST. Logs are `phase5-targeted-verification.log`, `phase5-targeted-final.log` and `phase5-os-verification.log` |
| `mvn clean verify --batch-mode` after implementation | **118 passed**, 57 starter and 61 sample, with zero failures, errors or skips. The default Windows run exercised the cooperative pause mode. Maven and the final Surefire XML agree. Completed at 23:12:14 IST. `phase5-acceptance-verification.log` |

Hosted Linux CI is unverified. The Ubuntu workflow exists and the Linux signal path is implemented. This workspace has neither a remote nor a hosted run record. Stripe test-mode end-to-end verification remains pending. Rollout readiness still depends on a reviewed worker drain, backlog and Flyway history checks, and deployment-specific database timeout and monitoring decisions. Phase 5 used local test resources, with no release or live Stripe access.
