# Phase 4 preimplementation engineering review

Review date: 2026-11-14, Asia/Calcutta. Role: engineering advisor. **This document recommends decisions to Sol; it does not approve Phase 4 or authorize implementation.** No application source, migrations, dependency versions, scheduler configuration or tests were changed. No commit was created.

Historical review snapshot. On 2026-11-15, the reserved decisions were resolved and Phase 4 implemented under the [approved design](PHASE-4-DESIGN-DECISIONS.md). See [final acceptance](SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md) for current behavior, test evidence and limitations.

Evidence labels used below:

- **Verified:** inspected source, resolved artifact or an explicitly identified executed test.
- **Analysis:** consequences inferred from that evidence, not a newly executed failure experiment.
- **Recommendation:** proposed behavior, schema, settings or tests, subject to Sol's final decision.

## 1. Executive assessment

**Verified:** the current Phase 3 implementation passes the existing 80 tests. It has a real db-scheduler execution engine, atomic production ingestion tests, short claim/fulfillment transactions, authoritative Stripe retrieval outside transactions, generation checks, and a shared merchant database fulfillment operation. This is a useful foundation for Phase 4, not proof of bounded failure recovery.

Current responsibility is **C: both layers, with distinct responsibilities**. db-scheduler picks, executes, detects dead executions and schedules retries. The inbox counts committed claims and records application outcomes. For boundedness the answer is **D: neither layer currently imposes a finite limit**. Do not conflate the inbox attempt count with the scheduler's consecutive failure count.

**Recommendation:** retain this division, make the inbox authoritative for the business attempt budget and durable terminal decision, and use supported task failure hooks only to schedule/remove executions. Persist the retry due time with the application failure outcome. Require a durable terminal outcome before successful completion/removal. Do not use the stock MaxRetriesFailureHandler exhaustion callback to persist DEAD: in 15.4.2 it removes first and invokes that callback second.

The main prerequisite is a precise attempt/terminal contract, not a replacement scheduler. Sol must decide the meaning of validation failure versus IGNORED, the treatment of exhausted interrupted attempts, retry defaults and malformed/orphan task policy. All recommendations below remain proposals.

## 2. Verified Phase 3 baseline and verification limits

### Repository provenance

The branch is `master`, with no commits and no commit SHA. All project files remain untracked; no Git remote is configured. The historical [Phase 3 report](PHASE-3-VALIDATION-REPORT.md) and ADR-011 were read, but not accepted as substitutes for inspection. A before/after SHA-256 inventory of existing non-generated files was used to check preservation during this review. There is no commit-based reproducibility anchor yet.

### Fresh execution

`mvn verify --batch-mode` completed **BUILD SUCCESS**, 2026-11-14 at 15:45:52 +05:30. This rerun did not use `clean`, preserving existing generated artifacts until Maven replaced its reports. Both modules executed tests against Testcontainers PostgreSQL; no new tests were added.

| Module | Tests executed | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|---:|
| starter | 45 | 45 | 0 | 0 | 0 |
| sample-checkout-app | 35 | 35 | 0 | 0 | 0 |
| Total | **80** | **80** | **0** | **0** | **0** |

Evidence: `target/phase4-baseline-verification.log` and both modules' `target/surefire-reports/TEST-*.xml`. Expected task-failure stack traces appear in tests exercising failure handling; the Maven/JUnit totals above determine the result.

`mvn dependency:tree --batch-mode -DoutputFile=target/phase4-dependency-tree.txt` also passed. Resolved baseline: Boot 3.3.5, Stripe Java 26.1.0, db-scheduler 15.4.2, PostgreSQL JDBC 42.7.4, Flyway 10.10.0, Testcontainers 1.19.8. Versions were not changed. The local verification used Java 21 and PostgreSQL 16.14. No current security-maintenance or expanded compatibility claim follows.

### Scope of existing proof

- T06 uses the actual SchedulerClient and independent PostgreSQL queries for commit/rollback. ProductionIngestionAtomicityTest invokes the proxied production ingestion bean and proves rollback after real enqueue and scheduler DB failure.
- CheckoutProcessingIntegrationTest has 23 passing cases, including payment states, merchant validation mismatches, duplicate business identity, rollback when completion returns false, browser concurrency, stale generation and scheduler restart/revival.
- `transientStripeFailureIsRecoverableAndAttemptCountIncrementsOncePerClaim` directly invokes the worker twice; it proves application recovery/counting, not exponential scheduling.
- `engineFailureKeepsTaskAndPersistsRetryState` executes a real engine and proves one failed execution leaves RETRYING, one task and scheduler consecutive_failures=1. It does not test exhaustion.
- The restart test writes modeled picked/dead-heartbeat state and restarts real scheduler instances in one JVM. It is not an OS process-kill test. The stale-attempt test coordinates two direct worker calls, not two separate JVMs.
- No existing test proves a retry maximum, DEAD persistence, terminal-persistence failure, jitter, real claim/commit network ambiguity or a multi-node retry budget.
- Live Stripe test-mode E2E, hosted Linux CI and OS-level crash/restart remain unverified. The workflow is configured for Ubuntu; local Windows execution does not establish hosted success.

## 3. Actual current retry execution flow

The following is **verified current behavior**, not the proposed Phase 4 flow.

1. TX1 ingestion inserts an inbox row and a task named `stripe-inbox-process-event` with inbox UUID as task instance ID. Newly supported events schedule once; unsupported events have an IGNORED audit row and no task.
2. The auto-configured engine is opt-in, starts after database initialization and registers `buildProcessEventTask`. That handler parses the instance ID with `UUID.fromString` and calls `process(UUID)`. It does not install `.onFailure(...)` or `.onDeadExecution(...)` overrides.
3. Worker entry rejects an ambient database transaction. It loads the event before TX2. Missing, COMPLETED, IGNORED and DEAD rows return normally, allowing one-time task removal.
4. TX2 conditionally updates the observed status to PROCESSING and increments attempt_count and lease_generation by one. PENDING, RETRYING and PROCESSING are eligible. No attempt limit or retry due-time predicate exists. A failed claim does not increment; a nonterminal claim race throws.
5. After TX2 commits, the gateway calls the official Session retrieval API with per-request credentials, 5-second connection/15-second read timeout and zero internal network retries.
6. Gateway HTTP 404 becomes PermanentStripeException. The worker commits IGNORED under generation/state validation and returns. Every other StripeException becomes the same TransientStripeException with a fixed safe message; most diagnostic distinctions are discarded.
7. Other runtime failures during retrieval invoke `retry(id, generation)`, then propagate. Runtime failures from TX3 do the same. Retry bookkeeping uses a new short transaction, locks the inbox, checks generation and calls `markRetrying(..., "PROCESSING_FAILED")`. It does not increment attempts or schedule a task. A bookkeeping exception propagates and can replace the original exception.
8. TX3 locks the inbox, checks generation and PROCESSING, invokes merchant fulfillment and records COMPLETED or IGNORED. Unpaid and rejected merchant outcomes currently become IGNORED. Failed conditional completion rolls back merchant writes. The worker does not catch failures before a committed claim; the scheduler still handles them.
9. If an exception escapes task execution, db-scheduler's default failure handler reschedules for execution-finish time plus five minutes. Its failure bookkeeping increments the scheduler's counter. No maximum exists.
10. If execution disappears without successful completion/failure handling, scheduler dead-execution detection invokes its default revival handler. Revival reschedules immediately and also increments scheduler consecutive_failures. A future worker call can reclaim PROCESSING and consume another inbox attempt.
11. Normal one-time task return produces OnCompleteRemove. Business completion and scheduler removal are separate commits. A crash between them can replay a terminal inbox without another business grant.

No custom application polling loop was found. There is no application retry timer, retry configuration, next_attempt_at field or automated DEAD writer.

## 4. Retry-related code and schema inventory

Paths below are repository-relative; line anchors describe this reviewed working tree and can move during later implementation.

| Location | Verified role / relevant behavior |
|---|---|
| `starter/.../worker/CheckoutEventProcessingService.java:30` | preflight, claim, retrieval, terminal outcomes and failure propagation |
| same file, lines 38–43 | commits claim; handles losing a claim without incrementing again |
| same file, lines 49–55, 72–75 | 404 ignored; runtime errors invoke retry bookkeeping |
| same file, lines 78–96 | generation/state-checked finish; generation-checked retry transaction |
| `starter/.../repository/JdbcStripeInboxRepository.java:70` | claim SQL increments attempts/generation; WHERE only ID/status |
| same file, lines 92–112 | completion, ignored and retry updates only constrain status, not generation themselves |
| same file, lines 175–179 | generic updateStatus can set DEAD, but writes completed_at only for COMPLETED and has no error/generation contract |
| same file, lines 183–200 | permits PROCESSING recovery; comments claiming only one winner are too broad for repeated PROCESSING-to-PROCESSING claims |
| same file, lines 226–230 | arbitrary repository last_error input is truncated at 1,000 characters, not sanitized |
| `starter/.../domain/InboxStatus.java` | PROCESSING/RETRYING→DEAD and DEAD→PENDING allowed; enum alone supplies no terminal operation/replay protocol |
| `starter/.../domain/StripeInboxEvent.java` | attempt_count, generation and last_error mapped; in-memory increment methods are not the persisted worker authority |
| `starter/.../scheduler/StripeInboxTaskDefinitions.java:46` | real OneTimeTask delegates to worker; inherits library failure/revival defaults |
| `starter/.../config/StripeInboxAutoConfiguration.java:141` | primary enqueue client wraps DataSource for TX1 transaction participation |
| same file, lines 196–220 | engine uses application DataSource, unique name, supported lifecycle; no retry override or failure logging override |
| `StripeInboxProperties.java` | no max attempts, backoff, retry classification or terminal policy properties |
| `worker/StripeCheckoutSessionGateway.java` and exception classes | 404 distinct; other provider errors flattened; safe wrapper has no original cause |
| `worker/CheckoutFulfillmentSpi.java`, sample `CheckoutFulfillmentService.java` | merchant validation expressed as REJECTED/PAYMENT_PENDING rather than typed diagnostic details |
| starter V1/V3 migrations | attempt_count INT default 0, generation BIGINT default 0, last_error TEXT, ignored_reason and completed_at; payload nullable after V3; no nonnegative count constraint or terminal diagnostic timestamp |
| starter V2 migration | scheduler execution_time, picked/version/heartbeat, last_failure, consecutive_failures; no application failure category |
| sample V100–V102 | merchant entitlement uniqueness, order/customer/payment/mode and capability fields; no retry schema ownership |
| `.github/workflows/ci.yml` | full Maven verification and separate T06 step; no proved hosted result |

The Java package prefix omitted as `...` above is `src/main/java/com/stripe/inbox/` inside starter. Reuse this domain; do not introduce a provider-neutral retry framework.

## 5. Architectural risks and smallest recommended corrections

These are **analysis findings**, distinguished from passing tests. No silent repairs were made.

| Risk | Evidence / impact | Smallest recommended correction |
|---|---|---|
| No attempt ceiling | claim SQL has no budget check | atomically check budget with claim/recovery; failure outcome can commit DEAD |
| Scheduler count is not business attempts | parse/preclaim failures and dead revival can increment it without an inbox claim | never use it as business terminal authority or increment inbox count in callbacks |
| Unsafe stock exhaustion callback ordering | MaxRetriesFailureHandler calls stop/remove before callback | do not persist DEAD through that callback; commit terminal state first |
| Missing retry due time | RETRYING commits separately from scheduler reschedule | persist an application due time and enforce eligibility before claim, so recovery cannot bypass backoff |
| Insufficient provider diagnostics | 401, 429, 5xx, connection errors collapse to one wrapper | keep allowlisted status/code/stage, without raw provider message/cause |
| Permanent problems disappear into IGNORED | 404, Session mismatch and merchant REJECTED all acknowledge successful handling | Sol must choose visible DEAD for genuine invalid accepted work; keep expected pending/unsupported outcomes distinct |
| Source error can be masked | retry bookkeeping can throw before original exception is rethrown | expose a safe RECORD_OUTCOME_FAILED diagnostic; preserve useful stage/category without unsafe cause chains |
| Diagnostic information vanishes on claim | claim SQL clears last_error before next network call | retain safe last-failure fields through claim until explicitly superseded; do not imply full attempt history exists |
| Claims are not exclusive during recovery | PROCESSING can be claimed again without scheduler context passed to worker | retain scheduler-only entry contract, generation validation and bounded admission; stale callbacks must never mutate a newer generation |
| Low-level status mutation is not fenced | public generic updateStatus has ID/status only | do not implement DEAD/replay through it; use a dedicated locked/generation-conditional repository operation |
| Log redaction incomplete | scheduler default logs exception text and stack; SPI/SQL exceptions need not be sanitized | sanitize application-boundary exceptions and structured logs; logging stackTrace=false alone does not sanitize exception text |
| Corrupt task can loop without a budget | UUID parsing occurs before claim, missing row returns success | explicit orphan/malformed task policy and alerting; do not pretend attempt_count covers nonexistent rows |

Not all existing behavior is a defect: a short conditional claim, unique entitlement, failed TX3 rollback and normal terminal replay are sound mechanisms. No evidence justifies a second scheduler or a database/broker migration.

## 6. Retry ownership comparison

| Option | Advantages | Disadvantages / concrete failure | Recommendation |
|---|---|---|---|
| Scheduler counter owns all bounds | least application code; native fixed/exponential/max wrappers available | counts callback failures and revival, misses committed-claim crashes until revival, resets/removal differ from business history; stock exhaustion removes first | reject as merchant attempt authority |
| Inbox owns bounds/decision, scheduler owns execution timing | business semantics survive restart; generation-checked terminal writes; supported scheduling APIs | two-commit handoff needs recovery/due-time guard; more domain tests | **preferred**, pending Sol approval |
| Both independently impose maxima | apparent extra safety | smaller unrelated counter can remove work before durable DEAD; two ceilings disagree after crash, no-claim failures or replay | reject independent removal limits |
| Application stores next due and runs its own poller | complete application scheduling control | duplicates existing engine locking/heartbeat/lifecycle and violates scope | reject |
| Custom Task/CompletionHandler models all outcomes without thrown retry signals | retries need not be logged as exceptions; explicit completion plan | larger change to current OneTimeTask contract and extra lifecycle proof | valid later alternative if safe failure-hook adapter becomes awkward |

Preferred contract: the inbox decides **whether another business attempt is allowed** and records **when it becomes eligible**. The engine decides **when an eligible task is picked/executed**, persists its scheduling state and handles dead execution. A small FailureHandler adapter translates the persisted decision into `ExecutionOperations.reschedule` or removal. This is an application policy inside a supported engine, not a new scheduler.

## 7. Attempt accounting recommendation

Define `max-attempts` as the maximum number of **committed processing reservations**, including the initial one. `max-attempts=8` means at most eight reservations, not eight retries plus the initial call. A reservation is intentionally not proof that Stripe HTTP or fulfillment started.

| Boundary | Proposed inbox count behavior |
|---|---|
| Scheduler picks task; task UUID parsing/preflight fails | no increment; scheduler/infrastructure diagnostics only |
| Eligible claim transaction commits | increment once, issue generation; this is the sole persisted increment site |
| Claim transaction rolls back | no persisted increment |
| Claim commit outcome is uncertain to worker | database may have incremented; do not guess/refund; reload on recovery |
| Stripe retrieval begins, fails or succeeds | no additional increment |
| TX3 rolls back | keep the already committed count; record retry/terminal outcome separately |
| Process dies after committed claim, before any HTTP | consumed reservation; recovery consumes the next if one remains |
| Stale generation finishes/fails | no decrement, refund, reclassification or increment by that worker |
| Eligible recovery claim succeeds | increment once; previous reservation remains consumed |
| Not due, terminal replay or failed claim race | no increment |
| Persisting a failure or scheduler callback runs | no increment |

**Bound admission atomically.** In a short TX2, lock/reload the inbox, check terminal state and budget, and only then claim if eligible. Alternatively use equivalent conditional SQL with a carefully tested exhaustion path. Do not check count in Java and then run an unconditional claim. Preserve business outcomes when a concurrent TX3 has already completed.

If count is already at the limit on recovery, do not make another Stripe call. Lock and commit an exhaustion DEAD decision, invalidating the old generation before returning normally. A potentially live stale worker must then fail its TX3 check. Record `ATTEMPT_BUDGET_EXHAUSTED_AFTER_INTERRUPTION` when the last attempt's outcome was never recorded; do not invent a payment failure. This can abandon a final reserved-but-never-started operation: that is the explicit cost of a hard crash-safe bound.

On an ordinary failure of reservation N, commit RETRYING if N<limit, otherwise DEAD, without incrementing again. Success on N is still allowed. At limit=1, one success is allowed, one failure is terminal, and a crashed reservation cannot receive an uncounted second try.

Budget applies per inbox event, not per Session across all events, browser attempts or future reconciliation. Entitlement uniqueness independently protects the business key. Changing to a Session-wide API budget would require a different requirement and persistence model.

**Operational qualifications:** preclaim DB outages, failed terminal persistence and scheduler cleanup may retry without consuming another business reservation. Do not promise that every scheduler invocation stops after N, or that durable terminal state can be guaranteed during a permanent DB outage. All participating nodes must run the bounded protocol; an older worker can otherwise admit work without the new predicate. Do not refund counts during a mixed-version rollout.

## 8. Failure classification recommendation

The proposed six categories are useful, but they mix errors with control/eligibility outcomes. Keep those distinctions explicit. Add **CONFIGURATION** because repairable credentials/permissions must be operationally distinguishable from provider outages. Do not create a generic exception framework.

| Category / outcome | Examples / classification evidence | Recommended disposition |
|---|---|---|
| TRANSIENT_STRIPE | network/timeout, 429, selected 5xx; use safe SDK type/status | bounded retry; retain allowlisted provider code/status |
| TRANSIENT_DB | connection unavailable, deadlock, serialization failure, selected lock/transaction timeout after examining Spring/SQLSTATE | retry if no terminal commit is known; count only if claim committed |
| CONFIGURATION | Stripe 401/403 or unsupported credential setup | prompt alert plus same finite business budget initially; do not label payment invalid or silently ignore |
| VALIDATION | Session/order reference, amount, currency, customer or mode mismatch; recognized invalid provider resource | **recommend DEAD for accepted work requiring investigation**, not automatic repeated fulfillment |
| UNKNOWN | unexpected merchant runtime error/invariant failure; unrecognized provider 4xx | bounded retry and terminal escalation; safe code; do not blindly call every exception transient |
| UNSUPPORTED | ingress event/account outside contract | existing IGNORED with no task; no processing reservation |
| STALE_LEASE | generation lost | control outcome: never change newer application state or exhaust it based on this callback; arrange scheduler lifecycle through supported versioned operations |
| PAYMENT_PENDING | valid unpaid completion / delayed payment not settled | expected non-fulfilling result; keep current IGNORED/PAYMENT_PENDING event behavior unless Sol changes the payment model |
| INTERRUPTED (code, not necessarily new category) | cooperative shutdown/cancellation | retain interruption semantics; record safe code if possible; retry/recover under the same reservation budget |

Do not classify all DataAccessException as transient: bad SQL and integrity failures may be permanent bugs/data problems. Do not classify by substring matching exception messages. Do not interpret a plain Java Error as a routine payment exception; fatal termination may only be recorded as an abandoned reservation on recovery.

The current 404 mapping is definitive only as an HTTP result, not as proof that an order is invalid: wrong account/mode/credentials can make a resource unavailable. I recommend visible DEAD with safe `STRIPE_RESOURCE_NOT_FOUND`, preserving investigation, rather than current IGNORED. Sol may instead choose a limited grace retry if actual Stripe evidence justifies it.

The current SPI returns only REJECTED, so it cannot distinguish a permanent association mismatch from a missing merchant order that may become available later. Recommend an explicit merchant retryable failure signal for temporary readiness, and a bounded safe validation reason for permanent rejection. Do not turn every rejected order into an infinite wait. This proposed semantic change requires intentional test/documentation updates after approval.

## 9. Backoff recommendation

These are **proposed configurable engineering defaults**, not benchmark results or universal production recommendations:

| Setting | Proposed default | Rationale |
|---|---|---|
| max-attempts | 8 total committed reservations | finite recovery opportunity with clear initial-attempt semantics |
| initial-delay | 30 seconds | avoids immediate repeated external calls |
| multiplier | 2 | simple exponential growth |
| maximum-delay | 30 minutes | caps interval growth |
| jitter | equal jitter in [ceiling/2, ceiling] | spreads outages while imposing a positive lower bound |
| no-claim infrastructure retry | same capped jitter policy using scheduler failures only for delay | avoids a hot loop without inventing a business claim |

For failed reservation n, ceiling(n)=min(maximum-delay, initial-delay × multiplier^(n−1)); draw the duration once, with overflow-safe saturating arithmetic. With the proposal above, the first three intervals lie within 15–30, 30–60 and 60–120 seconds. They are settings examples; polling, outages and execution time add latency. No hard wall-clock completion bound is implied.

Persist the chosen `next_attempt_at` in the same transaction that records RETRYING. Use a database-time eligibility comparison so a fast application clock or dead-task revival cannot start work early. A pure policy computes a Duration; the database can establish the timestamp relative to its own clock. Return/use the persisted due timestamp for rescheduling. Never sample jitter again while merely cleaning up the same failed attempt.

When a task arrives before that due time, do not claim or return successful completion. With the current OneTimeTask, emit a safe deferred signal and have the FailureHandler reschedule to the stored time. Such callbacks may increment scheduler consecutive_failures without consuming inbox attempts; that counter remains non-authoritative. A custom CompletionHandler is a valid alternative if Sol wants to avoid this scheduler metric effect.

Dead-worker recovery needs the same timing discipline. A crashed PROCESSING reservation may have no recorded due time at all. Recommend retaining revival semantics but using the supported `.onDeadExecution(...)` hook to reuse a persisted due time when available, or a bounded jittered recovery delay when absent. That hook must not increment inbox attempts or terminalize a newer generation. The next actual worker admission handles exhaustion. This spreads recovery storms as well as ordinary provider failures; simply keeping immediate revival plus a nullable due guard would leave the no-failure-record crash path unspread.

| Strategy | Advantage | Disadvantage / decision |
|---|---|---|
| Fixed delay | simplest and current behavior | synchronized retries and no load reduction as outages persist |
| Exponential, no jitter | reduces retry frequency | many nodes/events remain synchronized |
| Full jitter [0, ceiling] | strongest spreading near an outage | possible near-zero retry intervals; would need an explicit minimum |
| Equal jitter | positive lower delay and spreading | policy/testing slightly more involved; recommended |
| Native 15.4.2 exponential handler | already supported | uses scheduler consecutiveFailures, default rate 1.5, no built-in max interval/jitter in this class; cannot implement proposed business semantics alone |

Validate positive delays, max-attempts≥1, multiplier≥1 and maximum≥initial at startup. Bound configured numeric inputs so duration/count arithmetic cannot overflow. Unit tests should inject clock/random inputs; do not statistically test randomness with flaky sample thresholds. During provider-wide outages, jitter and concurrency limits help, but do not claim jitter alone enforces Stripe rate limits. A global circuit breaker is not recommended without a concrete requirement.

## 10. DEAD-state and scheduler-completion design

**Recommendation:** DEAD means accepted work is terminally unsuccessful under this policy and needs investigation. COMPLETED remains fulfilled/already fulfilled; IGNORED remains unsupported or an intentional non-fulfilling event disposition. A dead scheduler execution is a lost worker, not an inbox DEAD event.

### Normal terminal failure

1. TX3 rolls back any merchant writes if processing failed. Do not commit a partial entitlement and then terminally fail the inbox.
2. In a separate short outcome transaction, lock the inbox, validate captured generation and PROCESSING, and record category/code/stage/time. Commit DEAD for permanent accepted-work validation or exhausted budget; otherwise commit RETRYING and its due time. Verify affected counts.
3. Only after confirmed terminal commit, return normally so OneTimeTask supplies OnCompleteRemove. An escaped safe signal can also lead a custom failure handler to remove **after** it confirms the durable terminal row.
4. If terminal recording fails or its commit outcome is uncertain, propagate a sanitized persistence failure and retain/recover the task. On replay, read the durable state before making any external call. Do not assume a thrown commit exception means rollback definitely occurred.
5. If removal fails or the process dies after DEAD commit, later revival/terminal replay removes the task without consuming another business attempt.

### Recovery and concurrency

At entry, a budget-exhausted PROCESSING recovery must terminalize under a lock and revoke the previous generation. Old failure callbacks must only inspect their captured generation and cannot mark a newer reservation DEAD. Counts alone are insufficient: a stale callback that sees count=N may be observing a newer live Nth reservation, not its own exhausted failure.

The task adapter should schedule through ExecutionOperations, which applies the scheduler's captured version. Do not call a fresh SchedulerClient removal by instance ID from a stale callback; that could affect a newer execution. If versioned reschedule/removal fails, retain state and let supported recovery proceed; never retry the mutation against a freshly fetched version from the stale callback.

The current public generic updateStatus is not an adequate DEAD operation. It does not atomically persist diagnostics, does not fence generation and leaves terminal timing ambiguous. Propose a dedicated transactionally guarded operation; no direct SQL manipulation of scheduler tables in production code.

### Manual replay

Do **not** automatically add replay in Phase 4. DEAD→PENDING in an enum is not authorization or a safe replay implementation. A future controlled replay must audit actor/reason, atomically reactivate the inbox and schedule its instruction, define a new retry cycle without erasing lifetime history, and preserve business uniqueness. Until then, document investigation and repair escalation; do not publish a bare UPDATE command as a supported operation. Re-delivering the same provider event currently deduplicates and does not reopen DEAD.

### Corrupt/missing task targets

Current missing inbox returns success; invalid UUID throws before claim and can retry indefinitely. Ordinary accepted-event poison work has a valid inbox and can use the recommended bound. Corrupt task identifiers/orphans cannot honestly transition a nonexistent inbox to DEAD. My minimal Phase 4 recommendation is explicit diagnostic/alert handling and retention of malformed work pending operator repair, with the exception to global finite scheduler retries documented. A durable quarantine record plus removal would provide a stronger all-task terminal policy, but adds a justified schema decision Sol must separately approve. Do not silently delete malformed tasks on a generic maximum counter.

## 11. Error persistence, schema and redaction proposal

Keep a latest-failure snapshot initially, not a speculative per-attempt event store. A forward-only starter migration (likely V4, name chosen after checking numbering) could add:

| Proposed field | Purpose |
|---|---|
| failure_category | bounded enum-like value; operational grouping |
| failure_code | stable allowlisted code, not exception text |
| failure_stage | PRECLAIM / RETRIEVAL / FULFILLMENT / OUTCOME / RECOVERY |
| last_failure_at | actual observation timestamp when known |
| next_attempt_at | durable retry eligibility; null on terminal state |
| dead_at | terminal failure timestamp, separate from fulfillment completion |

Continue using existing attempt_count and lease_generation; add nonnegative constraints after validating existing data. Keep last_error for compatibility but restrict writes to short canonical safe templates, or deprecate it in favor of the structured fields. A 1,000-character truncation is not redaction. Preserve safe last-failure data through new claims; clearing it before a crash destroys useful context. Structured columns/row mapping/domain properties must be migrated together. No sample order or scheduler DDL change is required for the core proposal.

Persist only necessary safe diagnostics: inbox UUID, attempt/generation through existing columns, controlled category/code/stage/times, optional numeric HTTP status/allowlisted SQLSTATE if justified. A provider request ID may be useful only after strict format validation and an explicit need; do not store the whole SDK response to obtain it. Avoid a new column for data that will not be used.

Never persist API keys, webhook signatures, raw request/response bodies, arbitrary exception messages, SQL bind values, customer email/card/payment details, stack traces, or attacker-controlled labels. Do not traverse arbitrary Throwable objects and serialize them. Avoid storing duplicate provider/customer identifiers merely for convenience.

Diagnostics should distinguish e.g. STRIPE_NETWORK, STRIPE_RATE_LIMIT, STRIPE_AUTH, MERCHANT_REFERENCE_MISMATCH, DB_SERIALIZATION, OUTCOME_WRITE_FAILED and RECOVERY_BUDGET_EXHAUSTED. If the record write itself is impossible, emit a safe structured operational event and retain work; do not fake a persisted diagnostic.

**Logging also matters.** Scheduler 15.4.2 defaults to stack traces and includes exception description. `.failureLogging(level, false)` suppresses stacks but not necessarily sensitive message text. Sanitize the application-to-scheduler failure signal, including cause/suppressed chains, and redact structured application logs. Existing SDK wrappers already discard raw causes; merchant/SQL exceptions currently escape. Callback and driver failures need a documented logging boundary too. Test actual captured logs for representative sensitive fixtures; do not claim all third-party logs are universally sanitized.

Operational investigation can use a documented read-only query/command listing DEAD counts and safe columns by age/category. No dashboard, broad public administration API or automatic replay is required. Retain provider identity so duplicate delivery cannot recreate dead work; payload retention is a separate policy, not a Phase 4 purge-job obligation.

## 12. Crash-recovery analysis

| Failure point | Current durable state / duplication possibility | Proposed accounting and recovery |
|---|---|---|
| Before claim, including UUID parse/load failure | count unchanged; scheduler may retry; no business writes | no business charge; classify operational error; malformed-target policy separately |
| During TX2 before rollback/commit | DB decides whether reservation exists | never refund based on process-local uncertainty; read row on recovery |
| After claim, before retrieval | PROCESSING, count incremented | reservation consumed; recovery gate claims next or terminalizes budget exhaustion |
| During Stripe retrieval | same; GET may have happened without a response | next admitted reservation may repeat retrieval; no entitlement was committed |
| After retrieval, before TX3 | current Session view lost with process | re-retrieve under next admitted reservation; never trust stale in-memory state after restart |
| During fulfillment before TX3 commit | merchant writes/inbox outcome roll back together | committed reservation remains consumed; DB-confirmed outcome determines replay |
| TX3 commit response lost | either committed terminal/business writes or rolled back | reload terminal state; never mark DEAD solely because the client saw a commit error |
| After fulfillment commit, before scheduler removal | COMPLETED plus possibly picked task | terminal replay, no increment or duplicate grant |
| After RETRYING commit, before reschedule | retry decision durable, task still picked | dead revival or handler retry reschedules to persisted due time; due guard prevents early extra claim |
| After reschedule without failure record | possible today if bookkeeping failed and fallback schedules | proposed safe fallback leaves PROCESSING recoverable; gate uses committed count and does not invent a completed failure decision |
| After DEAD commit, before removal | DEAD plus task | terminal replay/removal only; no budget increment |
| While persisting DEAD | terminal may be absent or commit ambiguous | retain task; re-read; no another business attempt beyond exhausted cap |
| Old worker resumes after recovery | old network work may overlap; generation changed | stale writes rejected, no refund/double count, no stale terminalization of newer attempt |

This provides a bound on admitted business reservations under a consistent protocol, not a guarantee of completion by a fixed time. A dead-worker detector trades false suspicion against recovery delay; its heartbeat is not proof the old process has stopped. No algorithm can both discard all failed work after finite scheduler invocations and guarantee durable terminal evidence during permanent loss of the persistence service.

## 13. Exact db-scheduler 15.4.2 API findings

Primary evidence: locally inspected resolved binary and the [published 15.4.2 sources artifact](https://repo.maven.apache.org/maven2/com/github/kagkarlsson/db-scheduler/15.4.2/db-scheduler-15.4.2-sources.jar). Source paths below are entries inside that archive; no assumptions from a newer version are used. Attempts to fetch tagged GitHub pages through the web tool returned cache misses, so findings rely on the exact local Maven artifact, not current master docs.

- Source archive SHA-256: `515379C9A11DB53028317FEF8A5F35E5DE631EAEEFD65892BB152B61902C26DB`.
- Binary SHA-256: `CF7754BE95E522D3615F656D83F8114EE4547A7CCB260AB6B2AEBBF18397DB57`.

| API/source entry | Verified semantics and Phase 4 implication |
|---|---|
| `task/helper/Tasks.java:247–292` | nested OneTimeTaskBuilder supports onFailure(FailureHandler) and onDeadExecution(DeadExecutionHandler); defaults to retry later and revive |
| `task/helper/OneTimeTask.java:66–69` | calls executeOnce then returns OnCompleteRemove on normal return; returning on deferred work would discard it |
| `task/FailureHandler.java:104–121` | OnFailureRetryLater uses completion time plus fixed Duration; current default is five minutes |
| same file, lines 31–62 | ExponentialBackoffFailureHandler uses initial duration × rate^(prior consecutiveFailures), default rate 1.5; no jitter/cap in this class |
| same file, lines 85–99 | MaxRetriesFailureHandler calculates prior failures+1, removes if that is greater than maxRetries, then invokes exhaustion callback. With maxRetries=3, failures 1–3 delegate and failure 4 removes; it is not max-attempts=3 |
| `task/ExecutionOperations.java:33–39` | stop() is remove(); it is not a persistent paused task |
| same file, lines 46–72 | failure reschedule increments prior consecutiveFailures; OK reschedule resets it to zero. Methods do not increment application attempt_count |
| `task/DeadExecutionHandler.java:24–43` | default ReviveDeadExecution reschedules at Instant.now; CancelDeadExecution removes. Neither writes application DEAD |
| `Scheduler.java:395–400` | dead revival receives a FAILED ExecutionComplete with no cause, so reschedule increments the scheduler failure counter without proving a business attempt |
| `ExecutePicked.java:118–123, 147–174` | RuntimeException and other Throwable go to failure handling; cause available through ExecutionComplete.getCause(). A failing failure handler is logged; execution may remain picked until dead recovery |
| same file, lines 126–144 | completion-handler errors are logged and may leave a picked task; no automatic application transaction spans completion |
| `jdbc/JdbcTaskRepository.java:455–471, 503–549` | removal and reschedule use task name/instance/version predicates and throw when affected row count differs from one; stale scheduler operations cannot simply be applied to a newer version |
| `SchedulerBuilder.java:45–54` | library defaults: polling 10s, heartbeat 5m, missed-heartbeat limit 6, failure stack logging enabled. Application changes polling only; stale detection uses heartbeat × missed limit, not polling interval |
| `Scheduler.java:103, 169–173, 468–469` | dead check interval is twice heartbeat, detection runs initially and periodically; default stale age is 30m, not a hard 30m restart guarantee |
| `shaded/jdbc/JdbcRunner.java:186–208` | ordinary operations do not commit an externally managed/non-auto-commit connection unless configured to do so; explicit library inTransaction has separate management semantics |

Spring integration in this project is **explicit application wiring**, not a db-scheduler Spring starter assumption. The enqueue client gets a transaction-aware proxy; the execution Scheduler gets the application DataSource and is outside worker transactions. Current T06 and production tests prove TX1 participation only for the inspected path. A failure callback is not automatically part of TX3. Keep outcome persistence in short Spring-managed transactions and lifecycle reschedule/removal through supported ExecutionOperations; do not add direct table polling or quietly widen TX3 around scheduler lifecycle operations.

## 14. Proposed milestone plan — not authorized implementation

Each milestone should update its ADR/test mapping and report executed/passed/failed/skipped counts. Names below are suggestions for cohesive changes, not placeholder classes to create now.

| Milestone | Existing/proposed code | Database and transaction boundary | Scheduler interaction | Required tests, docs and risk |
|---|---|---|---|---|
| 4.1 Contract and exact API characterization | task definitions, worker, InboxStatus; draft retry ADR | no schema change yet; define reservation versus scheduler failure | characterize fixed retry, max-wrapper ordering, completion and failed callbacks | isolated handler tests plus real engine retention/version cases; ADR/guarantees; risk: adopting a removal-first wrapper by name |
| 4.2 Safe classification and diagnostics | gateway/exceptions, worker and SPI; small typed failure value/signal | proposed V4 adds safe latest-failure fields; preserve old row mapping compatibility | sanitized signal escapes; no scheduler maximum | class/status/SQLSTATE/redaction tests; Stripe evidence + failure modes; risk: temporary merchant readiness misclassified as permanent |
| 4.3 Atomic budget and terminal writes | repository, worker, domain; dedicated claim/outcome methods | lock/check/increment in TX2; failure TX records RETRYING or DEAD; budget-exhausted recovery revokes generation | normal return only after durable terminal outcome; retain existing dead revival | limits 1/N, concurrent claim, uncertain outcome and legacy-count tests on PostgreSQL; state diagram; risk: killing final reserved work must be explicit |
| 4.4 Durable scheduling policy | proposed CheckoutRetryPolicy and StripeInboxFailureHandler; properties/auto-config; small supported dead-execution hook | persist due time with RETRYING; admission checks DB time before increment | onFailure reuses persisted due; dead revival reuses due or jittered recovery delay; no independent removal ceiling | deterministic policy and engine recovery-before-due/no-plan-crash tests; config docs; risk: jitter resampled or early recovery consumes budget |
| 4.5 Terminal lifecycle failure recovery | dedicated markDead, worker catch boundaries, handler terminal checks | DEAD+safe diagnostics+dead_at+null due atomic; no scheduler delete before commit | removal/version errors leave terminal row authoritative; repeat cleanup safely | fail before/at/after terminal commit, stale terminal callback, removal failure and restart; runbook; risk: losing work in a two-commit window |
| 4.6 Investigation and security | bounded repository query or documented read-only diagnostics; safe logging | latest-failure query/index only if needed by actual query; no public replay endpoint | alerts for retained task/DEAD cleanup failures and malformed targets | log/diagnostic fixtures, query bounds, migration verification; risk: secrets in exception chains or unbounded operational scans |
| 4.7 Acceptance and concurrency | extend existing PostgreSQL/engine tests; separate process harness if approved | no unrelated schema work | run actual engine with controlled shorter test policy | full Maven verify, OS kill/restart where feasible, hosted CI independently; update CLAIMS-TO-TESTS/validation/interview defence; risk: treating modeled state as actual process proof |

Dependency order matters: define semantics before schema, make terminal persistence safe before enabling removal, and exercise early-revival/budget interaction before calling bounds complete. Integrate in small changes; a generic retry framework, broker, circuit breaker or administration dashboard is unnecessary for this scope.

Rolling deployment needs its own short procedure: preserve tasks/identities, avoid mixed old/unbounded and new/bounded workers when claiming guarantees, and decide how existing attempt_count values above the new limit are treated. My recommendation is no silent reset; inspect backlog and apply the approved budget on next admission, with a documented rollout impact. Do not rewrite historical migrations or automatically bulk-mark rows DEAD during this review.

## 15. Required testing matrix

All rows below are **proposed tests** unless existing evidence is explicitly named. Unit tests can inspect small callbacks/signals without database claims; transaction, locking and persistent lifecycle guarantees require real PostgreSQL. Use latches/barriers, deterministic Clock/random inputs and bounded Awaitility; avoid production-length sleeps and flaky timing distributions.

| Case | Required assertion | Test level / existing evidence |
|---|---|---|
| Transient Stripe then recovery | first reservation failed, one due plan, next eligible success, one entitlement | PostgreSQL + actual scheduler; current direct-worker recovery and single-engine failure tests are partial evidence |
| Provider status classification | 429/network/5xx versus 401/403/404 and unknown 4xx preserve safe codes | isolated official SDK adapter seam |
| Transient DB before claim | count unchanged, task retained/rescheduled, later recovers | real PostgreSQL fault injection; a mock alone cannot prove claim rollback |
| DB deadlock/serialization during TX3 | merchant/inbox outcome rollback, no double increment in failure recording | two PostgreSQL connections and actual worker |
| Claim commit acknowledgement uncertain | no blind count refund, reload durable state, no over-budget admission | controlled commit-boundary fault, PostgreSQL; document modeled versus real network/process fault |
| Limits 1 and N | exactly maximum committed reservations; success on last allowed; failure on last DEAD; no N+1 HTTP | pure boundary tests plus PostgreSQL/engine |
| Poison accepted event | repeated UNKNOWN error reaches durable DEAD and task cleanup; one entitlement at most | PostgreSQL + engine, finite test deadlines |
| Permanent merchant mismatch | no entitlement, safe validation code, intended DEAD semantics | PostgreSQL; current IGNORED mismatch tests must change intentionally after Sol approval |
| Temporary missing order/readiness | bounded retry distinct from permanent reference mismatch | merchant SPI/worker unit and PostgreSQL tests |
| Failure while recording DEAD | no removal before commit; retained task; recovery finalizes without extra business call | PostgreSQL + real engine; inject after real statements, not only mocked method invocation |
| DEAD commit then crash/removal failure | terminal replay removes eventually; count unchanged, no entitlement | PostgreSQL + engine restart; separately OS-level process harness |
| Failure-handler throws / reschedule DB failure | execution remains recoverable; no lost instruction; later due respected | PostgreSQL + real engine using exact version hooks |
| Deadline / jitter boundaries | nonnegative bounded delay, correct first retry exponent, saturation, invalid settings | isolated deterministic unit tests |
| Persisted due replay | callback and restart reuse same timestamp, no resampling; not-due delivery does not increment | PostgreSQL + engine; inspect scheduled execution_time and inbox due |
| Dead recovery without recorded failure plan | supported dead handler applies bounded jittered revival, never increments inbox attempts; worker then checks exhausted budget | deterministic hook unit test plus PostgreSQL/engine with crashed PROCESSING state |
| Worker crash after claim / during retrieval / before TX3 | reservation consumed, recovery gated, hard cap respected | process-level test with parent-controlled barriers and PostgreSQL; current modeled recovery is not equivalent |
| Terminal completion replay | no claim/network call/extra grant or count | PostgreSQL; existing replay test covers COMPLETED, extend to DEAD |
| Duplicate or concurrent retry | aggregate committed count≤limit, generation changes correctly, unique entitlement | multiple PostgreSQL workers/connections with barriers; process variant where feasible |
| Stale failure at budget boundary | stale generation cannot mark a newer final attempt DEAD or replace its due/error | PostgreSQL + coordinated workers; existing stale-success case is partial |
| No double-counting | scheduler failures/revival/not-due/preclaim events can increase while inbox count does not | PostgreSQL + engine plus callback unit assertions |
| Sanitized persistence and logs | secrets, signatures, raw SQL/Stripe/customer data absent from stored fields and captured app/scheduler logs | isolated hostile exception fixtures plus PostgreSQL persisted record checks |
| Invalid task UUID / orphan | approved retain/alert or durable-quarantine contract; never misattribute DEAD to another inbox | exact task adapter + PostgreSQL engine; not covered by business budget alone |
| Restart/rollout with existing high counts | no reset or bypass; defined exhausted-row outcome | migrated PostgreSQL data + restart; not a bulk source-fixture reset |
| Fatal interruption / shutdown | preserve interrupt when catchable; abandoned claim handled without fabricated success | isolated interruption tests plus process termination test |
| Migration | old rows load, new constraints hold, safe null/backfill semantics | real PostgreSQL upgrade and fresh-schema tests |

Acceptance must assert **both** inbox outcome and scheduler instruction state, not merely exception types or invocation counts. Do not call an administrative retained task an infinite business retry; conversely do not hide malformed-task infinite scheduling behind a claim-count assertion. Full `mvn verify` remains necessary; existing 80 passing tests do not replace these Phase 4 cases.

## 16. Engineering decision matrix and change conditions

This matrix consolidates the major questions. Each row states the problem/current behavior, alternatives, recommended choice with advantages/disadvantages, failure cases/tests and conditions for changing the choice. All choices are recommendations for Sol.

| ID / problem and current behavior | Options and recommended choice / reasoning | Advantages / disadvantages | Failure scenarios and required tests | When to change |
|---|---|---|---|---|
| M1 Ownership: scheduler times, inbox counts; neither bounds | scheduler-only, dual maxima, custom poller, or **inbox authority + supported engine adapter** | durable business semantics / extra handoff logic | no-claim failures, revival, wrong early removal; ownership cases in §15 | independent workload requirement or proven inability of supported hooks to express outcomes |
| M2 Accounting: increment committed claim, no max | count starts, HTTP attempts, caught failures, or **committed reservations including crashes** | hard persisted bound / some reservations never reach HTTP | commit ambiguity, final crashed reservation, parallel claims; limits 1/N | requirement is explicitly for completed calls, accepting that crashes cannot be counted exactly |
| M3 Classification: provider errors flattened; rejection ignored | six categories alone, broad hierarchy, or **six plus CONFIGURATION and explicit control outcomes** | useful diagnostics without generic framework / gateway and SPI changes | missing order, SQL integrity, rate limit/auth, stale owner; category tests | actual incidents require a new policy action rather than just another safe code |
| M4 Backoff: fixed five minutes | fixed, native exponential, full/equal jitter; **capped exponential equal jitter, persisted due** | spreading and stable recovery plan / new due field and adapter | early revival, repeated callback resampling, overflow; deterministic + engine tests | measured provider limits/merchant recovery objectives require different settings |
| M5 Terminal handoff: DEAD enum only | removal-first callback, atomic custom scheduler SQL, or **application DEAD commit then supported removal** | retains evidence/no lost work / terminal task can linger during failure | terminal persistence/removal errors, commit uncertainty; PostgreSQL restart tests | a supported API proves same-transaction lifecycle semantics needed and tested; not by assumption |
| M6 Validation: 404/mismatch REJECTED become IGNORED | keep all ignored, retry all, or **DEAD genuine invalid accepted work; preserve pending/unsupported ignore** | operationally visible / changes current status contract/tests | wrong key/mode404, temporary merchant readiness; semantic tests | Sol deliberately chooses audit-only rejection and operational tooling still finds those rows |
| M7 Diagnostics: PROCESSING_FAILED, cleared on claim | raw exception text, history table, or **allowlisted latest structured failure** | safer useful operation / no per-attempt history | sensitive SQL/merchant exceptions and log chains; persistence/log tests | compliance/debugging requires audited attempt history with explicit retention |
| M8 Recovery: PROCESSING reclaims permitted | disallow reclaim, refund interrupted count, or **fenced recovery with preclaim budget/due checks** | restart progress with finite admission / may revoke a live falsely suspected worker | dead heartbeat, stale final write, abandoned final reservation; coordinated/process tests | a different explicit ownership/liveness requirement justifies an alternative protocol |
| M9 Replay: enum allows DEAD→PENDING, no API | public auto replay, raw UPDATE, or **defer replay implementation; document investigation** | controlled scope and audit integrity / operator tooling incomplete | duplicate provider delivery remains terminal; no hidden reset | actual operations need audited authorized replay and its atomic enqueue protocol |
| M10 Invalid targets/outage: no-row success, invalid UUID retries | silent delete, quarantine table, or **explicit retain/alert exception initially** | no unexplained instruction loss / not every scheduler loop is globally finite | orphan/invalid UUID and long DB outage tests | Sol requires all-task terminal quarantine; then approve minimal durable evidence before removal |
| M11 Rollout/configuration: no limits configured | silent resetting, per-row policy snapshot, or **consistent-node rollout and explicit existing-count treatment** | no fabricated history / backlog may terminalize sooner than expected | rows already above limit, old worker bypass; migration/rollout tests | independently evolving tenants/policies require persisted per-event policy versions |

No alternative is rejected because Kafka/Redis/MongoDB/JPA cannot support transactions or native queries. The present requirement is recoverable execution and merchant state in this PostgreSQL-based system. A reliable outbox plus another broker remains valid for future independently justified needs; it does not simplify the current retry semantics automatically.

## 17. Open approval questions and implementation boundary

The existing foundation is sufficient to design and test Phase 4 incrementally, but the proposal is **not an approved architecture**. The implemented Phase 3 status semantics, hard reservation-budget cost, malformed-task behavior and operational limits must be explicit choices, not accidental effects of a library default.

The only intended repository deliverable of this review is this Markdown file. Generated verification logs/reports/dependency trees are evidence, not application changes. Source preservation is checked against the pre-review SHA-256 inventory. No migration, version, test, scheduler setting or application implementation was modified, and Phase 5 was not started.

## RECOMMENDATIONS FOR SOL — FINAL DECISIONS REQUIRED

1. **Choose the authority for retry bounds.** Recommended: inbox committed reservations and terminal state; scheduler owns timing/recovery through supported hooks. Alternatives: scheduler-native maximum or independent dual limits. Evidence: worker claim SQL, default Tasks handler, source ExecutionOperations and dead-revival behavior. Consequences: inbox authority needs a small adapter and recovery guard; scheduler/dual authority can remove work on unrelated infrastructure counts. Do not approve stock removal-first exhaustion as durable DEAD handling.

2. **Approve the attempt definition and default maximum.** Recommended: eight total committed reservations, including initial attempt and crashed reservations, with no refunds or callback increments. Alternatives: completed-failure budget or a separate crash budget. Evidence: TX2 increments before HTTP and survives worker failure; current attempt tests. Consequences: hard cap may consume opportunities without HTTP; counting only reported failures cannot bound repeated crashes and is not exact-call accounting.

3. **Approve the final-interrupted-attempt rule.** Recommended: recovery at exhausted budget commits DEAD under lock, revokes the older generation and performs no extra Stripe call. Alternatives: one explicit extra recovery allowance or indefinite last-attempt recovery. Evidence: PROCESSING reclaim and stale-generation guards. Consequences: strict budget versus additional liveness; an extra allowance must be named/counted rather than hidden.

4. **Approve terminal versus ignored semantics.** Recommended: permanent accepted-work validation/missing Stripe resource and exhausted failures become visible DEAD; unsupported and expected pending outcomes remain IGNORED. Alternatives: retain current ignored rejection, or grace-retry some 404s. Evidence: current gateway 404 and worker REJECTED/mismatch paths all ignore. Consequences: recommended policy changes documented/tested status semantics; existing ignored rows need an explicit rollout policy, not silent relabeling.

5. **Choose temporary merchant-readiness signaling.** Recommended: distinguish bounded retryable readiness failure from permanent REJECTED, retaining safe reason codes. Alternative: treat all missing orders as permanent or all rejections as retryable. Evidence: sample service returns the same REJECTED for absent order and association mismatch. Consequences: a small SPI contract change versus either premature abandonment or wasted retries of known-invalid work.

6. **Approve classification and provider detail preservation.** Recommended: add CONFIGURATION and safe code/status/stage to existing categories; use disposition separately for pending/unsupported/stale/interruption. Alternatives: keep generic TRANSIENT_STRIPE/PROCESSING_FAILED or introduce a broader hierarchy. Evidence: gateway discards every non404 StripeException distinction. Consequences: useful privacy-aware operations versus less diagnosability or unnecessary abstraction. 401/403 must not silently become payment-invalid.

7. **Approve backoff and durable due-time policy.** Recommended: initial 30s, multiplier 2, cap 30m, equal jitter, configurable and persisted once per failure; supported dead revival reuses the due time or applies jittered recovery when no plan survived. Alternatives: fixed delay, native exponential, full jitter with minimum or immediate revival. Evidence: current default fixed five minutes, native handler has no cap/jitter, dead revival reschedules immediately. Consequences: added next_attempt_at, recovery hook and eligibility tests versus simpler but synchronized or inconsistent retry timing.

8. **Approve terminal persistence before cleanup.** Recommended: dedicated locked/generation-checked DEAD transaction, then normal completion or supported versioned removal; retry cleanup if persistence/removal is uncertain. Alternatives: stock exhaustion callback or broader atomic coupling. Evidence: MaxRetriesFailureHandler.stop precedes callback; worker TX3 and engine completion are separate. Consequences: terminal tasks may linger safely; removal-first can strand nonterminal inbox rows. Infrastructure retries may remain unbounded while terminal persistence is impossible.

9. **Approve diagnostic schema, logging and investigation scope.** Recommended: latest safe category/code/stage/failure time/due/dead time, no raw exception data, bounded read-only operational queries. Alternatives: last_error only, per-attempt history, dashboard. Evidence: current last_error truncation/clearing and scheduler default stack/message logging. Consequences: a forward starter migration and log-boundary tests versus weak diagnostics or larger retention/UI obligations. Decide whether provider request IDs add enough value to store.

10. **Choose malformed/orphan task policy.** Recommended initially: explicit retention/alert for malformed targets, preserve existing missing-row behavior only with an operational diagnostic, and state that business budgets do not make every scheduler invocation finite. Alternative: approve a minimal durable quarantine record then removal. Evidence: UUID parse precedes inbox load and missing inbox currently returns success. Consequences: manual repair burden versus extra durable schema; neither justifies silently dropping a task on a generic scheduler counter. Clarify whether Phase 4 acceptance requires all-task quarantine or only accepted-inbox boundedness.

11. **Decide replay and existing backlog treatment.** Recommended: no automatic/manual replay API in Phase 4; no count reset; consistent-node rollout with an explicit policy for rows already at/above the limit. Alternatives: audited new retry cycles with atomic re-enqueue, per-row policy snapshots or temporary grandfathering. Evidence: only generic DEAD→PENDING transition exists; no replay service and old worker ignores ceilings. Consequences: smaller safe scope versus extra authorization/audit/lifetime-count semantics; duplicate redelivery alone will not reopen DEAD.

12. **Approve the validation gate and claims.** Recommended: all applicable §15 PostgreSQL/engine cases, exact API characterization, clean full Maven verification and explicit OS-crash/hosted-CI/live-Stripe evidence labels. Alternatives: stage deployment before those results while retaining opt-in execution and documented limits. Evidence: fresh 80-pass baseline proves Phase 3 cases only. Consequences: stronger crash/terminal evidence requires real fault tests; no result should be called verified merely because a proposed test name appears in this review.

**Sol retains final architectural approval and authorization to implement. This review makes no Phase 4 implementation changes.**
