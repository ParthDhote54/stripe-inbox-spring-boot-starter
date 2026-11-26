package com.stripe.inbox.testutil;

import org.apache.commons.codec.binary.Hex;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

public final class StripeTestSignatureHelper {

    private StripeTestSignatureHelper() {
    }

    public static String generateSignatureHeader(String payload, String secret) {
        return generateSignatureHeader(payload, secret, Instant.now().getEpochSecond());
    }

    public static String generateSignatureHeader(String payload, String secret, long timestampSeconds) {
        try {
            String toSign = timestampSeconds + "." + payload;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signatureBytes = mac.doFinal(toSign.getBytes(StandardCharsets.UTF_8));
            String signatureHex = Hex.encodeHexString(signatureBytes);
            return "t=" + timestampSeconds + ",v1=" + signatureHex;
        } catch (Exception e) {
            throw new RuntimeException("Failed to generate test Stripe signature", e);
        }
    }
}
