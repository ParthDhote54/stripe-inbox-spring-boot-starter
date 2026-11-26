package com.stripe.inbox.worker;

/**
 * Thrown when the Stripe API returns a permanent, non-retriable error (e.g. 404 session not found,
 * resource missing). The worker records DEAD before acknowledging execution.
 *
 * <p>404: The session does not exist in Stripe. This may happen if a test event was sent
 * with a fake session ID or incorrect account/mode. The DEAD diagnostic requires investigation.
 *
 * <p>Authentication and permission errors are recoverable configuration failures and
 * are represented by TransientStripeException instead.
 */
public class PermanentStripeException extends ProcessingFailure {

    private final int httpStatus;

    public PermanentStripeException(int httpStatus, String message) {
        super(FailureCode.STRIPE_RESOURCE_NOT_FOUND);
        this.httpStatus = httpStatus;
    }

    public PermanentStripeException(int httpStatus, String message, Throwable cause) {
        super(FailureCode.STRIPE_RESOURCE_NOT_FOUND);
        this.httpStatus = httpStatus;
    }

    public int getHttpStatus() { return httpStatus; }
}
