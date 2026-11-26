package com.stripe.inbox.classification;

import com.stripe.inbox.domain.ProviderEventIdentity;

public record StripeEventSnapshot(
    ProviderEventIdentity providerIdentity,
    String eventType,
    String resourceId
) {
    public static StripeEventSnapshot of(
        String accountId,
        boolean livemode,
        String eventId,
        String eventType,
        String resourceId
    ) {
        return new StripeEventSnapshot(
            ProviderEventIdentity.of(accountId, livemode, eventId),
            eventType,
            resourceId
        );
    }
}
