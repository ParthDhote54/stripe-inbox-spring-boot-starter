package com.stripe.inbox.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderEventIdentityTest {

    @Test
    @DisplayName("Platform account events are consistently normalized to _platform_")
    void platformAccountNormalized() {
        ProviderEventIdentity idNull = ProviderEventIdentity.of(null, true, "evt_123");
        ProviderEventIdentity idBlank = ProviderEventIdentity.of("   ", true, "evt_123");
        ProviderEventIdentity idLiteral = ProviderEventIdentity.of("platform", true, "evt_123");

        assertThat(idNull.stripeAccountId()).isEqualTo(ProviderEventIdentity.PLATFORM_ACCOUNT_ID);
        assertThat(idBlank.stripeAccountId()).isEqualTo(ProviderEventIdentity.PLATFORM_ACCOUNT_ID);
        assertThat(idLiteral.stripeAccountId()).isEqualTo(ProviderEventIdentity.PLATFORM_ACCOUNT_ID);
        assertThat(idNull).isEqualTo(idBlank).isEqualTo(idLiteral);
    }

    @Test
    @DisplayName("Connected account ID is preserved and trimmed")
    void connectedAccountPreserved() {
        ProviderEventIdentity identity = ProviderEventIdentity.of("  acct_test_456  ", false, "evt_123");
        assertThat(identity.stripeAccountId()).isEqualTo("acct_test_456");
        assertThat(identity.livemode()).isFalse();
        assertThat(identity.stripeEventId()).isEqualTo("evt_123");
    }

    @Test
    @DisplayName("Empty or null stripeEventId is rejected")
    void emptyEventIdRejected() {
        assertThatThrownBy(() -> ProviderEventIdentity.of(null, true, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProviderEventIdentity.of(null, true, "   "))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
