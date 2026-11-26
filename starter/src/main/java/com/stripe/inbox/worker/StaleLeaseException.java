package com.stripe.inbox.worker;

/**
 * Thrown when a lease generation mismatch is detected in TX3.
 *
 * <p>This means another worker claimed and potentially completed the inbox event
 * between our TX2 (claim) and our TX3 (fulfillment). The correct response is
 * to roll back TX3 and not write any state. db-scheduler will reschedule if
 * the event is not already COMPLETED.
 *
 * <p>Interview: Why do we need this check?
 * db-scheduler provides at-least-once delivery by polling for tasks that are
 * overdue. Under a worker crash recovery scenario or a misconfigured polling
 * interval, two workers could both attempt to process the same inbox event.
 * TX2's conditional UPDATE is the primary race guard. The lease_generation
 * check in TX3 is the secondary guard: if TX2 succeeded for two workers
 * (which should not happen but is a belt-and-suspenders check), TX3 for the
 * slower worker will see a generation mismatch and bail out cleanly.
 */
public class StaleLeaseException extends RuntimeException {

    private final long capturedGeneration;
    private final long currentGeneration;

    public StaleLeaseException(long capturedGeneration, long currentGeneration) {
        super(String.format(
            "Stale lease detected: captured_generation=%d, current_generation=%d. " +
            "Another worker may have claimed this event concurrently. Rolling back TX3.",
            capturedGeneration, currentGeneration
        ));
        this.capturedGeneration = capturedGeneration;
        this.currentGeneration = currentGeneration;
    }

    public long getCapturedGeneration() { return capturedGeneration; }
    public long getCurrentGeneration() { return currentGeneration; }
}
