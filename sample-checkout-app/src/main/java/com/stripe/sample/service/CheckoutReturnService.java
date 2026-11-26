package com.stripe.sample.service;

import com.stripe.inbox.worker.CheckoutFulfillmentSpi.FulfillmentOutcome;
import com.stripe.inbox.worker.StripeCheckoutSessionGateway;
import com.stripe.sample.repository.SampleCheckoutRepository;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/** Sample capability authorization. Issue tokens only from trusted server-side checkout creation. */
@Service
public class CheckoutReturnService {
    private final SampleCheckoutRepository repository;
    private final CheckoutFulfillmentService fulfillment;
    private final ObjectProvider<StripeCheckoutSessionGateway> gateways;
    private final SecureRandom random = new SecureRandom();

    public CheckoutReturnService(SampleCheckoutRepository repository, CheckoutFulfillmentService fulfillment,
            ObjectProvider<StripeCheckoutSessionGateway> gateways) {
        this.repository = repository;
        this.fulfillment = fulfillment;
        this.gateways = gateways;
    }

    public String issueToken(UUID orderId) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        repository.setReturnTokenDigest(orderId, DigestUtils.sha256Hex(token));
        return token;
    }

    public FulfillmentOutcome fulfill(UUID orderId, String token) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Return retrieval must be outside a database transaction");
        }
        String stored = repository.findReturnTokenDigest(orderId).orElse("");
        if (token == null || stored.isEmpty() || !MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.US_ASCII),
                DigestUtils.sha256Hex(token).getBytes(StandardCharsets.US_ASCII))) {
            throw new SecurityException("Invalid checkout return authorization");
        }
        var order = repository.findOrder(orderId).orElseThrow();
        var session = gateways.getObject().retrieve(order.checkoutSessionId());
        if (!order.checkoutSessionId().equals(session.getSessionId())) {
            throw new SecurityException("Retrieved Session does not match order");
        }
        return fulfillment.fulfill(session);
    }
}
