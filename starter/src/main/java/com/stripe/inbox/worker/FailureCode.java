package com.stripe.inbox.worker;

/** Allowlisted operational diagnostics; never derive these values from exception text. */
public enum FailureCode {
    STRIPE_NETWORK(Category.TRANSIENT_STRIPE, false),
    STRIPE_RATE_LIMIT(Category.TRANSIENT_STRIPE, false),
    STRIPE_SERVER(Category.TRANSIENT_STRIPE, false),
    STRIPE_UNAVAILABLE(Category.TRANSIENT_STRIPE, false),
    STRIPE_AUTH(Category.CONFIGURATION, false),
    STRIPE_RESOURCE_NOT_FOUND(Category.VALIDATION, true),
    SESSION_ID_OR_MODE_MISMATCH(Category.VALIDATION, true),
    MERCHANT_VALIDATION_REJECTED(Category.VALIDATION, true),
    MERCHANT_NOT_READY(Category.VALIDATION, false),
    INVALID_INBOX_RESOURCE(Category.VALIDATION, true),
    DB_TRANSIENT(Category.TRANSIENT_DB, false),
    OUTCOME_WRITE_FAILED(Category.TRANSIENT_DB, false),
    SCHEDULER_WRITE_FAILED(Category.TRANSIENT_DB, false),
    UNEXPECTED_FAILURE(Category.UNKNOWN, false),
    WORKER_INTERRUPTED(Category.UNKNOWN, false),
    RECOVERY_LIMIT_REACHED(Category.UNKNOWN, true),
    STALE_LEASE(Category.STALE_LEASE, false),
    RETRY_NOT_DUE(Category.UNKNOWN, false),
    MALFORMED_TASK(Category.UNSUPPORTED, false),
    MISSING_INBOX(Category.UNSUPPORTED, false);

    public enum Category { TRANSIENT_STRIPE, TRANSIENT_DB, CONFIGURATION, VALIDATION, UNKNOWN, STALE_LEASE, UNSUPPORTED }

    private final Category category;
    private final boolean permanent;

    FailureCode(Category category, boolean permanent) {
        this.category = category;
        this.permanent = permanent;
    }

    public Category category() { return category; }
    public boolean permanent() { return permanent; }
}
