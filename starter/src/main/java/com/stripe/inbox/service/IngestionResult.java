package com.stripe.inbox.service;

import java.util.UUID;

public record IngestionResult(
    IngestionOutcome outcome,
    UUID inboxId,
    boolean duplicate
) {
}
