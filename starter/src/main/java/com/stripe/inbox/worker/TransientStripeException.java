package com.stripe.inbox.worker;

/**
 * Thrown when the Stripe API returns a transient error (5xx, timeout, 429).
 * The worker will propagate this exception to db-scheduler, which will reschedule
 * the task according to its failure handler (Phase 4 configures bounded retry).
 *
 * <p>Interview: Why distinguish transient from permanent?
 * Transient failures (network timeout, rate limit) are expected and recoverable.
 * Permanent failures (404, authentication error, permanent business rejection)
 * should not be retried blindly. Distinguishing them lets the Phase 4 retry
 * policy distinguish safe diagnostics. The inbox reservation budget determines DEAD;
 * scheduler callbacks never increment business attempts or remove work before that commit.
 */
public class TransientStripeException extends ProcessingFailure {

    public TransientStripeException(String message, Throwable cause) {
        super(FailureCode.STRIPE_UNAVAILABLE);
    }

    public TransientStripeException(String message) {
        super(FailureCode.STRIPE_UNAVAILABLE);
    }

    public TransientStripeException(FailureCode code) { super(code); }
}
