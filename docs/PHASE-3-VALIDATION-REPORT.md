# Phase 2.1 corrections and Phase 3 validation

2026-11-14, Asia/Calcutta. **Phase 3 implemented and locally verified.** Initial engineering decision: B, bounded corrections followed by implementation. No fundamental defect required replacing PostgreSQL/db-scheduler. No commit was created: master remains unborn and the project remains untracked as at takeover.

## Readiness decision

T06 proved real scheduler transaction participation in its fixture. Missing production coverage was a bounded verification gap, resolved by invoking the actual proxied ingestion bean and querying PostgreSQL independently. The staging defect was a conditional execution risk: background execution was disabled by default, but normal placeholder return would remove staged work if another engine executed it. Both definitions now throw, and a running-engine test proves failed premature execution retains its task.

TransactionAwareDataSourceProxy now wraps only the enqueue client, preserving Boot's DataSource/transaction-manager setup. That client is primary when the execution Scheduler also implements SchedulerClient. Production tests prove commit, rollback after actual scheduler insertion and rollback on scheduler database failure.

## Milestone 2.1: acceptance and build corrections

Changed root pom.xml, both testcontainers.properties, starter auto-configuration, task definitions, ingestion service and signature verifier. Added ProductionIngestionAtomicityTest and StripeInboxAutoConfigurationTest; extended verifier and staging safety tests. Duplicate responses now use the persisted UUID; malformed header components reject safely; positive tolerance is required. Explicit execution without worker dependencies fails startup. Removed repository Windows pipe forcing. Made dependency declarations effective while preserving the existing resolved versions.

Initial targeted command: mvn verify --batch-mode -Dtest=ProductionIngestionAtomicityTest,UnfinishedWorkerSafetyTest -Dsurefire.failIfNoSpecifiedTests=false. Five executed, five passed, zero failures/errors/skips. Additional config and actual staging-engine cases are included in the final full run.

Decision: preserve single-database atomic acceptance; fail safe on unfinished work. Risk: hosted Ubuntu CI has not run here. Suggested commits: fix(ingestion): verify production atomicity and preserve staged work; build: use platform Docker detection and explicit effective versions. Next milestone was the real worker.

## Milestones 3.1–3.2: engine and lifecycle

Changed StripeInboxAutoConfiguration, StripeInboxTaskDefinitions, CheckoutEventProcessingService, InboxStatus, repository interface/JDBC implementation and their tests. Registered handler resolves inbox UUID; missing/terminal rows safely return. Engine waits for database initialization, uses unique instance names, and requires complete dependencies. Worker rejects ambient transactions, commits claims before retrieval and checks generation/state under lock before protected writes. Failed inbox completion rolls back merchant writes. Retry/error writes cannot regress a newer generation. Attempts count successful claims, including recovery claims.

Added SchedulerActivationIntegrationTest and lifecycle cases in CheckoutProcessingIntegrationTest. Real engines prove failure retention/rescheduling, revival from persistent dead-worker state and terminal replay across restart. A latch-controlled stale attempt cannot overwrite a newer completed outcome. Test fixtures now close Spring contexts and stop engines before container shutdown.

The targeted worker/activation run passed all 23 cases at that point, with zero failures/errors/skips. Development runs first exposed and corrected test setup errors involving scheduler cleanup, its minimum heartbeat limit, mock activation and exception restubbing. No application assertion was suppressed. The final run contains additional browser HTTP coverage.

Decision: scheduler owns execution/recovery; generation checks protect this mutable ownership protocol without a claim of universal fencing superiority. Risk: restart is real scheduler stop/start in one JVM with modeled durable dead-worker state, not an OS process kill. Suggested commit: feat(worker): add recoverable scheduler-driven checkout processing. Next milestone was the SDK adapter and merchant transaction.

## Milestone 3.3: authoritative retrieval

Changed StripeCheckoutSessionGateway, StripeCheckoutSessionView and exception/SPI documentation. Added client_reference_id projection and explicit per-request 5-second connection/15-second read timeouts with zero internal network retries. HTTP 404 is an ignored missing resource; network, rate-limit, server and repairable credential/permission failures remain recoverable. Stored errors use fixed codes. Raw SDK response exceptions are not attached to wrapper exceptions logged by the scheduler.

StripeCheckoutSessionGatewayTest: four executed, four passed, zero failures/errors/skips. Tests use official Session models with a typed retrieval seam, not live credentials. Worker callbacks assert no active database transaction during retrieval; ambient transaction entry rejects before any claim or network call.

Risk: no live Stripe E2E was performed. See OBSERVED-STRIPE-BEHAVIOR for official guidance versus fixture evidence. Suggested commit: feat(worker): retrieve authoritative checkout state outside transactions. Next milestone was shared fulfillment.

## Milestones 3.4–3.6: shared merchant fulfillment

Changed sample Order and SampleCheckoutRepository; added CheckoutFulfillmentService, CheckoutReturnService, CheckoutReturnController and forward-only V102 migration for mode/token digest. Existing V1–V3 and V100/V101 were preserved.

The shared service validates stored Session/order association, both references, expected customer, mode, amount/currency and Session/payment status. Webhook joins TX3; browser/future reconciliation invoke the same transactional merchant operation. PostgreSQL entitlement uniqueness is the business authority. Order locking and monotonic fulfillment prevent regression. Entitlement/order/inbox outcome are atomic; no remote call runs inside that transaction.

Optional browser POST accepts an order-bound random capability. Trusted server-side issuance stores only its SHA-256 digest. The Session ID comes from the stored order, not browser query input. Invalid/other-order tokens reject before retrieval. No public issuance endpoint was added.

Final CheckoutProcessingIntegrationTest has 23 passing cases: payment states, distinct event IDs, duplicate execution, transient recovery, validation mismatches, outcome rollback, concurrent browser/webhook convergence, HTTP capability authorization, free-order policy, stale attempts and real scheduler recovery/restart. Zero failures/errors/skips.

Risks: fixed one-time PRO_MEMBERSHIP contract requires a Stripe customer; guest/subscription fulfillment and Checkout creation are absent. Unpaid async failure grants nothing and leaves a pending order; it cannot regress a fulfilled order. Capability tokens are reusable, rotatable and have no expiry in this sample. Suggested commit: feat(sample): converge checkout fulfillment across webhook and authorized return. Next milestone: Phase 4.

## Final clean verification

mvn clean verify --batch-mode completed **BUILD SUCCESS** on 2026-11-14 at 14:37:27 +05:30. Java 21.0.11, Maven 3.9.9, Docker Desktop, real PostgreSQL 16.14 through Testcontainers. No active Stripe credentials were used.

| Suite | Executed | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|---:|
| Starter, all 11 classes | 45 | 45 | 0 | 0 | 0 |
| CheckoutProcessingIntegrationTest | 23 | 23 | 0 | 0 | 0 |
| ProductionIngestionAtomicityTest | 3 | 3 | 0 | 0 | 0 |
| CheckoutEntitlementIdempotencyIntegrationTest | 3 | 3 | 0 | 0 | 0 |
| SampleCheckoutAppStartupTest | 1 | 1 | 0 | 0 | 0 |
| SchedulerActivationIntegrationTest | 1 | 1 | 0 | 0 | 0 |
| UnfinishedWorkerSafetyTest | 4 | 4 | 0 | 0 | 0 |
| **Total** | **80** | **80** | **0** | **0** | **0** |

Raw evidence: ignored root phase3-verification.log and both modules' target/surefire-reports/TEST-*.xml. An earlier full run passed 79 cases; the final run includes actual staging retention and improved fixture cleanup. Historical 43/42/1 takeover results are not current build state.

mvn dependency:tree --batch-mode -DoutputFile=target/phase3-dependency-tree.txt also passed after final verification. Effective graph remains Boot 3.3.5, Stripe 26.1.0, db-scheduler 15.4.2, PostgreSQL JDBC 42.7.4, Flyway 10.10.0 and Testcontainers 1.19.8. The generated module trees are replaceable by clean builds. No broad upgrade or expanded compatibility claim was made.

## Documentation and next milestone

Updated README, ARCHITECTURE, GUARANTEES, FAILURE-MODES, CLAIMS-TO-TESTS, WHEN-NOT-TO-USE and relevant ADRs. Added ADR-011, OBSERVED-STRIPE-BEHAVIOR, this report and Phase 3 interview defence. Historical takeover/audit/plan/master-guide documents link here for current state.

Next: **Phase 4 bounded retries and terminal failure operations**. Characterize scheduler counting; implement backoff, maximum attempts, durable DEAD before task removal, terminal-persistence failure/restart tests and safe operator replay/visibility. Current default retries are unbounded every five minutes. Reconciliation, live Stripe E2E, hosted Linux CI, OS crash testing, external-effect protocols and independent review remain separate work. This is not a production-readiness claim.
