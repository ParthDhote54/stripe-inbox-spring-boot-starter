package com.stripe.inbox.service;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.stripe.inbox.classification.ClassificationResult;
import com.stripe.inbox.classification.EventClassifier;
import com.stripe.inbox.classification.StripeEventSnapshot;
import com.stripe.inbox.domain.StripeInboxEvent;
import com.stripe.inbox.repository.InsertResult;
import com.stripe.inbox.repository.StripeInboxRepository;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;

/**
 * Orchestrates atomic event persistence and scheduler handoff inside a Spring-managed transaction.
 */
@Service
public class StripeInboxIngestionService {

    private static final Logger log = LoggerFactory.getLogger(StripeInboxIngestionService.class);

    private final EventClassifier eventClassifier;
    private final StripeInboxRepository inboxRepository;
    private final SchedulerClient schedulerClient;

    public StripeInboxIngestionService(
        EventClassifier eventClassifier,
        StripeInboxRepository inboxRepository,
        SchedulerClient schedulerClient
    ) {
        this.eventClassifier = Objects.requireNonNull(eventClassifier, "eventClassifier must not be null");
        this.inboxRepository = Objects.requireNonNull(inboxRepository, "inboxRepository must not be null");
        this.schedulerClient = Objects.requireNonNull(schedulerClient, "schedulerClient must not be null");
    }

    /**
     * Ingests a verified Stripe webhook payload.
     *
     * Guarantees:
     * 1. Supported new events insert an inbox row and schedule exactly one db-scheduler task atomically.
     * 2. Duplicate deliveries do not create a second task or duplicate inbox row.
     * 3. Unsupported events persist an IGNORED audit record with no scheduled task.
     * 4. Malformed events fail safely before database mutation.
     * 5. If any database or scheduler step fails, the entire transaction rolls back.
     */
    @Transactional
    public IngestionResult ingest(String rawPayload) {
        ClassificationResult classification = eventClassifier.classify(rawPayload);

        if (classification.category() == ClassificationResult.Category.MALFORMED) {
            log.warn("Rejected malformed Stripe event: {}", classification.reason());
            throw new MalformedEventException(classification.reason());
        }

        StripeEventSnapshot snapshot = classification.snapshot();

        if (classification.category() == ClassificationResult.Category.UNSUPPORTED_TYPE ||
            classification.category() == ClassificationResult.Category.UNSUPPORTED_ACCOUNT) {

            log.info("Auditing unsupported Stripe event {} ({}) as IGNORED: {}",
                snapshot.providerIdentity().stripeEventId(),
                snapshot.eventType(),
                classification.reason()
            );

            StripeInboxEvent ignoredEvent = StripeInboxEvent.createIgnored(
                snapshot.providerIdentity(),
                snapshot.eventType(),
                snapshot.resourceId(),
                rawPayload,
                classification.reason()
            );

            InsertResult result = inboxRepository.insert(ignoredEvent);
            // No scheduled task is created for IGNORED events
            return new IngestionResult(
                IngestionOutcome.IGNORED,
                result == InsertResult.DUPLICATE
                    ? inboxRepository.findByProviderIdentity(snapshot.providerIdentity()).orElseThrow().getId()
                    : ignoredEvent.getId(),
                result == InsertResult.DUPLICATE
            );
        }

        // Category is SUPPORTED
        StripeInboxEvent pendingEvent = StripeInboxEvent.createNewPending(
            snapshot.providerIdentity(),
            snapshot.eventType(),
            snapshot.resourceId(),
            rawPayload
        );

        InsertResult insertResult = inboxRepository.insert(pendingEvent);

        if (insertResult == InsertResult.DUPLICATE) {
            log.info("Ignored duplicate delivery of Stripe event {}", snapshot.providerIdentity().stripeEventId());
            // Safe duplicate outcome: do NOT schedule a task
            return new IngestionResult(
                IngestionOutcome.DUPLICATE,
                inboxRepository.findByProviderIdentity(snapshot.providerIdentity()).orElseThrow().getId(),
                true
            );
        }

        // Newly accepted event: schedule db-scheduler task inside the same transaction
        log.info("Accepted new Stripe event {} (inboxId={}), staging scheduled task",
            snapshot.providerIdentity().stripeEventId(),
            pendingEvent.getId()
        );

        schedulerClient.schedule(
            StripeInboxTaskDefinitions.PROCESS_EVENT_TASK.instance(pendingEvent.getId().toString()),
            Instant.now()
        );

        return new IngestionResult(
            IngestionOutcome.ACCEPTED,
            pendingEvent.getId(),
            false
        );
    }
}
