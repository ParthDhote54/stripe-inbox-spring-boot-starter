package com.stripe.sample.service;

import com.stripe.inbox.worker.CheckoutFulfillmentSpi;
import com.stripe.inbox.worker.StripeCheckoutSessionView;
import com.stripe.sample.domain.Entitlement;
import com.stripe.sample.repository.SampleCheckoutRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Merchant contract for a fixed one-time entitlement purchase. No external effects. */
@Service
public class CheckoutFulfillmentService implements CheckoutFulfillmentSpi {
    private final SampleCheckoutRepository repository;

    public CheckoutFulfillmentService(SampleCheckoutRepository repository) {
        this.repository = repository;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FulfillmentOutcome fulfill(StripeCheckoutSessionView session, UUID inboxEventId) {
        return apply(session);
    }

    /** Browser and future reconciliation callers join the same merchant transaction contract. */
    @Transactional
    public FulfillmentOutcome fulfill(StripeCheckoutSessionView session) {
        return apply(session);
    }

    private FulfillmentOutcome apply(StripeCheckoutSessionView session) {
        var order = repository.lockOrderBySession(session.getSessionId()).orElse(null);
        if (order == null) return FulfillmentOutcome.NOT_READY;
        String expected = order.id().toString();
        // Both values are set by the merchant when creating Checkout, never by the browser.
        if (!expected.equals(session.getClientReferenceId())
                || !expected.equals(session.getMetadata().get("order_id"))
                || order.livemode() != session.isLivemode()
                || order.amountCents() < 0
                || session.getAmountTotal() == null || order.amountCents() != session.getAmountTotal()
                || !order.currency().equals(session.getCurrency())
                || (order.customerId() != null && !order.customerId().equals(session.getCustomerId()))
                || session.getCustomerId() == null
                || !("PENDING".equals(order.status()) || "PAID".equals(order.status())
                     || "FULFILLED".equals(order.status()))) {
            return FulfillmentOutcome.REJECTED;
        }
        if (!"complete".equals(session.getStatus())) return FulfillmentOutcome.REJECTED;
        boolean free = session.isNoPaymentRequired() && order.amountCents() == 0;
        if (!session.isPaid() && !free) return FulfillmentOutcome.PAYMENT_PENDING;

        var grant = repository.grantEntitlement(Entitlement.grant(
            session.getSessionId(), session.getCustomerId(), "PRO_MEMBERSHIP"));
        repository.markFulfilled(order.id(), session.getPaymentStatus());
        return grant == SampleCheckoutRepository.EntitlementGrantResult.GRANTED
            ? FulfillmentOutcome.FULFILLED : FulfillmentOutcome.ALREADY_FULFILLED;
    }
}
