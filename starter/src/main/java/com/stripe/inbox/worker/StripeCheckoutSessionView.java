package com.stripe.inbox.worker;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/**
 * Stable, minimal, immutable view of a Stripe Checkout Session
 * passed to {@link CheckoutFulfillmentSpi#fulfill}.
 *
 * <p>This is not a direct wrapper of the Stripe SDK's Session object.
 * It is a deliberately narrow projection of the fields that fulfillment
 * code typically needs, decoupled from the Stripe SDK version.
 *
 * <p>Interview: Why not pass the raw Stripe Session directly?
 * <ol>
 *   <li>The Stripe SDK {@code Session} object is mutable and contains dozens of
 *       optional fields. Passing it creates an implicit coupling to Stripe SDK internals
 *       that makes testing and version upgrades harder.</li>
 *   <li>This view is immutable. Fulfillment code cannot accidentally mutate or
 *       re-fetch the session object.</li>
 *   <li>The view is easy to construct in tests without spinning up a Stripe client.</li>
 * </ol>
 */
public final class StripeCheckoutSessionView {

    private final String sessionId;
    private final String clientReferenceId;
    private final String paymentStatus;    // "paid", "unpaid", "no_payment_required"
    private final String status;           // "complete", "open", "expired"
    private final String customerId;       // may be null for guest checkouts
    private final Long amountTotal;        // in smallest currency unit, null for free
    private final String currency;         // ISO 4217 lowercase, e.g. "usd"
    private final boolean livemode;
    private final Map<String, String> metadata;

    private StripeCheckoutSessionView(Builder builder) {
        this.sessionId = Objects.requireNonNull(builder.sessionId, "sessionId must not be null");
        this.clientReferenceId = builder.clientReferenceId;
        this.paymentStatus = Objects.requireNonNull(builder.paymentStatus, "paymentStatus must not be null");
        this.status = Objects.requireNonNull(builder.status, "status must not be null");
        this.customerId = builder.customerId;
        this.amountTotal = builder.amountTotal;
        this.currency = builder.currency;
        this.livemode = builder.livemode;
        this.metadata = builder.metadata != null
            ? Collections.unmodifiableMap(Map.copyOf(builder.metadata))
            : Collections.emptyMap();
    }

    public String getSessionId() { return sessionId; }
    public String getClientReferenceId() { return clientReferenceId; }
    public String getPaymentStatus() { return paymentStatus; }
    public String getStatus() { return status; }
    public String getCustomerId() { return customerId; }
    public Long getAmountTotal() { return amountTotal; }
    public String getCurrency() { return currency; }
    public boolean isLivemode() { return livemode; }
    public Map<String, String> getMetadata() { return metadata; }

    /** Convenience: returns true if payment_status == "paid". */
    public boolean isPaid() {
        return "paid".equals(paymentStatus);
    }

    /** Convenience: returns true if payment_status == "no_payment_required". */
    public boolean isNoPaymentRequired() {
        return "no_payment_required".equals(paymentStatus);
    }

    public static Builder builder(String sessionId) {
        return new Builder(sessionId);
    }

    public static final class Builder {
        private final String sessionId;
        private String clientReferenceId;
        private String paymentStatus;
        private String status;
        private String customerId;
        private Long amountTotal;
        private String currency;
        private boolean livemode;
        private Map<String, String> metadata;

        private Builder(String sessionId) {
            this.sessionId = sessionId;
        }

        public Builder paymentStatus(String paymentStatus) { this.paymentStatus = paymentStatus; return this; }
        public Builder clientReferenceId(String clientReferenceId) { this.clientReferenceId = clientReferenceId; return this; }
        public Builder status(String status) { this.status = status; return this; }
        public Builder customerId(String customerId) { this.customerId = customerId; return this; }
        public Builder amountTotal(Long amountTotal) { this.amountTotal = amountTotal; return this; }
        public Builder currency(String currency) { this.currency = currency; return this; }
        public Builder livemode(boolean livemode) { this.livemode = livemode; return this; }
        public Builder metadata(Map<String, String> metadata) { this.metadata = metadata; return this; }
        public StripeCheckoutSessionView build() { return new StripeCheckoutSessionView(this); }
    }
}
