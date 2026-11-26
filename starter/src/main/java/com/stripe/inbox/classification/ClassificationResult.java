package com.stripe.inbox.classification;

public record ClassificationResult(
    Category category,
    StripeEventSnapshot snapshot,
    String reason
) {
    public enum Category {
        SUPPORTED,
        UNSUPPORTED_TYPE,
        UNSUPPORTED_ACCOUNT,
        MALFORMED
    }

    public static ClassificationResult supported(StripeEventSnapshot snapshot) {
        return new ClassificationResult(Category.SUPPORTED, snapshot, null);
    }

    public static ClassificationResult unsupportedType(StripeEventSnapshot snapshot, String reason) {
        return new ClassificationResult(Category.UNSUPPORTED_TYPE, snapshot, reason);
    }

    public static ClassificationResult unsupportedAccount(StripeEventSnapshot snapshot, String reason) {
        return new ClassificationResult(Category.UNSUPPORTED_ACCOUNT, snapshot, reason);
    }

    public static ClassificationResult malformed(String reason) {
        return new ClassificationResult(Category.MALFORMED, null, reason);
    }
}
