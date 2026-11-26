package com.stripe.inbox.worker;

import com.stripe.exception.StripeException;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.Objects;

/** Official SDK adapter. No database transaction may span the HTTP request. */
public class StripeCheckoutSessionGateway {
    @FunctionalInterface
    interface SessionRetriever {
        Session retrieve(String id, RequestOptions options) throws StripeException;
    }

    private final RequestOptions options;
    private final SessionRetriever retriever;

    public StripeCheckoutSessionGateway(String apiKey) {
        this(apiKey, Session::retrieve);
    }

    StripeCheckoutSessionGateway(String apiKey, SessionRetriever retriever) {
        if (apiKey == null || apiKey.isBlank()) throw new IllegalArgumentException("Stripe API key is required");
        this.options = RequestOptions.builder().setApiKey(apiKey)
            .setConnectTimeout(5000).setReadTimeout(15000).setMaxNetworkRetries(0).build();
        this.retriever = Objects.requireNonNull(retriever);
    }

    public StripeCheckoutSessionView retrieve(String sessionId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Stripe retrieval must be outside a database transaction");
        }
        if (sessionId == null || sessionId.isBlank()) throw new IllegalArgumentException("Session ID is required");
        try {
            Session session = retriever.retrieve(sessionId, options);
            return StripeCheckoutSessionView.builder(session.getId())
                .clientReferenceId(session.getClientReferenceId())
                .paymentStatus(session.getPaymentStatus()).status(session.getStatus())
                .customerId(session.getCustomer()).amountTotal(session.getAmountTotal())
                .currency(session.getCurrency()).livemode(Boolean.TRUE.equals(session.getLivemode()))
                .metadata(session.getMetadata() == null ? Map.of() : session.getMetadata()).build();
        } catch (StripeException failure) {
            Integer code = failure.getStatusCode();
            if (Integer.valueOf(404).equals(code)) {
                throw new PermanentStripeException(404, "Stripe resource not found");
            }
            FailureCode diagnostic = failure instanceof ApiConnectionException ? FailureCode.STRIPE_NETWORK
                : Integer.valueOf(429).equals(code) ? FailureCode.STRIPE_RATE_LIMIT
                : Integer.valueOf(401).equals(code) || Integer.valueOf(403).equals(code) ? FailureCode.STRIPE_AUTH
                : code != null && code >= 500 ? FailureCode.STRIPE_SERVER
                : code != null && code >= 400 ? FailureCode.UNEXPECTED_FAILURE : FailureCode.STRIPE_UNAVAILABLE;
            throw new TransientStripeException(diagnostic);
        }
    }
}
