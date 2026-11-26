# Project takeover report

Historical takeover snapshot. Subsequent corrections and Phase 3 implementation are recorded in [the current validation report](PHASE-3-VALIDATION-REPORT.md); the decision and test counts below describe the pre-implementation state.

Audit date: 2026-11-14 (Asia/Calcutta). Scope: repository discovery and Phase 2.1 readiness, not Phase 3 implementation.

## Decision

**B. READY AFTER SMALL FIXES.** The database acceptance design is sound in the explicitly wired T06 fixture, and both T06 cases passed against real PostgreSQL. The full reactor is red because the staging task no longer throws. Before Phase 3 proceeds, restore safe staging, prove atomicity through the production Spring configuration, and make CI Docker configuration portable. No evidence calls for replacing PostgreSQL or db-scheduler.

The repository is at Phase 2 with partial, unverified Phase 3 code already present. README's description of Phase 3 as entirely roadmap work is incomplete. This audit preserves that code and proposes changes separately.

## Repository and Git baseline

- Working directory: `P:/Java backend Projects/Stripe Inbox for Spring Boot`.
- Branch: `master`; **unborn branch, no commits and therefore no commit SHA**. `git log -5 --oneline` fails with “does not have any commits yet”.
- `git remote -v`: no configured remotes. No hosted CI execution could be established.
- Initial `git status --short`: `.github/`, `.gitignore`, `CONTRIBUTING.md`, `README.md`, `docker-compose.yml`, `docs/`, `pom.xml`, `sample-checkout-app/`, and `starter/` are all untracked. No tracked baseline exists for a conventional diff.
- No repository `AGENTS.md` was found by recursive file discovery; no parent `AGENTS.md` was found immediately above the workspace.
- Existing source and documentation were preserved. This milestone adds only the four requested Markdown documents; Maven regenerated ignored `target/` artifacts.

## Actual structure and ownership

```text
pom.xml                         parent reactor, dependency/plugin management
starter/                        reusable jar: stripe-inbox-spring-boot-starter
  src/main/java/com/stripe/inbox/
    classification/             JSON envelope parsing, event/account allowlist
    config/                     properties, auto-configuration, bean conditions
    controller/                 bounded webhook HTTP ingress
    domain/                     provider identity, lifecycle, inbox model
    repository/                 explicit PostgreSQL persistence and claim SQL
    scheduler/                  stable one-time task identity and client factory
    service/                    transactional ingestion
    verification/               Stripe signature verification
    worker/                     partial processing/gateway/SPI implementation
  src/main/resources/
    db/migration/               V1 inbox, V2 scheduler, V3 nullable payload
    META-INF/spring/            Boot auto-configuration registration
  src/test/java/                nine test classes plus test helpers
sample-checkout-app/            merchant example jar, depends on starter
  src/main/java/com/stripe/sample/
    domain/                     Order and Entitlement records
    repository/                 order insert, entitlement UPSERT/query
    SampleCheckoutApplication.java
  src/main/resources/           application.yml, V100/V101 merchant migrations
  src/test/java/                three test classes plus PostgreSQL helper
docs/                           architecture, guarantees, failure modes, traceability,
                                when-not-to-use, ten ADRs, existing interview guide
.github/workflows/              Ubuntu Maven verification and separate T06 job step
docker-compose.yml              PostgreSQL 16-alpine, volume and health check
```

Starter owns inbox and scheduler persistence. The sample owns merchant orders and entitlements. Both contribute to `classpath:db/migration` in the sample. V101 adds payment/customer columns that the current Order model and repository do not yet use. No merchant fulfillment SPI implementation, browser-return controller, Checkout creation workflow, or reconciliation service exists.

## Actual dependency graph

`mvn dependency:tree --batch-mode -DoutputFile=target/takeover-dependency-tree.txt` completed successfully across the reactor. The following are resolved versions, not merely property declarations:

| Component | Declared/intended | Resolved or observed |
|---|---|---|
| Java | release 21 | compilation with Java 21; local Temurin 21.0.11 |
| Maven | no wrapper | local Maven 3.9.9 |
| Spring Boot | 3.3.5 | 3.3.5 |
| Spring Framework | Boot managed | 6.1.14 |
| Stripe Java | 26.1.0 | 26.1.0 |
| db-scheduler | 15.4.2 | 15.4.2 |
| PostgreSQL server | `postgres:16-alpine` | 16.14 in this test run; image tag is mutable |
| PostgreSQL JDBC | property 42.7.4 | 42.7.4 |
| Flyway core/PostgreSQL | property 10.18.2 | **10.10.0** |
| Testcontainers core/PostgreSQL/JUnit | BOM 1.20.3 | **1.19.8** |
| Jackson | Boot managed | 2.17.2 |
| HikariCP | Boot managed | 5.1.0 |
| JUnit Jupiter | Boot managed | 5.10.5 |
| Commons Codec | 1.17.1 | 1.17.1 |
| Compiler / Surefire | 3.13.0 / 3.5.1 | used in verification |

The root is not a child of `spring-boot-starter-parent`. Its `flyway.version` property does not override the imported Boot BOM's resolved management. Boot's BOM precedes the Testcontainers BOM, and the resolved Testcontainers versions are Boot's 1.19.8. A property name is not evidence of an effective pin. Do not upgrade incidentally; choose and document the intended graph first.

Database technology is PostgreSQL, with JdbcTemplate, Flyway, PostgreSQL `ON CONFLICT` and `RETURNING`. No MongoDB dependency or migration was found.

## Evidence classifications

“VERIFIED BY TEST” below means executed in this audit. Historical reports are separate evidence and cannot establish current behavior.

| Claim | Classification | Evidence and limits |
|---|---|---|
| Composite provider identity and platform normalization | VERIFIED BY TEST | `ProviderEventIdentityTest`, `StripeInboxRepositoryIntegrationTest`; V1 unique constraint |
| Concurrent duplicate insertion | VERIFIED BY TEST | repository concurrency test, PostgreSQL; bounded test, not universal throughput evidence |
| Session business identity and unique entitlement insert | VERIFIED BY TEST | `CheckoutEntitlementIdempotencyIntegrationTest`; repository operations, not integrated paid fulfillment |
| 256 KiB default, bounded body read | VERIFIED IN CODE; VERIFIED BY TEST for oversized request | controller/properties; `StripeWebhookControllerTest` has seven cases; exhaustive streaming/chunk boundary coverage not established |
| SDK signatures, rotation, tamper/stale rejection | VERIFIED BY TEST | eight `WebhookSignatureVerifierTest` cases; not comprehensive malformed-header/future-time coverage |
| JSON classification and unsupported-event auditing | VERIFIED BY TEST | classifier and ingestion test classes; broader envelope validation remains limited |
| Actual scheduler insert participates in a Spring transaction | VERIFIED BY TEST | T06 commit and rollback on raw/proxied DataSource fixture |
| HTTP path uses equivalent production transaction wiring | VERIFIED IN CODE; PARTIALLY IMPLEMENTED verification | annotated service and auto-config; no end-to-end production-wiring rollback test |
| Safe unfinished task handler | CONTRADICTED | one current test failure; static and auto-config placeholders return normally |
| Scheduler engine and real handler integration | VERIFIED IN CODE | `Scheduler.create(...).build().start()` and task delegate; disabled by default; no execution test |
| Authoritative Session retrieval outside transactions | PARTIALLY IMPLEMENTED | gateway retrieves via SDK and asserts no active transaction; no worker tests; outer transactions need handling |
| Merchant association, monotonic fulfillment, browser convergence | NOT IMPLEMENTED | SPI and projection exist, concrete sample service and workflow absent |
| Nullable retained payload | VERIFIED IN CODE | V3, model constructor, row mapper; migrations pass; purge round-trip/dedup test absent |
| Bounded retries, DEAD handling, redaction | NOT IMPLEMENTED | default scheduler retry has no application bound; enum presence is not a policy |
| Stale-worker protection | PARTIALLY IMPLEMENTED | generation increment and row lock present; unfenced retry update and no coordinated test |
| Reconciliation | NOT IMPLEMENTED | no bounded known-order recovery job |
| 43 passing tests | CONTRADICTED for current source | historical files said 43 passed; fresh run has 42 passed, one failed |
| Successful hosted CI / Stripe test-mode E2E / release readiness | UNKNOWN | no remote/CI evidence, no live Stripe verification |
| Benchmarks and broad supported-version range | DOCUMENTED ONLY | no reproducible benchmark or compatibility matrix found |

## Verification ledger

Commands ran on 2026-11-14. Initial sandboxed Maven attempts failed during BOM resolution with `Permission denied: getsockopt`; approved reruns resolved dependencies and ran Docker-backed tests. These initial attempts executed no tests.

`mvn clean verify --batch-mode` ended **BUILD FAILURE** at 11:12:03 +05:30:

| Module / class | Tests | Passed | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|---:|
| starter: EventClassifierTest | 5 | 5 | 0 | 0 | 0 |
| starter: StripeWebhookControllerTest | 7 | 7 | 0 | 0 | 0 |
| starter: InboxStatusTest | 2 | 2 | 0 | 0 | 0 |
| starter: ProviderEventIdentityTest | 3 | 3 | 0 | 0 | 0 |
| starter: FlywayMigrationIntegrationTest | 1 | 1 | 0 | 0 | 0 |
| starter: StripeInboxRepositoryIntegrationTest | 6 | 6 | 0 | 0 | 0 |
| starter: StripeInboxIngestionIntegrationTest | 3 | 3 | 0 | 0 | 0 |
| starter: T06AtomicRollbackIntegrationTest | 2 | 2 | 0 | 0 | 0 |
| starter: WebhookSignatureVerifierTest | 8 | 8 | 0 | 0 | 0 |
| sample: CheckoutEntitlementIdempotencyIntegrationTest | 3 | 3 | 0 | 0 | 0 |
| sample: SampleCheckoutAppStartupTest | 1 | 1 | 0 | 0 | 0 |
| sample: UnfinishedWorkerSafetyTest | 2 | 1 | 1 | 0 | 0 |
| **Total** | **43** | **42** | **1** | **0** | **0** |

Failure: `UnfinishedWorkerSafetyTest.taskDefinitionThrowsOnPrematureExecution`, line 35, “Expecting code to raise a throwable.” Starter packaged successfully; sample verification failed. Reports: `starter/target/surefire-reports/TEST-*.xml` and `sample-checkout-app/target/surefire-reports/TEST-*.xml`. These generated files can be replaced by the next clean build.

The previous reports inspected before this run contained 43 passing tests. Their mismatch with present source demonstrates why a fresh run was necessary. No current source was changed to make tests pass.

T06 uses the real SchedulerClient, a TransactionAwareDataSourceProxy, DataSourceTransactionManager and independent unmanaged PostgreSQL connections for assertions. It does not merely verify a mock invocation. However, it directly inserts/schedules under TransactionTemplate; it does not exercise the proxied production ingestion bean. `StripeInboxIngestionIntegrationTest` constructs its service with `new`, creates but does not use a transaction manager, and therefore does not establish the annotation's runtime behavior.

## Architectural inconsistencies and next gate

See [the hardening audit](PHASE-2.1-HARDENING-AUDIT.md) for file-level remediation. Main inconsistencies are the no-op handler versus ADR-008, misleading effective versions, Windows Docker settings in Ubuntu CI, overly broad guarantees/numbers, and a partially implemented worker without acceptance tests. V3 already fixes the original NOT NULL retention contradiction; no repeat schema rewrite is warranted.

Required next milestone: focused Phase 2.1 corrections and tests, then a clean full verification. Only after that gate passes, execute [the staged Phase 3 plan](PHASE-3-IMPLEMENTATION-PLAN.md).

Suggested commit title after reviewing the untracked baseline: `docs(audit): establish takeover evidence and phase 3 readiness gates`. No Git commit was created. Risks: uncommitted provenance, no hosted CI evidence, no live Stripe test, and no supported-range validation. Documentation added: this report, the hardening audit, implementation plan, and architecture master guide.
