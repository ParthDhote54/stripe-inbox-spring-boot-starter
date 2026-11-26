package com.stripe.inbox.worker;

import java.util.UUID;

/**
 * Service Provider Interface for Checkout Session fulfillment.
 *
 * <p>Implementors supply the application-specific business logic that
 * validates an authoritative Checkout Session and applies eligible merchant writes.
 *
 * <p>Contract:
 * <ul>
 *   <li>This method is called inside TX3 (the fulfillment transaction), which
 *       also writes the final inbox status. If this method throws, the transaction
 *       rolls back; the worker records token-checked RETRYING if possible and propagates failure.</li>
 *   <li>Implementors MUST be idempotent: the same event may be delivered more than once
 *       if a worker crashes after TX3 commit but before db-scheduler acknowledges success.</li>
 *   <li>Implementors MUST NOT make network calls (Stripe API, external HTTP) inside this
 *       method — all external I/O must happen before TX3 begins.</li>
 *   <li>Implementors MUST NOT start nested transactions. The outer TX3 is managed by
 *       {@code CheckoutEventProcessingService}.</li>
 * </ul>
 *
 * <p>Interview: Why is this an SPI rather than an abstract class or event listener?
 * An interface gives integrators a clear, minimal, documented contract with no
 * accidental coupling to internal implementation detail. The inbox worker is
 * application-agnostic; fulfillment is application-specific. The separation is
 * the fundamental at-least-once guarantee pattern.
 */
public interface CheckoutFulfillmentSpi {

    /**
     * Executes application-specific fulfillment logic for a validated Checkout Session.
     *
     * @param session     Stable, minimal view of the Stripe Checkout Session.
     *                    Caller guarantees this was retrieved OUTSIDE the current transaction.
     * @param inboxEventId The inbox UUID for correlation. Business idempotency uses Session ID.
     * @return Fulfillment outcome indicating the result of this invocation.
     */
    FulfillmentOutcome fulfill(StripeCheckoutSessionView session, UUID inboxEventId);

    /**
     * Outcome of a single {@link #fulfill} invocation.
     */
    enum FulfillmentOutcome {
        /**
         * Fulfillment completed successfully for the first time.
         * The inbox event will be marked COMPLETED.
         */
        FULFILLED,

        /**
         * Fulfillment was already performed (idempotent re-delivery).
         * The inbox event will be marked COMPLETED.
         */
        ALREADY_FULFILLED,

        /**
         * The session's payment has not yet completed (e.g., payment_status=unpaid on
         * checkout.session.completed for delayed-payment methods).
         * The inbox event will be marked IGNORED; the fulfillment will be attempted
         * again when async_payment_succeeded fires.
         */
        PAYMENT_PENDING,

        /**
         * The fulfillment was explicitly rejected (e.g., no matching order, amount
         * mismatch, currency mismatch). No fulfillment should be granted.
         * TX3 rolls back and a separate guarded outcome commits DEAD with a fixed validation code.
         */
        REJECTED,

        /** Merchant state may become available later; consumes the same bounded budget. */
        NOT_READY
    }
}
