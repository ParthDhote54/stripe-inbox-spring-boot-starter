package com.stripe.inbox.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InboxStatusTest {

    @Test
    @DisplayName("Valid status transitions according to blueprint state machine are permitted")
    void validTransitionsPermitted() {
        // PENDING -> PROCESSING, IGNORED
        assertThat(InboxStatus.PENDING.canTransitionTo(InboxStatus.PROCESSING)).isTrue();
        assertThat(InboxStatus.PENDING.canTransitionTo(InboxStatus.IGNORED)).isTrue();
        assertThat(InboxStatus.PENDING.canTransitionTo(InboxStatus.DEAD)).isTrue();

        // PROCESSING -> RETRYING, COMPLETED, DEAD
        assertThat(InboxStatus.PROCESSING.canTransitionTo(InboxStatus.RETRYING)).isTrue();
        assertThat(InboxStatus.PROCESSING.canTransitionTo(InboxStatus.COMPLETED)).isTrue();
        assertThat(InboxStatus.PROCESSING.canTransitionTo(InboxStatus.DEAD)).isTrue();

        // RETRYING -> PROCESSING, DEAD
        assertThat(InboxStatus.RETRYING.canTransitionTo(InboxStatus.PROCESSING)).isTrue();
        assertThat(InboxStatus.RETRYING.canTransitionTo(InboxStatus.DEAD)).isTrue();

        // DEAD -> PENDING (manual replay/reconciliation only)
        assertThat(InboxStatus.DEAD.canTransitionTo(InboxStatus.PENDING)).isTrue();
    }

    @Test
    @DisplayName("Invalid status transitions throw IllegalStateException")
    void invalidTransitionsRejected() {
        // COMPLETED is terminal
        assertThat(InboxStatus.COMPLETED.canTransitionTo(InboxStatus.PROCESSING)).isFalse();
        assertThat(InboxStatus.COMPLETED.canTransitionTo(InboxStatus.PENDING)).isFalse();
        assertThatThrownBy(() -> InboxStatus.COMPLETED.validateTransitionTo(InboxStatus.PROCESSING))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Invalid inbox status transition from COMPLETED to PROCESSING");

        // IGNORED is terminal
        assertThat(InboxStatus.IGNORED.canTransitionTo(InboxStatus.PROCESSING)).isFalse();
        assertThatThrownBy(() -> InboxStatus.IGNORED.validateTransitionTo(InboxStatus.PROCESSING))
            .isInstanceOf(IllegalStateException.class);

        // PENDING cannot jump directly to COMPLETED
        assertThat(InboxStatus.PENDING.canTransitionTo(InboxStatus.COMPLETED)).isFalse();
        assertThatThrownBy(() -> InboxStatus.PENDING.validateTransitionTo(InboxStatus.COMPLETED))
            .isInstanceOf(IllegalStateException.class);

        // Null transition target is rejected
        assertThat(InboxStatus.PENDING.canTransitionTo(null)).isFalse();
        assertThatThrownBy(() -> InboxStatus.PENDING.validateTransitionTo(null))
            .isInstanceOf(IllegalStateException.class);
    }
}
