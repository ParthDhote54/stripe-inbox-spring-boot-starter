package com.stripe.inbox.worker;

import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.BadSqlGrammarException;

import java.time.Duration;

import static org.assertj.core.api.Assertions.*;

class CheckoutRetryPolicyTest {
    @Test
    void equalJitterExponentAndCapHaveDeterministicBounds() {
        var lower = policy(0);
        var upper = policy(Math.nextDown(1.0));
        assertThat(lower.delay(1)).isEqualTo(Duration.ofSeconds(15));
        assertThat(upper.delay(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(lower.delay(3)).isEqualTo(Duration.ofMinutes(1));
        assertThat(upper.delay(Integer.MAX_VALUE)).isEqualTo(Duration.ofMinutes(30));
        assertThat(lower.delay(Integer.MAX_VALUE)).isEqualTo(Duration.ofMinutes(15));
    }

    @Test
    void invalidSettingsFailBeforeExecution() {
        assertThatThrownBy(() -> new CheckoutRetryPolicy(0, Duration.ofSeconds(1), Duration.ofSeconds(1), 2))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CheckoutRetryPolicy(2, Duration.ZERO, Duration.ofSeconds(1), 2))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CheckoutRetryPolicy(2, Duration.ofSeconds(2), Duration.ofSeconds(1), 2))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CheckoutRetryPolicy(2, Duration.ofSeconds(1), Duration.ofDays(8), 2))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CheckoutRetryPolicy(2, Duration.ofSeconds(1), Duration.ofDays(1), Double.NaN))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void classificationDoesNotTreatAllSqlFailuresAsTransientAndNeverLeaksChains() {
        assertThat(ProcessingFailure.classify(new CannotAcquireLockException("private bind value")))
            .isEqualTo(FailureCode.DB_TRANSIENT);
        assertThat(ProcessingFailure.classify(new BadSqlGrammarException("private", "private", null)))
            .isEqualTo(FailureCode.UNEXPECTED_FAILURE);
        assertThat(ProcessingFailure.classify(new org.springframework.jdbc.UncategorizedSQLException(
            "private", "private", new java.sql.SQLException("private", "55P03"))))
            .isEqualTo(FailureCode.DB_TRANSIENT);
        var signal = new TransientStripeException("sk_live_private", new RuntimeException("email@example.com"));
        signal.addSuppressed(new RuntimeException("Stripe-Signature private"));
        assertThat(signal.getMessage()).isEqualTo("STRIPE_UNAVAILABLE");
        assertThat(signal.getCause()).isNull();
        assertThat(signal.getSuppressed()).isEmpty();
    }

    @Test
    void interruptionIsPreservedWithoutSerializingTheCause() {
        try {
            assertThat(ProcessingFailure.classify(new RuntimeException(new InterruptedException("private"))))
                .isEqualTo(FailureCode.WORKER_INTERRUPTED);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private CheckoutRetryPolicy policy(double draw) {
        return new CheckoutRetryPolicy(8, Duration.ofSeconds(30), Duration.ofMinutes(30), 2, () -> draw);
    }
}
