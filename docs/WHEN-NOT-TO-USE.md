# When a simpler or different design fits

Use a short idempotent synchronous webhook handler when Stripe redelivery and your operational needs make that sufficient. A durable inbox adds schema, scheduling and failure-state maintenance; it should solve a concrete recovery problem.

This implementation requires PostgreSQL and tests major 16. It does not establish PostgreSQL 14+ compatibility. It does not fulfill Connect events, abstract multiple providers, provide a general-purpose job queue, implement subscriptions/refunds, or support guest entitlements in the merchant sample.

If independent consumers, stream replay or measured workload requirements justify Kafka or another broker, a PostgreSQL outbox/CDC architecture is a valid alternative. Do not independently commit an inbox and publish a task without a recovery protocol. No measured throughput threshold determines when this design should be replaced.

Do not deploy this milestone assuming reconciliation, external-effect exactly-once behavior or full merchant authorization infrastructure exist. Bounded accepted-inbox reservations and DEAD outcomes are implemented; infrastructure cleanup and corrupt/orphan task retention can remain indefinite. Review the [guarantees](GUARANTEES.md), [upgrade instructions](PHASE-4-OPERATIONS.md) and [acceptance report](SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md).
