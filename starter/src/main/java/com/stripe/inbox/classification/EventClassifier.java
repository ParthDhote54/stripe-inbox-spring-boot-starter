package com.stripe.inbox.classification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.inbox.domain.ProviderEventIdentity;

import java.util.Objects;
import java.util.Set;

/**
 * Classifies incoming Stripe event payloads into supported snapshot events,
 * unsupported event types, unsupported account contexts, or malformed data.
 *
 * Uses JSON tree parsing to avoid fragile deserialization coupling to full typed SDK models.
 */
public class EventClassifier {

    public static final Set<String> SUPPORTED_CHECKOUT_EVENTS = Set.of(
        "checkout.session.completed",
        "checkout.session.async_payment_succeeded",
        "checkout.session.async_payment_failed"
    );

    private final ObjectMapper objectMapper;

    public EventClassifier(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public ClassificationResult classify(String rawPayload) {
        if (rawPayload == null || rawPayload.isBlank()) {
            return ClassificationResult.malformed("Payload is empty or blank");
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(rawPayload);
        } catch (Exception e) {
            return ClassificationResult.malformed("Payload is not valid JSON: " + e.getMessage());
        }

        if (root == null || !root.isObject()) {
            return ClassificationResult.malformed("Payload JSON must be an object");
        }

        JsonNode idNode = root.get("id");
        if (idNode == null || !idNode.isTextual() || idNode.asText().isBlank()) {
            return ClassificationResult.malformed("Missing or invalid required 'id' field");
        }
        String eventId = idNode.asText().trim();

        JsonNode typeNode = root.get("type");
        if (typeNode == null || !typeNode.isTextual() || typeNode.asText().isBlank()) {
            return ClassificationResult.malformed("Missing or invalid required 'type' field");
        }
        String eventType = typeNode.asText().trim();

        boolean livemode = root.has("livemode") && root.get("livemode").asBoolean(false);

        String accountId = null;
        if (root.hasNonNull("account")) {
            String rawAccount = root.get("account").asText().trim();
            if (!rawAccount.isBlank() && !rawAccount.equalsIgnoreCase("platform")) {
                accountId = rawAccount;
            }
        }

        // Extract resource object ID if present (e.g., cs_test_...)
        String resourceId = null;
        JsonNode dataNode = root.get("data");
        if (dataNode != null && dataNode.isObject()) {
            JsonNode objectNode = dataNode.get("object");
            if (objectNode != null && objectNode.isObject()) {
                JsonNode resourceIdNode = objectNode.get("id");
                if (resourceIdNode != null && resourceIdNode.isTextual()) {
                    resourceId = resourceIdNode.asText().trim();
                }
            }
        }

        StripeEventSnapshot snapshot = StripeEventSnapshot.of(
            accountId,
            livemode,
            eventId,
            eventType,
            resourceId
        );

        // Check for unsupported Connect account context
        if (accountId != null && !accountId.equals(ProviderEventIdentity.PLATFORM_ACCOUNT_ID)) {
            return ClassificationResult.unsupportedAccount(
                snapshot,
                "CONNECT_ACCOUNT_NOT_SUPPORTED"
            );
        }

        // Check if event type is in the approved snapshot allowlist
        if (!SUPPORTED_CHECKOUT_EVENTS.contains(eventType)) {
            return ClassificationResult.unsupportedType(
                snapshot,
                "UNSUPPORTED_EVENT_TYPE: " + eventType
            );
        }

        // Verify resource ID is present for supported checkout snapshot events
        if (resourceId == null || resourceId.isBlank()) {
            return ClassificationResult.malformed(
                "Supported checkout snapshot event is missing nested data.object.id"
            );
        }

        return ClassificationResult.supported(snapshot);
    }
}
