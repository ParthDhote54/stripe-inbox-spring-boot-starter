package com.stripe.inbox.domain;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Lifecycle states for an inbox event as defined in the approved Master Blueprint.
 *
 * Strict state machine:
 * PENDING    -> PROCESSING, IGNORED, DEAD (exhausted legacy admission)
 * PROCESSING -> RETRYING, COMPLETED, DEAD, IGNORED
 * RETRYING   -> PROCESSING, DEAD
 * COMPLETED  -> (terminal)
 * DEAD       -> PENDING (manual replay/reconciliation only)
 * IGNORED    -> (terminal)
 */
public enum InboxStatus {
    PENDING,
    PROCESSING,
    RETRYING,
    COMPLETED,
    DEAD,
    IGNORED;

    private static final Map<InboxStatus, Set<InboxStatus>> ALLOWED_TRANSITIONS = Map.of(
        PENDING, EnumSet.of(PROCESSING, IGNORED, DEAD),
        PROCESSING, EnumSet.of(RETRYING, COMPLETED, DEAD, IGNORED),
        RETRYING, EnumSet.of(PROCESSING, DEAD),
        COMPLETED, Collections.emptySet(),
        DEAD, EnumSet.of(PENDING),
        IGNORED, Collections.emptySet()
    );

    public boolean canTransitionTo(InboxStatus target) {
        if (target == null) {
            return false;
        }
        return ALLOWED_TRANSITIONS.getOrDefault(this, Collections.emptySet()).contains(target);
    }

    public void validateTransitionTo(InboxStatus target) {
        if (!canTransitionTo(target)) {
            throw new IllegalStateException(
                String.format("Invalid inbox status transition from %s to %s", this, target)
            );
        }
    }
}
