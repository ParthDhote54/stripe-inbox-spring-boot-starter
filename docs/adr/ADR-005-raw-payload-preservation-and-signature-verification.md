# ADR-005: Raw Payload Preservation and Stripe Signature Verification

## Status
Accepted

## Context
Stripe signs webhook requests using an HMAC-SHA256 signature scheme computed over:
`signed_payload = timestamp + "." + raw_request_body`
Any mutation to the request body—such as trimming whitespace, line ending normalization (CRLF vs LF), pretty-printing, or JSON deserialization followed by reserialization—changes the byte sequence and invalidates the HMAC signature.

## Decision
1. Ingress requests are read as raw bytes directly from `HttpServletRequest.getInputStream()` with an enforced maximum bounded read limit (256 KiB).
2. The raw bytes are decoded to a UTF-8 string **without transformation**.
3. Signature verification is performed using the official Stripe Java SDK: `com.stripe.net.Webhook.Signature.verifyHeader(...)`.
4. The exact verified payload string is persisted to `stripe_inbox_events.payload` (TEXT) and its SHA-256 digest is stored in `payload_digest`.

## Alternatives Evaluated
1. **Spring `@RequestBody Event event` or `@RequestBody String payload`:**
   - *Why rejected:* Direct mapping to Jackson objects loses raw byte fidelity. Spring's standard message converters may alter character encodings or whitespace.
2. **Custom HMAC-SHA256 Cryptography:**
   - *Why rejected:* The official Stripe SDK provides a well-maintained, audit-tested implementation of timestamp extraction, v1 signature comparison, and constant-time string comparison to prevent timing attacks.
3. **Persisting Payload as Reserialized JSON:**
   - *Why rejected:* Reserializing can alter key ordering or numeric formats, preventing auditability and forensic verification against the original Stripe delivery.

## Security Controls
- Webhook signing secrets and full `Stripe-Signature` headers are never logged.
- Maximum payload limit of 256 KiB prevents memory exhaustion attacks (DoS via unbounded request streams).
- Secret rotation is natively supported by iterating over configured secrets until one succeeds or all fail.

## Verification
- Verified in `WebhookSignatureVerifierTest` and `StripeWebhookControllerTest`.
