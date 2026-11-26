# Stripe payment-state evidence

2026-11-14. **No live Stripe test-mode observations were collected in this implementation milestone.** The evidence below separates official guidance, pinned adapter behavior and modeled fixtures.

- [Stripe fulfillment guidance](https://docs.stripe.com/checkout/fulfillment): use a shared operation safe for repeated/concurrent triggers, retrieve the Session, check payment state, retain webhook handling even when browser redirects also trigger fulfillment, and handle delayed settlement. This informs the design; it is not a local end-to-end test result.
- [Checkout Session reference](https://docs.stripe.com/api/checkout/sessions/object): client_reference_id and metadata support merchant association; customer can be absent; status and payment_status are separate fields. The sample deliberately requires a customer and a complete Session. It does not claim that every valid Checkout configuration fits that contract.
- SDK 26.1.0 adapter tests construct official Session models and verify projection of client reference, amount and customer. They also verify explicit HTTP request policy and controlled failure classification. The network transport is replaced by a typed retrieval seam in those tests.
- PostgreSQL integration fixtures model paid completion, unpaid completion, async payment success/failure, delayed failure after fulfillment and zero-cost no_payment_required. They prove application behavior for those inputs, not that Stripe generated those exact payloads during this run.

Current sample policy: paid plus complete and matching merchant expectations grants one database entitlement; unpaid grants none; no_payment_required grants only for zero expected amount. A current paid state can fulfill regardless of which supported event triggered retrieval. No delayed failure observation regresses an already fulfilled order. IGNORED/PAYMENT_PENDING is an event outcome; the merchant order remains eligible for a later event or future reconciliation.

Before release, collect test-mode Session/event fixtures for immediate and delayed methods, document account API version and SDK version, redact identifiers/customer data, and verify the same merchant contract end to end. Do not publish fixture tests as live Stripe evidence.
