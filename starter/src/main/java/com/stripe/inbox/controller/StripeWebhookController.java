package com.stripe.inbox.controller;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.inbox.config.StripeInboxProperties;
import com.stripe.inbox.service.IngestionResult;
import com.stripe.inbox.service.MalformedEventException;
import com.stripe.inbox.service.StripeInboxIngestionService;
import com.stripe.inbox.verification.WebhookSignatureVerifier;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * Ingress webhook controller for Stripe webhooks.
 *
 * Enforces bounded request buffering, raw-body preservation,
 * signature verification, and maps service outcomes to HTTP responses.
 */
@RestController
public class StripeWebhookController {

    private static final Logger log = LoggerFactory.getLogger(StripeWebhookController.class);
    private static final String STRIPE_SIGNATURE_HEADER = "Stripe-Signature";

    private final StripeInboxProperties properties;
    private final WebhookSignatureVerifier signatureVerifier;
    private final StripeInboxIngestionService ingestionService;

    public StripeWebhookController(
        StripeInboxProperties properties,
        WebhookSignatureVerifier signatureVerifier,
        StripeInboxIngestionService ingestionService
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.signatureVerifier = Objects.requireNonNull(signatureVerifier, "signatureVerifier must not be null");
        this.ingestionService = Objects.requireNonNull(ingestionService, "ingestionService must not be null");
    }

    @PostMapping(
        value = "${stripe.inbox.webhook-path:/stripe/webhook}",
        consumes = MediaType.ALL_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<?> handleWebhook(HttpServletRequest request) {
        int maxBytes = properties.getMaxPayloadSizeBytes();

        // Check Content-Length header if provided
        long contentLength = request.getContentLengthLong();
        if (contentLength > maxBytes) {
            log.warn("Rejected webhook request: Content-Length {} exceeds max allowed {}", contentLength, maxBytes);
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Map.of("error", "Payload too large", "maxBytes", maxBytes));
        }

        // Bounded read of raw request bytes
        byte[] rawBytes;
        try (InputStream in = request.getInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            int totalRead = 0;
            while ((bytesRead = in.read(buffer)) != -1) {
                totalRead += bytesRead;
                if (totalRead > maxBytes) {
                    log.warn("Rejected webhook request: stream body exceeded max allowed {} bytes", maxBytes);
                    return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                        .body(Map.of("error", "Payload too large", "maxBytes", maxBytes));
                }
                out.write(buffer, 0, bytesRead);
            }
            rawBytes = out.toByteArray();
        } catch (Exception e) {
            log.error("Failed to read webhook request body", e);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "Failed to read request body"));
        }

        if (rawBytes.length == 0) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "Request body is empty"));
        }

        String signatureHeader = request.getHeader(STRIPE_SIGNATURE_HEADER);
        if (signatureHeader == null || signatureHeader.isBlank()) {
            log.warn("Rejected webhook request: missing {}", STRIPE_SIGNATURE_HEADER);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "Missing Stripe-Signature header"));
        }

        // Convert raw bytes directly to UTF-8 without modification
        String rawPayload = new String(rawBytes, StandardCharsets.UTF_8);

        // Verify signature
        try {
            signatureVerifier.verify(rawPayload, signatureHeader);
        } catch (SignatureVerificationException e) {
            log.warn("Rejected webhook request: signature verification failed");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "Invalid Stripe signature"));
        }

        // Ingest event atomically
        try {
            IngestionResult result = ingestionService.ingest(rawPayload);
            return ResponseEntity.ok(Map.of(
                "status", result.outcome().name().toLowerCase(),
                "inboxId", result.inboxId().toString(),
                "duplicate", result.duplicate()
            ));
        } catch (MalformedEventException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", e.getMessage()));
        }
    }
}
