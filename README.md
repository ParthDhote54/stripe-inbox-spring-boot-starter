# Stripe Inbox Spring Boot Starter

Durable Stripe event acceptance and recoverable Checkout fulfillment for Spring Boot.

A merchant may receive the same event repeatedly, receive different events for one Checkout Session, or crash after acknowledging receipt. This starter commits an inbox identity and a db-scheduler instruction in one PostgreSQL transaction before acknowledging a supported event. A worker later retrieves authoritative Checkout state and invokes merchant database fulfillment.

A simple idempotent synchronous handler can be enough for short operations. This project targets workflows that need independently recoverable processing and operational history. It is an independent project with no Stripe endorsement.

## Verified results

First-deployment release validation passed for revision [`5d4aa0f`](https://github.com/ParthDhote54/stripe-inbox-spring-boot-starter/commit/5d4aa0f4dfcc62476bfb6822ac50e550a0363212).

| Check | Result |
|---|---|
| Hosted Ubuntu CI | 118 Maven tests passed, including all seven Phase 5 ownership cases with actual Linux process suspension and resumption. Both standalone T06 rollback tests passed. |
| Stripe sandbox over HTTPS | The original `checkout.session.completed` event and a targeted resend arrived at the same registered endpoint. Both returned HTTP 200. PostgreSQL showed one completed inbox row, one processing attempt, one paid and fulfilled order, one entitlement, and zero scheduler tasks. |
| Delayed payments | The sandbox ACH success case granted one entitlement after payment succeeded. The closed-account failure case granted zero. |
| First-deployment recovery | An isolated rehearsal verified that intake stayed durable with workers stopped and that restarting the same build recovered queued work and preserved a future retry deadline. |

[Hosted CI run](https://github.com/ParthDhote54/stripe-inbox-spring-boot-starter/actions/runs/46022971188) · [Sandbox runbook](docs/STRIPE-SANDBOX-E2E.md) · [Release validation guide](docs/RELEASE-VALIDATION.md)

## Current implementation

- Composite provider identity `(stripe_account_id, livemode, stripe_event_id)` enforced by PostgreSQL uniqueness and conflict handling.
- Bounded 256 KiB webhook ingestion, official SDK signature verification and secret rotation.
- Unsupported event/account audit without execution; duplicates skip enqueue and return the stored inbox identity.
- Real db-scheduler worker with short claim/fulfillment transactions and no database transaction around Stripe retrieval.
- Shared sample CheckoutFulfillmentService validating merchant order association, references/metadata, customer, mode, amount, currency and payment state.
- Database entitlement uniqueness by Checkout Session, transactional order/inbox completion and safe terminal replay.
- Optional capability-authorized browser return path converging on the same business operation.
- Real PostgreSQL tests for production atomicity, payment states, rollback, concurrent triggers, stale attempts and scheduler recovery/restart.

Phase 4 adds bounded reservations, durable jittered retry scheduling and terminal DEAD outcomes. Defaults are eight total committed reservations, 30-second initial delay, multiplier 2 and 30-minute cap with equal jitter. Task cleanup or infrastructure/corrupt-target retention can retry indefinitely without admitting extra business work. Execution remains opt-in. Real child-JVM termination and restart tests cover selected recovery boundaries. Missed-webhook reconciliation remains future work. The current recovery path starts from an accepted event and its persisted task.

## Architecture

```mermaid
flowchart LR
    A[Stripe webhook] --> B[Verify and classify]
    B --> C[TX1 inbox plus task]
    C --> D[Acknowledge commit]
    C --> E[db-scheduler worker]
    E --> F[TX2 claim and commit]
    F --> G[Stripe retrieval outside transaction]
    G --> H[TX3 validate order, UPSERT entitlement, complete inbox]
    I[Authorized browser return] --> G
```

Provider-event identity differs from business identity. A unique entitlement row proves at most one database row per Session, not exactly-once execution or external effects. Remote effects need their own idempotency or an outbox.

## Local verification

Requires Java 21, Maven and a running Docker environment for Testcontainers.

```shell
mvn clean verify --batch-mode
mvn test -pl starter -Dtest=T06AtomicRollbackIntegrationTest
mvn dependency:tree
```

Tests start their own PostgreSQL containers. They use platform detection rather than repository-level Windows pipe overrides. The hosted Ubuntu workflow also runs the PostgreSQL-backed suite and the standalone atomic rollback check.

For a local application database:

```shell
docker compose up -d
mvn -pl sample-checkout-app -am -DskipTests package
java -jar sample-checkout-app/target/sample-checkout-app-0.1.0-SNAPSHOT.jar
```

Supply STRIPE_WEBHOOK_SECRET for real webhook verification. The sample's default signing secret and database credentials are local development values. Boot starts in ingestion-only mode. To execute work, set `stripe.inbox.stripe-api-key` from a secret environment variable and `stripe.inbox.scheduler-execution-enabled=true` after integrating the merchant contract. Never commit API keys.

The sample expects an existing order with a stored Checkout Session ID, amount/currency/mode and expected customer. Set the internal order UUID as both Checkout `client_reference_id` and `metadata.order_id` from trusted server-side code. It grants a fixed PRO_MEMBERSHIP entitlement for validated paid, complete Sessions. Zero-cost complete Sessions with no_payment_required are allowed only for zero expected amount. Guest Checkout and subscription lifecycle are outside this sample contract. No Checkout creation UI/API is included.

Optional browser integration: call CheckoutReturnService.issueToken(orderId) from trusted checkout creation, securely deliver that capability to its owner, then enable `sample.checkout.return-enabled=true`. POST `/checkout/orders/{orderId}/return` with `X-Checkout-Return-Token`. The endpoint retrieves the stored Session ID; a browser Session query parameter is never trusted. Tokens can be rotated by reissuance and currently have no expiry. There is no public token issuance endpoint.

## Effective baseline

| Component | Version |
|---|---|
| Java | 21 |
| Spring Boot / Spring Framework | 3.3.5 / 6.1.14 |
| Stripe Java | 26.1.0 |
| db-scheduler | 15.4.2 |
| PostgreSQL | tested major 16; image postgres:16-alpine |
| PostgreSQL JDBC | 42.7.4 |
| Flyway core / PostgreSQL | 10.10.0 |
| Testcontainers | 1.19.8 |

The version corrections preserve the previously resolved graph; they are not dependency upgrades. The validation evidence covers the versions listed here. Wider compatibility and ongoing dependency security require separate assessment.

## Configuration

| Property | Default |
|---|---|
| stripe.inbox.enabled | true |
| stripe.inbox.webhook-path | /stripe/webhook |
| stripe.inbox.webhook-secrets | empty list |
| stripe.inbox.max-payload-size-bytes | 262144 |
| stripe.inbox.signature-tolerance-seconds | 300; must be positive |
| stripe.inbox.scheduler-execution-enabled | false |
| stripe.inbox.scheduler-polling-interval-seconds | 10; must be positive when executing |
| stripe.inbox.stripe-api-key | unset |
| stripe.inbox.retry.max-attempts | 8 total committed reservations, including initial |
| stripe.inbox.retry.initial-delay | 30s |
| stripe.inbox.retry.max-delay | 30m |
| stripe.inbox.retry.multiplier | 2; equal jitter is always applied |
| sample.checkout.return-enabled | false |

The API adapter uses per-request credentials, 5-second connect/15-second read timeouts and zero internal network retries. Signature timestamp age checking is distinct from persistent event deduplication.

## Engineering evidence

[Phase 5 ownership and recovery](docs/PHASE-5-OWNERSHIP-REVIEW.md) records live worker takeover tests and the recovery callback ownership check.

[Release validation](docs/RELEASE-VALIDATION.md) covers revision-specific CI evidence and the rollout rehearsal. [Stripe sandbox E2E](docs/STRIPE-SANDBOX-E2E.md) covers a real test payment and duplicate delivery.

[Phase 4 acceptance report](docs/SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md), [retry decisions](docs/PHASE-4-DESIGN-DECISIONS.md), [upgrade and operations](docs/PHASE-4-OPERATIONS.md), [architecture](docs/ARCHITECTURE.md), [guarantees](docs/GUARANTEES.md), [failure modes](docs/FAILURE-MODES.md), [claims to tests](docs/CLAIMS-TO-TESTS.md), [Stripe evidence](docs/OBSERVED-STRIPE-BEHAVIOR.md), [ADR-012](docs/adr/ADR-012-bounded-retries-and-terminal-handoff.md), [Phase 5 ownership review](docs/PHASE-5-OWNERSHIP-REVIEW.md), [when not to use](docs/WHEN-NOT-TO-USE.md), [contributing](CONTRIBUTING.md).

Before upgrading an existing merchant database, follow the migration instructions. The sample shares Flyway history with merchant V100+ migrations, so introducing starter V4 requires explicitly reviewed `spring.flyway.out-of-order=true`. The sample config enables that policy; the library does not change the consumer's Flyway configuration. Do not reset existing attempt counts or run mixed bounded/unbounded workers.
