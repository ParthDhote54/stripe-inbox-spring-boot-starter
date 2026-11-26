package com.stripe.inbox.domain;

import org.apache.commons.codec.digest.DigestUtils;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Core domain entity representing an accepted Stripe event in the inbox.
 *
 * <p>Payload lifecycle:
 * <ul>
 *   <li>On insertion: payload is always non-null (required by {@link #createNewPending} and {@link #createIgnored}).</li>
 *   <li>After purge (Phase 4+): payload may be null. The inbox row is retained as a durable deduplication
 *       record. {@code payloadDigest} (SHA-256 hex) always identifies the original byte sequence.</li>
 *   <li>Workers should check {@link #isPayloadPurged()} before reading payload.</li>
 * </ul>
 */
public class StripeInboxEvent {

    private final UUID id;
    private final ProviderEventIdentity providerIdentity;
    private final String eventType;
    private final String resourceId;
    private InboxStatus status;
    private final String payload;           // nullable after payload purge (Phase 4+)
    private final String payloadDigest;     // always non-null; sha256hex of original payload bytes
    private final Instant receivedAt;
    private int attemptCount;
    private long leaseGeneration;
    private String lastError;
    private String ignoredReason;
    private Instant completedAt;
    private final Instant payloadPurgedAt;  // null until purge occurs

    public StripeInboxEvent(
        UUID id,
        ProviderEventIdentity providerIdentity,
        String eventType,
        String resourceId,
        InboxStatus status,
        String payload,
        String payloadDigest,
        Instant receivedAt,
        int attemptCount,
        long leaseGeneration,
        String lastError,
        String ignoredReason,
        Instant completedAt
    ) {
        this(id, providerIdentity, eventType, resourceId, status, payload, payloadDigest,
             receivedAt, attemptCount, leaseGeneration, lastError, ignoredReason, completedAt, null);
    }

    public StripeInboxEvent(
        UUID id,
        ProviderEventIdentity providerIdentity,
        String eventType,
        String resourceId,
        InboxStatus status,
        String payload,
        String payloadDigest,
        Instant receivedAt,
        int attemptCount,
        long leaseGeneration,
        String lastError,
        String ignoredReason,
        Instant completedAt,
        Instant payloadPurgedAt
    ) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.providerIdentity = Objects.requireNonNull(providerIdentity, "providerIdentity must not be null");
        this.eventType = Objects.requireNonNull(eventType, "eventType must not be null");
        this.resourceId = resourceId;
        this.status = Objects.requireNonNull(status, "status must not be null");
        // payload may be null for purged events only. payloadDigest must always be present.
        this.payload = payload;
        this.payloadDigest = Objects.requireNonNull(payloadDigest, "payloadDigest must not be null");
        this.receivedAt = Objects.requireNonNull(receivedAt, "receivedAt must not be null");
        this.attemptCount = attemptCount;
        this.leaseGeneration = leaseGeneration;
        this.lastError = lastError;
        this.ignoredReason = ignoredReason;
        this.completedAt = completedAt;
        this.payloadPurgedAt = payloadPurgedAt;
    }

    public static StripeInboxEvent createNewPending(
        ProviderEventIdentity providerIdentity,
        String eventType,
        String resourceId,
        String payload
    ) {
        Objects.requireNonNull(payload, "payload must not be null on new event insertion");
        return new StripeInboxEvent(
            UUID.randomUUID(),
            providerIdentity,
            eventType,
            resourceId,
            InboxStatus.PENDING,
            payload,
            calculateDigest(payload),
            Instant.now(),
            0,
            0L,
            null,
            null,
            null,
            null
        );
    }

    public static StripeInboxEvent createIgnored(
        ProviderEventIdentity providerIdentity,
        String eventType,
        String resourceId,
        String payload,
        String ignoredReason
    ) {
        Objects.requireNonNull(payload, "payload must not be null on ignored event insertion");
        return new StripeInboxEvent(
            UUID.randomUUID(),
            providerIdentity,
            eventType,
            resourceId,
            InboxStatus.IGNORED,
            payload,
            calculateDigest(payload),
            Instant.now(),
            0,
            0L,
            null,
            ignoredReason,
            null,
            null
        );
    }

    public static String calculateDigest(String payload) {
        Objects.requireNonNull(payload, "payload must not be null");
        return DigestUtils.sha256Hex(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public void transitionTo(InboxStatus newStatus) {
        this.status.validateTransitionTo(newStatus);
        this.status = newStatus;
        if (newStatus == InboxStatus.COMPLETED) {
            this.completedAt = Instant.now();
        }
    }

    /** Returns true if payload has been purged (null) but the deduplication record survives. */
    public boolean isPayloadPurged() {
        return payload == null;
    }

    public UUID getId() {
        return id;
    }

    public ProviderEventIdentity getProviderIdentity() {
        return providerIdentity;
    }

    public String getStripeAccountId() {
        return providerIdentity.stripeAccountId();
    }

    public boolean isLivemode() {
        return providerIdentity.livemode();
    }

    public String getStripeEventId() {
        return providerIdentity.stripeEventId();
    }

    public String getEventType() {
        return eventType;
    }

    public String getResourceId() {
        return resourceId;
    }

    public InboxStatus getStatus() {
        return status;
    }

    /**
     * Returns the raw JSON payload, or null if the payload has been purged.
     * Always call {@link #isPayloadPurged()} before using this value in processing.
     */
    public String getPayload() {
        return payload;
    }

    public String getPayloadDigest() {
        return payloadDigest;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }

    public int getAttemptCount() {
        return attemptCount;
    }

    public long getLeaseGeneration() {
        return leaseGeneration;
    }

    public String getLastError() {
        return lastError;
    }

    public String getIgnoredReason() {
        return ignoredReason;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public Instant getPayloadPurgedAt() {
        return payloadPurgedAt;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
    }

    public void incrementAttemptCount() {
        this.attemptCount++;
    }

    public void incrementLeaseGeneration() {
        this.leaseGeneration++;
    }
}
