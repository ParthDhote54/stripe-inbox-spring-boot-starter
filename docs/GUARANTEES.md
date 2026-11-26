# Guarantees and limits

Claims apply under PostgreSQL durability and a merchant SPI using the same DataSource and transaction manager. See [claims to tests](CLAIMS-TO-TESTS.md), the [Phase 4 acceptance report](SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md) and the [Phase 5 ownership review](PHASE-5-OWNERSHIP-REVIEW.md).

| Guarantee | Mechanism and scope |
|---|---|
| Durable acceptance after commit | TX1 inserts inbox and scheduled instruction together; commit precedes acknowledgement |
| Provider-event deduplication | non-null account/mode/event composite UNIQUE and ON CONFLICT DO NOTHING |
| Unsupported-event auditing | ignored inbox audit, no task; Connect fulfillment is unsupported |
| At most one entitlement row per Checkout Session | PostgreSQL business UNIQUE plus UPSERT, distinct from provider identity |
| Transactional database fulfillment | merchant entitlement/order writes and inbox outcome share TX3; failed completion rolls everything back |
| No transaction held for Stripe retrieval | worker rejects ambient transactions; adapter asserts the same boundary |
| Recoverable execution under scheduler redelivery | short claims, generation checks, persistent task, terminal replay and dead-execution revival |
| Stale callback cannot create recovery due for a newer pick | recovery checks the captured scheduler version while holding both row locks through the due commit |
| Safe merchant association | sample validates stored Session/order, reference/metadata, mode, customer, currency, amount and payment state |
| Browser convergence | capability-authorized stored order retrieval invokes the same fulfillment operation |

Signature verification authenticates signed valid UTF-8 JSON according to SDK 26.1.0 behavior. Positive age tolerance rejects old timestamps; it is not complete replay prevention or a symmetric future-clock check. Persistent event identity handles repeated events. Malformed signature header components are controlled rejections. The 256 KiB bounded body read limits buffering; it is not complete denial-of-service protection.

Execution can repeat. Neither the unique entitlement row nor generation checking guarantees exactly-once external side effects. Use downstream idempotency or a transactional outbox for remote effects. No network effects are part of sample TX3.

Accepted-inbox processing admits at most the configured number of committed reservations (default eight, initial included), under a consistent bounded-worker deployment. Crash after a committed claim consumes that reservation. Terminal outcomes commit before task removal; uncertain persistence/cleanup retains work. Persisted due times guard admission even after early recovery. Latest diagnostics contain allowlisted codes, not raw exception text. Infrastructure retries and malformed/orphan task retention may remain indefinite while no new business reservation is admitted. This is not a finite wall-clock or global API-call budget across events/browser calls.

Permanent accepted-work validation and retry exhaustion become DEAD; unsupported and valid unpaid observations remain IGNORED. Missing merchant readiness retries within the same budget. Provider redelivery does not reopen DEAD. Replay and reconciliation are not implemented.

Phase 4 tests forcibly terminate actual child JVMs during controlled retrieval, after COMPLETED/DEAD commit before scheduler completion, and during a final reservation, then restart against the same PostgreSQL database. They use a test gateway, not live Stripe HTTP; they do not cover every OS/network/storage failure. Commit acknowledgement uncertainty is injected after a real database commit, not demonstrated by severing a live network connection. Hosted Ubuntu CI and live Stripe E2E remain unverified. No throughput/latency, production adoption, broad production readiness or Stripe endorsement claim is made. Database loss, backups, external authorization, token expiry, refunds and subscription lifecycle remain deployment/domain responsibilities. Application exception signals are sanitized; third-party SQL/debug logs and corrupt scheduler metadata need deployment controls.
