package com.stripe.inbox.worker;

import com.stripe.inbox.domain.InboxProcessingState;
import com.stripe.inbox.domain.InboxStatus;
import com.stripe.inbox.repository.StripeInboxRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;

/** Scheduler-only orchestration. Admission and outcomes commit separately from remote retrieval. */
public class CheckoutEventProcessingService {
    private final StripeInboxRepository repository;
    private final StripeCheckoutSessionGateway gateway;
    private final CheckoutFulfillmentSpi fulfillment;
    private final TransactionTemplate transaction;
    private final CheckoutRetryPolicy policy;

    public CheckoutEventProcessingService(StripeInboxRepository repository,
            StripeCheckoutSessionGateway gateway, CheckoutFulfillmentSpi fulfillment,
            PlatformTransactionManager transactionManager, CheckoutRetryPolicy policy) {
        this.repository = repository;
        this.gateway = gateway;
        this.fulfillment = fulfillment;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setTimeout(30);
        this.policy = policy;
    }

    public void process(UUID inboxId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Worker entry must be outside a database transaction");
        }
        try {
            processAdmitted(inboxId);
        } catch (RuntimeException failure) {
            // The scheduler logs escaped exceptions. Never expose merchant/SQL/SDK messages or chains.
            throw new ProcessingFailure(ProcessingFailure.classify(failure));
        }
    }

    private void processAdmitted(UUID inboxId) {
        Claim claim = transaction.execute(tx -> {
            InboxProcessingState state = repository.lockProcessingState(inboxId)
                .orElseThrow(() -> new ProcessingFailure(FailureCode.MISSING_INBOX));
            if (state.terminal()) return null;
            if (state.attempts() >= policy.maxAttempts()) {
                requireWrite(repository.markExhausted(inboxId, state.generation(), policy.maxAttempts()));
                return null;
            }
            if (!state.due()) throw new ProcessingFailure(FailureCode.RETRY_NOT_DUE);
            long generation = repository.claimForProcessing(inboxId, state.status(), policy.maxAttempts())
                .orElseThrow(() -> new ProcessingFailure(FailureCode.RETRY_NOT_DUE));
            return new Claim(inboxId, generation, state.attempts() + 1, state.resourceId(), state.livemode());
        });
        if (claim == null) return;

        StripeCheckoutSessionView session;
        try {
            if (claim.resourceId() == null || claim.resourceId().isBlank()) {
                throw new ProcessingFailure(FailureCode.INVALID_INBOX_RESOURCE);
            }
            session = gateway.retrieve(claim.resourceId());
        } catch (RuntimeException failure) {
            recordFailure(claim, ProcessingFailure.classify(failure), FailureStage.RETRIEVAL);
            return;
        }

        try {
            transaction.executeWithoutResult(tx -> {
                InboxProcessingState current = repository.lockProcessingState(inboxId)
                    .orElseThrow(() -> new ProcessingFailure(FailureCode.MISSING_INBOX));
                if (current.generation() != claim.generation() || current.status() != InboxStatus.PROCESSING) {
                    throw new ProcessingFailure(FailureCode.STALE_LEASE);
                }
                if (!claim.resourceId().equals(session.getSessionId()) || claim.livemode() != session.isLivemode()) {
                    throw new ProcessingFailure(FailureCode.SESSION_ID_OR_MODE_MISMATCH);
                }
                var outcome = fulfillment.fulfill(session, inboxId);
                switch (outcome) {
                    case FULFILLED, ALREADY_FULFILLED -> requireWrite(repository.markCompleted(inboxId));
                    case PAYMENT_PENDING -> requireWrite(repository.markIgnored(inboxId, "PAYMENT_PENDING"));
                    case REJECTED -> throw new ProcessingFailure(FailureCode.MERCHANT_VALIDATION_REJECTED);
                    case NOT_READY -> throw new ProcessingFailure(FailureCode.MERCHANT_NOT_READY);
                }
            });
        } catch (RuntimeException failure) {
            recordFailure(claim, ProcessingFailure.classify(failure), FailureStage.FULFILLMENT);
        }
    }

    private void recordFailure(Claim claim, FailureCode code, FailureStage stage) {
        if (code == FailureCode.STALE_LEASE) throw new ProcessingFailure(code);
        boolean dead = code.permanent() || claim.attempt() >= policy.maxAttempts();
        try {
            transaction.executeWithoutResult(tx -> {
                InboxProcessingState current = repository.lockProcessingState(claim.id())
                    .orElseThrow(() -> new ProcessingFailure(FailureCode.MISSING_INBOX));
                if (current.generation() != claim.generation()) throw new ProcessingFailure(FailureCode.STALE_LEASE);
                // Resolve a possible lost TX3 commit acknowledgement without overwriting success.
                if (current.terminal()) return;
                requireWrite(repository.recordFailure(claim.id(), claim.generation(), code, stage,
                    dead, dead ? Duration.ZERO : policy.delay(claim.attempt())));
            });
        } catch (ProcessingFailure safe) {
            throw safe;
        } catch (RuntimeException unavailable) {
            throw new ProcessingFailure(FailureCode.OUTCOME_WRITE_FAILED);
        }
        if (!dead) throw new ProcessingFailure(code);
        // Only a confirmed durable terminal decision may acknowledge execution.
    }

    private static void requireWrite(boolean changed) {
        if (!changed) throw new ProcessingFailure(FailureCode.OUTCOME_WRITE_FAILED);
    }

    private record Claim(UUID id, long generation, int attempt, String resourceId, boolean livemode) {}
}
