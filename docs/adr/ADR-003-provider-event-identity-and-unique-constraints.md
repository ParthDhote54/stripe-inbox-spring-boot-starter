# ADR-003: Composite Provider-Event Identity and Database Unique Constraints

## Status
Accepted

## Context
Stripe guarantees at-least-once delivery of webhooks. Network retries, timeout reconnections, or webhook replays frequently deliver identical events concurrently or sequentially.
We must define what constitutes event identity and how duplicate acceptance is prevented.

## Decision
We enforce a non-nullable composite unique identity:
`(stripe_account_id, livemode, stripe_event_id)`
enforced by a database constraint:
`CONSTRAINT uq_stripe_inbox_provider_event UNIQUE (stripe_account_id, livemode, stripe_event_id)`

## Alternatives Evaluated
1. **Single Column `stripe_event_id` Uniqueness:**
   - *Why rejected:* In Connect integrations or multi-environment merchants, an event ID may collide across distinct Stripe accounts or between test mode and live mode.
2. **Application-Level Check-Then-Insert (`if (!exists()) insert()`):**
   - *Why rejected:* Under concurrent delivery (e.g. two parallel Stripe webhook deliveries hitting two server threads simultaneously), both threads execute `SELECT exists` before either executes `INSERT`. Both receive `false` and both insert, producing duplicate rows. Check-then-insert is categorically concurrency-unsafe.
3. **Catching UniqueConstraintViolationException:**
   - *Why rejected:* In PostgreSQL, any SQL execution error inside a transaction marks the transaction as aborted (`ERROR: current transaction is aborted, commands ignored until end of transaction block`). Catching the exception in Java cannot save the surrounding transaction.

## Technical Reasoning
- Every component is non-null. For direct merchant platform accounts, `stripe_account_id` is normalized to `'_platform_'`. This avoids PostgreSQL's ANSI SQL treatment where multiple `NULL` values do not conflict with each other.
- The persistence layer executes:
  ```sql
  INSERT INTO stripe_inbox_events (...)
  VALUES (...)
  ON CONFLICT (stripe_account_id, livemode, stripe_event_id)
  DO NOTHING;
  ```
- If rows affected == 1: Event was newly accepted.
- If rows affected == 0: Event was already accepted (duplicate delivery).
- This is completely atomic, avoids aborted transaction states, and guarantees exactly 1 row persists.

## Verification
- Verified in `StripeInboxRepositoryIntegrationTest.concurrentDuplicateDeliveryRaceSafety` with 10 threads racing concurrently on the same provider identity: exactly 1 succeeds with `INSERTED`, 9 receive `DUPLICATE`, and exactly 1 row persists.
