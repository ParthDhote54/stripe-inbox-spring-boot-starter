# Phase 2.1 hardening audit

Historical audit snapshot. Acceptance corrections and Phase 3 implementation have since landed in the working tree; see [current results](PHASE-3-VALIDATION-REPORT.md). Findings below preserve the original evidence rather than claiming all remain unresolved.

2026-11-14. Decision: **B. READY AFTER SMALL FIXES**. This is an audit, not a claim that the fixes below have landed. Source files and existing documentation remain unchanged. Fresh verification: 43 tests, 42 passed, one failure, zero errors/skips. See [takeover evidence](https://github.com/ParthDhote54/stripe-inbox-spring-boot-starter/blob/5d4aa0f4dfcc62476bfb6822ac50e550a0363212/docs/PROJECT-TAKEOVER-REPORT.md).

## H1 — Payload retention contradiction

**VERIFIED IN CODE: original contradiction corrected; retention behavior only partially verified.** `starter/src/main/resources/db/migration/V3__make_payload_nullable_add_purged_at.sql` drops V1's NOT NULL and adds `payload_purged_at`. `StripeInboxEvent` accepts nullable persisted payload, factories reject null new payloads, and `JdbcStripeInboxRepository` maps the purge timestamp. Fresh PostgreSQL migration tests pass.

Impact: the schema now permits the intended purge, but no purge job or terminal-state enforcement exists. The public constructor/insert path can still admit null payloads; factory checks are not a database invariant. The insert statement does not round-trip a supplied purge timestamp.

Correction: preserve V1/V3; before implementing retention, define eligibility and add forward-only constraints if required. Update stale migration listings in `docs/ARCHITECTURE.md` and ADR-009. Add a test that purges a terminal payload, reloads it and its digest/timestamp, then redelivers and proves the same provider identity remains deduplicated. Add a V2-to-V3 upgrade test preserving existing rows.

**Phase 3 blocker: no** for retention itself, provided workers use stored resource identity rather than relying on retained JSON. Retention job remains deferred.

## H2 — Signature and replay descriptions

**PARTIALLY IMPLEMENTED / CONTRADICTED documentation.** Properties correctly warn that tolerance is not complete replay prevention. The older interview guide still describes historical replay prevention and symmetric timestamp freshness too broadly. The exact [Stripe Java 26.1.0 verifier](https://raw.githubusercontent.com/stripe/stripe-java/v26.1.0/src/main/java/com/stripe/net/Webhook.java) rejects old timestamps when tolerance is positive; it does not reject future timestamps on the same basis. Non-positive tolerance disables that age check. Its timestamp parsing can also throw unchecked parsing/index exceptions for malformed components.

`WebhookSignatureVerifier` catches SignatureVerificationException only; the controller catches the same type. The eight tests pass, but `t=not-a-number` and incomplete `t`/`v1` components are not covered. A UTF-8 string is verified, not an arbitrary byte-preserving transport abstraction; avoid claims broader than valid UTF-8 Stripe JSON.

Correction: in `verification/WebhookSignatureVerifier.java`, normalize expected header-format exceptions into a controlled rejection without hiding unrelated faults. Validate positive tolerance in `config/StripeInboxProperties.java`. Update `docs/interview-defence/PHASE-1-2-ARCHITECTURE-DEFENCE.md`, README and guarantees to separate signature authentication/age checks from persisted identity deduplication. Test malformed numeric/components, exact tolerance boundary, future timestamps as pinned SDK behavior, rotation and repeated delivery.

Impact: an attacker can currently turn some malformed headers into 500 responses; signature verification alone never establishes business idempotency. **Phase 3 blocker: small ingress hardening fix**, not an architectural redesign.

## H3 — Scheduler execution and staging safety

**VERIFIED IN CODE**: supported Scheduler engine, registered OneTimeTask delegate, stable inbox UUID task identity, opt-in execution, no custom scheduled_tasks polling loop.

**CONTRADICTED safety guarantee**: both `scheduler/StripeInboxTaskDefinitions.PROCESS_EVENT_TASK` and auto-config's no-worker task return normally. `UnfinishedWorkerSafetyTest.taskDefinitionThrowsOnPrematureExecution` fails in the current run. ADR-008 explicitly requires throwing before a worker exists. The internal scheduler is conditional on a processing service, so this is not proof of default background consumption. It is a demonstrated unsafe task definition if registered/executed by another Scheduler.

Exact 15.4.2 `OneTimeTask.execute` invokes executeOnce then returns `CompletionHandler.OnCompleteRemove`. A normal placeholder return means success and removal when the engine applies completion. Logging does not preserve the task.

Correction: make both staging definitions fail explicitly; retain disabled default and add a configuration error when execution is requested without complete worker dependencies. Affected files: `StripeInboxTaskDefinitions.java`, `StripeInboxAutoConfiguration.java`, `UnfinishedWorkerSafetyTest.java`, ADR-008 and claims-to-tests. Tests must cover the actual auto-config bean, both opt-in dependency states, and a running scheduler retaining/rescheduling a prematurely invoked task. Do not weaken the failing test to accept a no-op.

**Phase 3 blocker: yes**, bounded correction.

## H4 — Scheduler schema and indexes

**VERIFIED IN CODE and migration/scheduling tests.** GitHub tag `v15.4.2` resolves to `ab9801c1f7f916d408e52a815a720a31622a1d8c`. Read-only retrieval of its [PostgreSQL DDL](https://github.com/kagkarlsson/db-scheduler/blob/ab9801c1f7f916d408e52a815a720a31622a1d8c/db-scheduler/src/test/resources/postgresql_tables.sql) confirms V2's columns, nullability, primary key, execution-time index, heartbeat index and descending-priority index match. The V2 provenance comment's `postgresql.sql` filename is imprecise; actual upstream file is `postgresql_tables.sql` under test resources.

Correction: improve provenance comment/documentation; do not rewrite table layout. Add explicit index/catalog assertions and a real claim/execution/completion test before worker activation. Priority is present but not enabled in current client/engine builders; no priority feature claim is warranted.

**Phase 3 blocker: no schema defect found**. Full engine behavior remains a Phase 3 acceptance requirement.

## H5 — Exactly-once wording

**CONTRADICTED documentation.** ADR-004 says fulfillment occurs exactly once; GUARANTEES suggests idempotency produces exactly-once external effects. README correctly disclaims exactly-once delivery elsewhere but mixes that with “at-least-once durable acceptance”.

Correction: edit README, `docs/GUARANTEES.md`, ADR-004 and the older defence guide. Say: successful commit durably records acceptance under database durability assumptions; provider identity is unique; sample entitlement has at most one row per Checkout Session; execution may repeat. External effects require downstream idempotency or an outbox. Tests should map duplicate event delivery separately from multiple event IDs for one business identity. Existing repository tests prove row uniqueness, not external effect uniqueness.

**Phase 3 blocker: documentation gate**, no database rewrite.

## H6 — Technology comparisons

**DOCUMENTED ONLY / unsupported generalizations.** ADR-001 discusses Redis in terms of SQL tables/collections and makes unmeasured cross-collection latency claims about MongoDB. It also describes the atomic transaction as a single round-trip, although the code executes separate insert and schedule operations. The older defence guide adds unsupported comparative costs and categorical Quartz judgments. No literal JPA-cannot-native-SQL claim was found.

Correction: revise ADR-001 and the older guide around the actual requirement: inbox and scheduler state share a PostgreSQL transaction; a separate Redis/Kafka write needs a recovery protocol such as an outbox. Redis has transactions, MongoDB supports multi-document transactions, and JPA can execute native SQL. These facts do not establish atomic participation with this PostgreSQL inbox. JdbcTemplate fits explicit conflict/claim SQL; it is not the only capable persistence API. No replacement technology is justified by this audit.

Tests: retain T06; architecture comparisons need evidence or careful scope, not invented comparative tests. **Phase 3 blocker: documentation gate only**.

## H7 — Unsupported numbers

**DOCUMENTED ONLY**, no benchmark harness/results found. README claims tens to hundreds of requests/second; GUARANTEES says hundreds; WHEN-NOT-TO-USE gives a 2,000 events/second boundary; the older defence guide states <25 ms and ~5–15 ms costs. Worker comments add 50–500 ms and retry-count assumptions without measurement/configuration evidence.

Correction: remove performance promises from README, GUARANTEES, WHEN-NOT-TO-USE, the older defence guide and worker Javadocs. Keep configuration quantities such as 256 KiB and polling intervals, clearly labeled as settings. If future capacity claims are needed, document hardware, versions, dataset, concurrency, methodology and raw results. **Phase 3 blocker: claim hygiene gate; no benchmarking required to begin implementation**.

## H8 — Versions and support

**CONTRADICTED declared versus effective versions; supported range UNKNOWN.** Resolved Flyway is 10.10.0, not the unused 10.18.2 property; Testcontainers is 1.19.8 despite the 1.20.3 BOM. PostgreSQL 14+ in WHEN-NOT-TO-USE conflicts with ADR-001's 16+ and the sole tested major, 16. Only Java 21/Boot 3.3.5/Stripe 26.1.0/db-scheduler 15.4.2 has current local compilation/test evidence, and the reactor still fails one test.

Correction: select the intended effective versions before changing dependencyManagement or import order. Document resolved versions and limit compatibility statements to tested combinations. Add an explicit supported matrix only after its checks run. Do not equate pinned versions with current security maintenance status; vulnerability/current production baseline review was not performed here. Affected files: root POM, README version table, WHEN-NOT-TO-USE and compatibility documentation. Verification: dependency tree/effective POM, compile, full PostgreSQL tests, then compatibility jobs for any expanded range.

**Phase 3 blocker: baseline documentation and build reproducibility fixes**; no forced dependency upgrade.

## Additional acceptance-boundary findings

### A1 — Production Spring transaction wiring has a coverage gap

**VERIFIED BY TEST for T06 fixture; UNKNOWN for complete production rollback path.** T06's separate unmanaged connections correctly prove commit/rollback with an actual SchedulerClient. But the ingestion integration test constructs its service directly, bypassing @Transactional. Startup tests establish bean creation, not atomic request processing.

Correction: add a Spring Boot/PostgreSQL test invoking the actual proxied ingestion bean, inject failure after actual task scheduling but before transaction completion, and independently assert neither row survives. Also cover scheduler-insert failure after inbox insert. Check DataSource/transaction-manager identity with auto-config's @Primary proxy and common custom DataSource setups. Affected files: service integration tests, auto-config tests; change bean wiring only if evidence requires it. **Blocker: yes, acceptance gate verification gap**.

### A2 — Linux CI is configured with a Windows Docker pipe

**VERIFIED IN CODE; hosted result UNKNOWN.** Root Surefire sets DOCKER_HOST and docker.host to a Windows npipe, and both test resource files repeat it. Workflow uses ubuntu-latest. Local Windows success does not validate that workflow.

Correction: remove global Windows forcing and use Testcontainers platform detection or a Windows-only profile. Affected files: root POM and both testcontainers.properties; verify on Windows and Ubuntu. **Blocker: reproducibility gate**. Do not report observed hosted failure without a hosted run.

### A3 — Partial worker must remain gated

**PARTIALLY IMPLEMENTED**, with no worker acceptance tests. `CheckoutEventProcessingService` can claim PROCESSING again without expiry/ownership evidence. TX3 checks generation under lock, but `markRetryingBestEffort` has no generation condition; a stale worker can mutate another attempt's state. Boolean completion results are ignored. Permanent-error recording catches and logs database errors then returns, allowing successful task completion without a persisted terminal result. 401/403 become IGNORED although fixing configuration may recover them. REQUIRES_NEW templates do not prevent an outer transaction from resuming around the Stripe call; gateway assertion then fails.

Async-failure handling calls a generic fulfillment SPI without an explicit failure operation, ignores its return value, and marks the event ignored. Session status, merchant association and amount/currency validation are not implemented in the sample. Projection lacks client_reference_id. Fixed scheduler name is unsuitable as a unique node identity.

Correction: follow the separately staged [Phase 3 plan](https://github.com/ParthDhote54/stripe-inbox-spring-boot-starter/blob/5d4aa0f4dfcc62476bfb6822ac50e550a0363212/docs/PHASE-3-IMPLEMENTATION-PLAN.md), retain execution disabled, and do not present the worker as safe or complete. These are **worker activation blockers**, not evidence that the Phase 2 insert/schedule transaction needs replacing.

### A4 — Duplicate responses expose a generated, unpersisted inbox UUID

**VERIFIED IN CODE.** Ingestion constructs a new event before detecting conflict and returns that new UUID for duplicates, including ignored duplicates. It does not identify the stored row.

Correction: on duplicate, resolve the persisted provider identity or omit inboxId from duplicate responses with a documented contract. Add supported/ignored duplicate response identity tests. Affected files: ingestion service/results/controller tests. **Blocker: small API correctness fix**.

## Exit criteria and change discipline

1. Preserve the untracked source baseline; no bulk reset or speculative rewrite.
2. Correct staging and add production-wiring transaction tests; retain T06's independent-connection assertions.
3. Normalize malformed signature input, repair duplicate response identity, and make Docker test setup portable.
4. Correct effective-version and guarantee/benchmark documentation; preserve V3 and verified V2 schema.
5. Run full `mvn clean verify --batch-mode`; require zero failures/errors/skips and execute Ubuntu CI before calling that platform verified.

No fixes were applied during this audit. Proposed next commit after the documentation milestone: `fix(ingestion): restore staging safety and verify production atomicity`, with smaller separate CI/docs changes where useful. Phase 3 stays gated until exit criteria relevant to acceptance are satisfied.
