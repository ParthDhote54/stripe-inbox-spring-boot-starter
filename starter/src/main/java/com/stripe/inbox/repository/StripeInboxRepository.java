package com.stripe.inbox.repository;

import com.stripe.inbox.domain.InboxStatus;
import com.stripe.inbox.domain.ProviderEventIdentity;
import com.stripe.inbox.domain.StripeInboxEvent;
import com.stripe.inbox.domain.InboxProcessingState;
import com.stripe.inbox.worker.FailureCode;
import com.stripe.inbox.worker.FailureStage;
import java.time.Duration;

import java.util.Optional;
import java.util.UUID;

public interface StripeInboxRepository {

    /**
     * Atomically attempts to insert the event.
     * Uses PostgreSQL INSERT ... ON CONFLICT (stripe_account_id, livemode, stripe_event_id) DO NOTHING.
     *
     * @param event The event to insert
     * @return INSERTED if newly inserted, DUPLICATE if already exists
     */
    InsertResult insert(StripeInboxEvent event);

    Optional<StripeInboxEvent> findById(UUID id);

    Optional<StripeInboxEvent> findByProviderIdentity(ProviderEventIdentity identity);

    boolean updateStatus(UUID id, InboxStatus currentStatus, InboxStatus newStatus);

    /**
     * Claims the event for processing by atomically transitioning it to PROCESSING,
     * incrementing attempt_count and lease_generation.
     *
     * <p>Eligible states are PENDING, RETRYING, and PROCESSING on scheduler recovery.
     * Returns the new lease generation on success, or empty if the row was already claimed
     * or was in a terminal status.
     *
     * <p>Must be called inside a short, committed transaction (TX2). The lease_generation
     * returned is captured so TX3 can verify no concurrent worker has re-claimed the row.
     *
     * @param id            Inbox event UUID
     * @param currentStatus Expected current nonterminal status
     * @return New lease_generation if claim succeeded; empty if the row was already claimed/terminal
     */
    Optional<Long> claimForProcessing(UUID id, InboxStatus currentStatus, int maxAttempts);

    Optional<InboxProcessingState> findProcessingState(UUID id);

    /** Caller must hold this lock until admission or outcome writes commit. */
    Optional<InboxProcessingState> lockProcessingState(UUID id);

    boolean recordFailure(UUID id, long generation, FailureCode code, FailureStage stage,
                          boolean dead, Duration delay);

    boolean markExhausted(UUID id, long generation, int maxAttempts);

    boolean deferRecovery(UUID id, long generation, Duration delay);

    /**
     * Returns the current lease_generation of the row, taking a pessimistic row lock
     * (SELECT ... FOR UPDATE) so that the subsequent update in TX3 does not race with
     * another worker's TX2 claim.
     *
     * <p>Must be called inside TX3.
     *
     * @param id Inbox event UUID
     * @return Current lease_generation, or empty if the row does not exist
     */
    Optional<Long> lockAndReadLeaseGeneration(UUID id);

    /**
     * Marks the event COMPLETED inside TX3, writing completed_at and clearing last_error.
     * Only updates if the row is currently PROCESSING — prevents double-commit.
     *
     * @param id Inbox event UUID
     * @return true if exactly one row was updated
     */
    boolean markCompleted(UUID id);

    /**
     * Marks the event IGNORED inside TX3 (e.g. payment_status=unpaid on a completed event).
     * Only updates if the row is currently PROCESSING.
     *
     * @param id     Inbox event UUID
     * @param reason Human-readable reason stored in ignored_reason
     * @return true if exactly one row was updated
     */
    boolean markIgnored(UUID id, String reason);

    long count();
}
