# ADR-007: Auditing Unsupported Events and Account Contexts as IGNORED

## Status
Accepted

## Context
Merchants often enable webhook endpoints with broad event selections in the Stripe Dashboard, sending non-Checkout events (such as `payment_intent.created`, `customer.subscription.updated`, or Connect partner events).
We must decide how to handle events that have valid signatures but fall outside the supported snapshot allowlist.

## Decision
Validly signed events that are unsupported are persisted to `stripe_inbox_events` with status `IGNORED` and an explicit `ignored_reason`. **No db-scheduler task is created.** HTTP 200 is returned only after the audit record is committed.

## Alternatives Evaluated
1. **Returning HTTP 400 / 404 for Unsupported Events:**
   - *Why rejected:* If a merchant returns a 4xx or 5xx to Stripe for valid events, Stripe treats the endpoint as failing, sends email alerts to the account owner, and eventually disables the webhook endpoint.
2. **Dropping Unsupported Events Silently without Persistence:**
   - *Why rejected:* Provides no audit trail for operators diagnosing missing events or investigating webhook delivery logs in the Stripe Dashboard.
3. **Queueing Unsupported Events for Worker Processing:**
   - *Why rejected:* Wastes worker polling cycles and database lock bandwidth trying to process events with no registered handler.

## Technical Reasoning
- Persisting `IGNORED` records provides durable auditing and debugging visibility.
- Bypassing scheduler task creation ensures workers only execute actionable supported events.
- Unsupported Connect accounts are audited with `ignored_reason = "CONNECT_ACCOUNT_NOT_SUPPORTED"`.

## Verification
- Verified in `StripeInboxIngestionIntegrationTest.unsupportedEventAuditedWithoutTask` on real PostgreSQL.
