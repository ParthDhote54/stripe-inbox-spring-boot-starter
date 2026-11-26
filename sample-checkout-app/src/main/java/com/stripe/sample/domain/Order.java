package com.stripe.sample.domain;

import java.time.Instant;
import java.util.UUID;

public record Order(
    UUID id,
    String orderNumber,
    String checkoutSessionId,
    String customerEmail,
    long amountCents,
    String currency,
    String status,
    Instant createdAt,
    String paymentStatus,
    String customerId,
    boolean livemode
) {
    public Order(
        UUID id,
        String orderNumber,
        String checkoutSessionId,
        String customerEmail,
        long amountCents,
        String currency,
        String status,
        Instant createdAt
    ) {
        this(id, orderNumber, checkoutSessionId, customerEmail, amountCents, currency, status, createdAt, "unpaid", null, false);
    }
}
