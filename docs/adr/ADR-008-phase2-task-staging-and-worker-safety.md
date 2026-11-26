# ADR-008: Phase 2 Task Staging and Worker Safety Boundary

## Status
Accepted

## Context
Phase 2 implements webhook acceptance and atomic handoff to `db-scheduler`. However, authoritative business fulfillment and worker execution belong to **Phase 3**.
We must avoid creating a misleading no-op worker that consumes tasks, marks inbox records `COMPLETED`, or silently discards pending work.

## Decision
1. In Phase 2, `SchedulerClient` is fully wired to schedule tasks transactionally into PostgreSQL table `scheduled_tasks`.
2. Background task execution polling by `db-scheduler` is disabled by default via `stripe.inbox.scheduler-execution-enabled: false`.
3. The registered task execution handler throws an explicit `UnsupportedOperationException("Phase 2 staging safety: Worker execution not yet activated until Phase 3.")`.

## Technical Reasoning
- Tasks scheduled in Phase 2 sit durably in `scheduled_tasks` with `execution_time <= NOW()`.
- When Phase 3 introduces the authoritative Checkout worker, it registers the fulfillment handler and enables scheduler execution without any schema changes or task identity redesign.
- No work is ever dropped or falsely marked completed during Phase 2.

## Verification
- Verified in `UnfinishedWorkerSafetyTest` in `sample-checkout-app`.
