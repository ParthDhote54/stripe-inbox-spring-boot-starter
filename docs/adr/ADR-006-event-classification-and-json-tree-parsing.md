# ADR-006: Event Classification and JSON Tree Parsing

## Status
Accepted

## Context
After signature verification, event metadata must be extracted to classify the event and determine routing.
In Stripe, SDK models are strongly typed and pinned to specific Stripe API versions. If an application deserializes an incoming event into a typed SDK model whose schema differs from the Stripe account's webhook API version, unrecognized fields, enum additions, or polymorphic object variations can cause deserialization errors (`JsonSyntaxException`), rejecting valid webhooks.

## Decision
We use Jackson's **JSON tree parsing** (`ObjectMapper.readTree(rawPayload)`) to extract core event identity and resource metadata, independent of full typed Stripe SDK resource classes.

## Alternatives Evaluated
1. **`Webhook.constructEvent(payload, sig, secret)`:**
   - *Why rejected:* This convenience method couples signature verification with Gson deserialization into `com.stripe.model.Event`. When Stripe adds new fields or event types, or when API version mismatches occur, Gson deserialization can fail even though the signature is completely valid.
2. **Regex Extraction:**
   - *Why rejected:* Fragile, vulnerable to JSON escaping, nesting nuances, and formatting variations.

## Technical Reasoning
- The classifier inspects only the envelope attributes required for ingestion:
  - `id` (Stripe event ID)
  - `type` (Event type name)
  - `livemode` (boolean flag)
  - `account` (Connect account ID or null)
  - `data.object.id` (Target resource ID, e.g. `cs_test_...`)
- Supported snapshot events:
  - `checkout.session.completed`
  - `checkout.session.async_payment_succeeded`
  - `checkout.session.async_payment_failed`
- Any event not in this allowlist is safely classified as `UNSUPPORTED_TYPE`.
- If required envelope fields (`id`, `type`) are missing, the payload is classified as `MALFORMED` (returning HTTP 400).

## Verification
- Verified in `EventClassifierTest` with diverse valid, unsupported, thin, and malformed payload fixtures.
