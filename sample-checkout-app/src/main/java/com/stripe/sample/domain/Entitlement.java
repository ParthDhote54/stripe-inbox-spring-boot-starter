package com.stripe.sample.domain;

import java.time.Instant;
import java.util.UUID;

public record Entitlement(
    UUID id,
    String checkoutSessionId,
    String customerId,
    String entitlementType,
    Instant grantedAt
) {
    public static Entitlement grant(String checkoutSessionId, String customerId, String entitlementType) {
        return new Entitlement(
            UUID.randomUUID(),
            checkoutSessionId,
            customerId,
            entitlementType,
            Instant.now()
        );
    }
}
