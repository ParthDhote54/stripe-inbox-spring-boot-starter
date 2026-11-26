package com.stripe.inbox.domain;

import java.util.Objects;

/**
 * Value object representing the immutable provider-event identity:
 * (stripe_account_id, livemode, stripe_event_id).
 *
 * PostgreSQL uniqueness requires all components to be non-null and consistently normalized.
 * For platform-account events (direct merchant events without Stripe Connect),
 * the account ID is normalized to {@value #PLATFORM_ACCOUNT_ID}.
 */
public record ProviderEventIdentity(
    String stripeAccountId,
    boolean livemode,
    String stripeEventId
) {
    public static final String PLATFORM_ACCOUNT_ID = "_platform_";

    public ProviderEventIdentity {
        stripeAccountId = normalizeAccountId(stripeAccountId);
        if (stripeEventId == null || stripeEventId.isBlank()) {
            throw new IllegalArgumentException("stripeEventId must not be null or blank");
        }
        stripeEventId = stripeEventId.trim();
    }

    public static String normalizeAccountId(String rawAccountId) {
        if (rawAccountId == null || rawAccountId.isBlank() || rawAccountId.equalsIgnoreCase("platform")) {
            return PLATFORM_ACCOUNT_ID;
        }
        return rawAccountId.trim();
    }

    public static ProviderEventIdentity of(String accountId, boolean livemode, String eventId) {
        return new ProviderEventIdentity(accountId, livemode, eventId);
    }
}
