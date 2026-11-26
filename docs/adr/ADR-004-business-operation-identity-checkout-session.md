# ADR-004: Separation of Provider-Event Identity from Business-Operation Identity

## Status
Accepted

## Context
A payment provider event (e.g. `evt_123`) is a transport notification. However, a business operation (e.g. granting a customer access to a course or fulfilling an order) has its own lifecycle.
If fulfillment relies solely on the Stripe event ID:
1. Repeated delivery can invoke application code more than once; signing/redelivery does not itself create a new event identity.
2. Multiple distinct Stripe events can describe the same underlying checkout session (e.g., `checkout.session.completed` followed by `checkout.session.async_payment_succeeded`).

## Decision
We enforce a strict separation between:
- **Provider-Event Identity:** `(stripe_account_id, livemode, stripe_event_id)` (owned by `stripe-inbox-spring-boot-starter`).
- **Business-Operation Identity:** `checkout_session_id` (owned by merchant domain tables in `sample-checkout-app`).

## Alternatives Evaluated
1. **Binding fulfillment idempotency to `stripe_event_id`:**
   - *Why rejected:* Fails when Stripe sends multiple related events for a single checkout session, or when reconciliation processes fetch the session directly from Stripe's API outside the webhook flow.
2. **Generic payment abstraction layer:**
   - *Why rejected:* Premature abstraction across disparate payment processors obscures concrete provider guarantees without providing tangible value for this focused Stripe integration.

## Technical Reasoning
- The sample merchant application defines `orders` and `entitlements` tables where `checkout_session_id` has a unique constraint:
  `checkout_session_id VARCHAR(255) NOT NULL UNIQUE`
- Entitlement granting uses atomic conflict handling:
  ```sql
  INSERT INTO entitlements (id, checkout_session_id, customer_id, entitlement_type, granted_at)
  VALUES (?, ?, ?, ?, ?)
  ON CONFLICT (checkout_session_id)
  DO NOTHING;
  ```
- This enforces at most one entitlement row per Checkout Session even when separate events or future reconciliation repeat fulfillment. It does not guarantee exactly-once execution or external side effects.

## Verification
- Verified in `CheckoutEntitlementIdempotencyIntegrationTest` under concurrent and duplicate execution.
