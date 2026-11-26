package com.stripe.inbox.verification;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.net.Webhook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

/**
 * Verifies incoming Stripe webhook signatures using the official Stripe Java SDK.
 *
 * Supports secret rotation by attempting verification against all configured secrets.
 * Security notice: Secrets and full signature headers are never logged.
 */
public class WebhookSignatureVerifier {

    private static final Logger log = LoggerFactory.getLogger(WebhookSignatureVerifier.class);

    private final List<String> secrets;
    private final long toleranceSeconds;

    public WebhookSignatureVerifier(List<String> secrets, long toleranceSeconds) {
        this.secrets = Objects.requireNonNull(secrets, "secrets must not be null");
        if (toleranceSeconds <= 0) {
            throw new IllegalArgumentException("Signature tolerance must be positive");
        }
        this.toleranceSeconds = toleranceSeconds;
    }

    /**
     * Verifies the signature of the raw payload.
     *
     * @param payload The raw, unmodified request payload string
     * @param signatureHeader The Stripe-Signature header value
     * @throws SignatureVerificationException if verification fails against all configured secrets
     */
    public void verify(String payload, String signatureHeader) throws SignatureVerificationException {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new SignatureVerificationException("Missing Stripe-Signature header", signatureHeader);
        }
        if (payload == null) {
            throw new SignatureVerificationException("Payload is null", signatureHeader);
        }
        if (secrets.isEmpty()) {
            throw new SignatureVerificationException("No webhook signing secrets configured", signatureHeader);
        }

        SignatureVerificationException lastException = null;

        for (String secret : secrets) {
            try {
                Webhook.Signature.verifyHeader(payload, signatureHeader, secret, toleranceSeconds);
                // Valid signature found
                return;
            } catch (SignatureVerificationException e) {
                lastException = e;
            } catch (NumberFormatException | IndexOutOfBoundsException e) {
                throw new SignatureVerificationException("Malformed Stripe-Signature header", null);
            }
        }

        log.warn("Stripe webhook signature verification failed against {} configured secret(s)", secrets.size());
        throw lastException != null ? lastException : new SignatureVerificationException("Signature verification failed", signatureHeader);
    }
}
