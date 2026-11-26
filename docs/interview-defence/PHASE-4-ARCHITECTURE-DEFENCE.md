# Phase 4 architecture defence

The approved choices are in PHASE-4-DESIGN-DECISIONS and ADR-012; executed evidence is in [the acceptance report](../SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md).

**Why not use the scheduler's maximum wrapper?** Its 15.4.2 implementation removes before its exhaustion callback. We reproduced the failure window against PostgreSQL: the callback's DEAD write fails and the instruction is already absent. Persisting DEAD first keeps both sides recoverable if cleanup fails afterward.

**What exactly is an attempt?** A committed reservation. Picking a task is not one, nor is invoking a failure callback. A claim that commits before the process dies consumes a reservation even if HTTP never completed. This is a defensible bound on durable admission, not an invented exact count of external calls.

**What if the last reservation crashes?** On recovery, the locked admission gate sees an exhausted count, commits DEAD/RECOVERY_LIMIT, advances generation and does not call Stripe again. That sacrifices an unused final opportunity rather than hiding a ninth call behind an eight-attempt setting. A worker still alive after false suspicion cannot commit protected writes after its generation is revoked.

**Why persist next due when the scheduler already has execution_time?** Application failure recording and engine rescheduling are separate commits. Dead revival can happen between them. Persisting due with RETRYING lets the adapter reuse the decision and lets admission reject early delivery without charging a reservation. The library still owns polling/locking/heartbeat; this is not a second scheduler.

**Why can anything retry forever?** A permanent database outage prevents durable terminal evidence. Removing work anyway loses recovery. Infrastructure/corrupt-target retention may therefore be indefinite, while valid inbox business reservations have a hard limit. Those are different claims and operational responsibilities.

**How do you avoid losing or leaking diagnostics?** The latest snapshot stores allowlisted category/code/stage, failure time and a separate dead reason. Claims preserve it. Outgoing application exceptions have no raw cause/suppressed chain. This does not scrub old free-text payloads or guarantee every third-party debug log is safe; deployment logging controls remain necessary.

**What was crash-tested?** Actual child JVMs using real scheduler engines and PostgreSQL were forcibly terminated during a fixture retrieval, after COMPLETED commit before removal, after DEAD commit before removal, and during the final reservation. Restart reads the same database. These tests do not simulate a real Stripe payment, network partition or storage power loss. Commit acknowledgement loss is injected after a real commit, not obtained by cutting the network.

**What about reconciliation and replay?** Neither is implemented here. Redelivery preserves provider identity and does not reopen DEAD. Future known-order reconciliation can recover validated business fulfillment through the same merchant service; it cannot be assumed to recreate arbitrary missing event history. Replay needs audited authorization and atomic re-enqueue, not a raw status update.

**Why did migration policy change in the sample?** Starter V4 can follow an already-applied merchant V102 in the shared history. The sample explicitly allows reviewed out-of-order migration, and a test proves both the default refusal and the controlled upgrade preserving rows. The library does not silently turn that policy on for every consumer.

**What is Phase 5 inheriting?** Existing generation checks plus a finite admission budget, durable retry plan and safe terminal cleanup. Phase 4 concurrency tests protect those invariants. Comparing fencing to optimistic/monotonic alternatives and two-live-process suspension/resumption remains Phase 5 work; it has not been performed or authorized here.
