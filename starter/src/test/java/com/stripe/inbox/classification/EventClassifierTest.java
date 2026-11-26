package com.stripe.inbox.classification;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EventClassifierTest {

    private EventClassifier classifier;

    @BeforeEach
    void setUp() {
        classifier = new EventClassifier(new ObjectMapper());
    }

    @Test
    @DisplayName("Supported checkout snapshot event is classified as SUPPORTED and fields extracted")
    void supportedCheckoutEventClassified() {
        String payload = """
            {
              "id": "evt_checkout_success_1",
              "type": "checkout.session.completed",
              "livemode": false,
              "data": {
                "object": {
                  "id": "cs_test_session_123"
                }
              }
            }
            """;

        ClassificationResult result = classifier.classify(payload);

        assertThat(result.category()).isEqualTo(ClassificationResult.Category.SUPPORTED);
        assertThat(result.snapshot()).isNotNull();
        assertThat(result.snapshot().providerIdentity().stripeEventId()).isEqualTo("evt_checkout_success_1");
        assertThat(result.snapshot().providerIdentity().stripeAccountId()).isEqualTo("_platform_");
        assertThat(result.snapshot().providerIdentity().livemode()).isFalse();
        assertThat(result.snapshot().eventType()).isEqualTo("checkout.session.completed");
        assertThat(result.snapshot().resourceId()).isEqualTo("cs_test_session_123");
    }

    @Test
    @DisplayName("Async payment succeeded and failed events are classified as SUPPORTED")
    void asyncPaymentEventsSupported() {
        String payloadSucceeded = """
            {
              "id": "evt_async_succeeded_1",
              "type": "checkout.session.async_payment_succeeded",
              "livemode": true,
              "data": {
                "object": {
                  "id": "cs_live_session_456"
                }
              }
            }
            """;

        ClassificationResult res1 = classifier.classify(payloadSucceeded);
        assertThat(res1.category()).isEqualTo(ClassificationResult.Category.SUPPORTED);
        assertThat(res1.snapshot().providerIdentity().livemode()).isTrue();

        String payloadFailed = """
            {
              "id": "evt_async_failed_1",
              "type": "checkout.session.async_payment_failed",
              "livemode": false,
              "data": {
                "object": {
                  "id": "cs_test_session_789"
                }
              }
            }
            """;

        ClassificationResult res2 = classifier.classify(payloadFailed);
        assertThat(res2.category()).isEqualTo(ClassificationResult.Category.SUPPORTED);
    }

    @Test
    @DisplayName("Valid event outside snapshot allowlist is classified as UNSUPPORTED_TYPE")
    void unsupportedEventTypeClassified() {
        String payload = """
            {
              "id": "evt_sub_created_1",
              "type": "customer.subscription.created",
              "livemode": false,
              "data": {
                "object": {
                  "id": "sub_123"
                }
              }
            }
            """;

        ClassificationResult result = classifier.classify(payload);

        assertThat(result.category()).isEqualTo(ClassificationResult.Category.UNSUPPORTED_TYPE);
        assertThat(result.snapshot()).isNotNull();
        assertThat(result.snapshot().eventType()).isEqualTo("customer.subscription.created");
        assertThat(result.reason()).contains("UNSUPPORTED_EVENT_TYPE");
    }

    @Test
    @DisplayName("Connect account event is classified as UNSUPPORTED_ACCOUNT")
    void connectAccountClassified() {
        String payload = """
            {
              "id": "evt_connect_1",
              "type": "checkout.session.completed",
              "livemode": false,
              "account": "acct_connect_partner_99",
              "data": {
                "object": {
                  "id": "cs_test_99"
                }
              }
            }
            """;

        ClassificationResult result = classifier.classify(payload);

        assertThat(result.category()).isEqualTo(ClassificationResult.Category.UNSUPPORTED_ACCOUNT);
        assertThat(result.reason()).contains("CONNECT_ACCOUNT_NOT_SUPPORTED");
    }

    @Test
    @DisplayName("Malformed payloads missing id or type are classified as MALFORMED")
    void malformedPayloadsClassified() {
        // Missing id
        ClassificationResult noId = classifier.classify("{\"type\":\"checkout.session.completed\"}");
        assertThat(noId.category()).isEqualTo(ClassificationResult.Category.MALFORMED);

        // Missing type
        ClassificationResult noType = classifier.classify("{\"id\":\"evt_123\"}");
        assertThat(noType.category()).isEqualTo(ClassificationResult.Category.MALFORMED);

        // Not valid JSON
        ClassificationResult badJson = classifier.classify("not a json string");
        assertThat(badJson.category()).isEqualTo(ClassificationResult.Category.MALFORMED);

        // Missing data.object.id for checkout event
        ClassificationResult missingResourceId = classifier.classify("""
            {
              "id": "evt_123",
              "type": "checkout.session.completed",
              "data": { "object": {} }
            }
            """);
        assertThat(missingResourceId.category()).isEqualTo(ClassificationResult.Category.MALFORMED);
    }
}
