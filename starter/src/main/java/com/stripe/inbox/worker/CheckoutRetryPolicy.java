package com.stripe.inbox.worker;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/** Finite reservation budget plus capped exponential equal jitter. */
public final class CheckoutRetryPolicy {
    private final int maxAttempts;
    private final long initialMillis;
    private final long maxMillis;
    private final double multiplier;
    private final DoubleSupplier random;

    public CheckoutRetryPolicy(int maxAttempts, Duration initialDelay, Duration maxDelay, double multiplier) {
        this(maxAttempts, initialDelay, maxDelay, multiplier, () -> ThreadLocalRandom.current().nextDouble());
    }

    public CheckoutRetryPolicy(int maxAttempts, Duration initialDelay, Duration maxDelay,
            double multiplier, DoubleSupplier random) {
        if (maxAttempts < 1 || maxAttempts > 1000) throw new IllegalArgumentException("max-attempts must be 1..1000");
        Objects.requireNonNull(initialDelay);
        Objects.requireNonNull(maxDelay);
        if (initialDelay.compareTo(Duration.ofMillis(1)) < 0 || maxDelay.compareTo(initialDelay) < 0
                || maxDelay.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException("Retry delays must be 1ms..7d with maximum >= initial");
        }
        if (!Double.isFinite(multiplier) || multiplier < 1 || multiplier > 10) {
            throw new IllegalArgumentException("Retry multiplier must be finite and 1..10");
        }
        this.maxAttempts = maxAttempts;
        this.initialMillis = initialDelay.toMillis();
        this.maxMillis = maxDelay.toMillis();
        this.multiplier = multiplier;
        this.random = Objects.requireNonNull(random);
    }

    public int maxAttempts() { return maxAttempts; }
    public Duration maxDelay() { return Duration.ofMillis(maxMillis); }

    public Duration delay(int failedReservation) {
        long ceiling = initialMillis;
        for (int n = 1; n < Math.min(Math.max(1, failedReservation), 1000) && ceiling < maxMillis; n++) {
            ceiling = (long) Math.min(maxMillis, Math.ceil(ceiling * multiplier));
        }
        long floor = Math.max(1, (ceiling + 1) / 2);
        double draw = random.getAsDouble();
        if (draw < 0 || draw >= 1 || !Double.isFinite(draw)) throw new IllegalStateException("Invalid jitter source");
        return Duration.ofMillis(floor + (long) (draw * (ceiling - floor + 1)));
    }
}
