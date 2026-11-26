package com.stripe.inbox.verification;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.inbox.testutil.StripeTestSignatureHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookSignatureVerifierTest {

    @Test
    void malformedHeaderComponentsAreControlledRejections() {
        var verifier = new WebhookSignatureVerifier(List.of("whsec_test"), 300);
        for (String header : List.of("t=nope,v1=abc", "t", "t=123,v1")) {
            assertThatThrownBy(() -> verifier.verify("{}", header))
                .isInstanceOf(com.stripe.exception.SignatureVerificationException.class);
        }
    }

    @Test
    void nonPositiveToleranceCannotDisableAgeValidation() {
        assertThatThrownBy(() -> new WebhookSignatureVerifier(List.of("secret"), 0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static final String SECRET_A = "whsec_test_secret_alpha_123456789";
    private static final String SECRET_B = "whsec_test_secret_beta_987654321";
    private static final String PAYLOAD = "{\"id\":\"evt_test_1\",\"type\":\"checkout.session.completed\"}";

    @Test
    @DisplayName("Valid signature with configured secret passes verification")
    void validSignaturePasses() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A), 300);
        String signatureHeader = StripeTestSignatureHelper.generateSignatureHeader(PAYLOAD, SECRET_A);

        assertThatCode(() -> verifier.verify(PAYLOAD, signatureHeader))
            .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Secret rotation: secondary secret in list passes verification")
    void secretRotationSecondarySecretPasses() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A, SECRET_B), 300);
        // Signed with second secret (e.g. newly rotated secret)
        String signatureHeader = StripeTestSignatureHelper.generateSignatureHeader(PAYLOAD, SECRET_B);

        assertThatCode(() -> verifier.verify(PAYLOAD, signatureHeader))
            .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Invalid signature is rejected")
    void invalidSignatureRejected() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A), 300);
        String wrongSignatureHeader = StripeTestSignatureHelper.generateSignatureHeader(PAYLOAD, "whsec_wrong_secret");

        assertThatThrownBy(() -> verifier.verify(PAYLOAD, wrongSignatureHeader))
            .isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    @DisplayName("Missing signature header is rejected")
    void missingSignatureHeaderRejected() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A), 300);

        assertThatThrownBy(() -> verifier.verify(PAYLOAD, null))
            .isInstanceOf(SignatureVerificationException.class);
        assertThatThrownBy(() -> verifier.verify(PAYLOAD, "  "))
            .isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    @DisplayName("Malformed signature header is rejected")
    void malformedSignatureHeaderRejected() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A), 300);

        assertThatThrownBy(() -> verifier.verify(PAYLOAD, "invalid_header_value"))
            .isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    @DisplayName("Expired or stale signature outside tolerance is rejected")
    void expiredSignatureRejected() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A), 300);
        // Signature timestamp is 1 hour in the past (outside 300s tolerance)
        long staleTimestamp = Instant.now().minusSeconds(3600).getEpochSecond();
        String staleSignatureHeader = StripeTestSignatureHelper.generateSignatureHeader(PAYLOAD, SECRET_A, staleTimestamp);

        assertThatThrownBy(() -> verifier.verify(PAYLOAD, staleSignatureHeader))
            .isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    @DisplayName("Raw payload alteration invalidates signature")
    void payloadMutationInvalidatesSignature() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A), 300);
        String signatureHeader = StripeTestSignatureHelper.generateSignatureHeader(PAYLOAD, SECRET_A);

        String tamperedPayload = "{\"id\":\"evt_test_1\",\"type\":\"checkout.session.completed\",\"tampered\":true}";

        assertThatThrownBy(() -> verifier.verify(tamperedPayload, signatureHeader))
            .isInstanceOf(SignatureVerificationException.class);
    }

    @Test
    @DisplayName("Payload whitespace alteration invalidates signature")
    void whitespaceMutationInvalidatesSignature() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(List.of(SECRET_A), 300);
        String signatureHeader = StripeTestSignatureHelper.generateSignatureHeader(PAYLOAD, SECRET_A);

        String modifiedWhitespacePayload = "{\n  \"id\": \"evt_test_1\",\n  \"type\": \"checkout.session.completed\"\n}";

        assertThatThrownBy(() -> verifier.verify(modifiedWhitespacePayload, signatureHeader))
            .isInstanceOf(SignatureVerificationException.class);
    }
}
