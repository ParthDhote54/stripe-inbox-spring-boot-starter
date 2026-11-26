package com.stripe.inbox.domain;

import com.stripe.inbox.worker.FailureCode;
import com.stripe.inbox.worker.FailureStage;

import java.time.Instant;
import java.util.UUID;

/** Payload-free projection for worker admission and operational diagnostics. */
public record InboxProcessingState(UUID id, InboxStatus status, int attempts, long generation,
        String resourceId, boolean livemode, Instant nextAttemptAt, FailureCode failureCode,
        FailureStage failureStage, Instant lastFailureAt, Instant deadAt, String deadReason, Instant databaseNow) {
    public boolean terminal() {
        return status == InboxStatus.COMPLETED || status == InboxStatus.IGNORED || status == InboxStatus.DEAD;
    }
    public boolean due() { return nextAttemptAt == null || !nextAttemptAt.isAfter(databaseNow); }
}
