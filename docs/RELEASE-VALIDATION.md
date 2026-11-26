# Release validation and worker transition

Start from the reviewed Phase 5 tree. Record the commit SHA, platform, build command and a sanitized result in the local release checkpoint. The November 26 Phase 5 report describes the historical working-tree runs. Use the candidate checkout for release results. [Phase 5 ownership review](PHASE-5-OWNERSHIP-REVIEW.md).

| Gate | Evidence for the candidate SHA |
|---|---|
| Git baseline | Reviewed staged paths, empty staged diff after the commit, and local commit SHA |
| Full build | `mvn clean verify --batch-mode` in a clean export or checkout, plus module totals and exit status |
| Linux recovery | Linux environment and OS suspend/resume mode in the Phase 5 log. The harness sends SIGSTOP/SIGCONT to fixture JVMs and checks the stopped state via `/proc` |
| Hosted CI | Successful Ubuntu job on the candidate SHA. On a pull request, record whether Actions tested the synthetic merge commit or the head SHA |
| Stripe sandbox | Signed deliveries from the approved test account, Checkout API version, order/inbox/entitlement assertions and duplicate delivery evidence. [Sandbox check](STRIPE-SANDBOX-E2E.md) |
| Worker rollout | Fresh startup, supported Flyway upgrades, paused-worker queue behavior, durable recovery and deployment-specific drain and rollback checks |

The Ubuntu workflow installs Java 21 and uses Docker-backed PostgreSQL Testcontainers. The pinned Testcontainers client defaults to Docker API 1.32. When the runner requires a newer API, the workflow passes the daemon's minimum supported version to docker-java through the Java system property `api.version`. This keeps the override in the test environment. The full build runs the Linux signal tests when on Linux. The separate T06 command repeats ingestion rollback independently. A Linux container on Docker Desktop provides Linux JVM evidence and records a different environment from hosted Ubuntu. [Docker API versioning](https://docs.docker.com/reference/api/engine/).

## Preflight and rollout

1. Record the deployed worker and ingress revisions, replica identities, worker feature flags, rollback artifact, and Flyway history. Collect counts of PENDING, PROCESSING, RETRYING, DEAD and terminal tasks awaiting cleanup using the safe projections in the operations guide. Join inbox UUID to scheduler task instance by the fixed task name. Investigate nonterminal rows missing a task, orphaned tasks, exhausted counts and overdue eligible work. [Operations guide](PHASE-4-OPERATIONS.md).
2. For existing V4 databases, Phase 5 requires no new migration. For starter V3 or shared merchant V102 history missing V4, validate on a copy first. Inspect all pending lower migrations. Shared history requires a deliberate out-of-order decision. The sample opts in. Do not edit applied checksums, reset reservations or clear persisted due times. `BoundedRetryMigrationIntegrationTest` and `Phase4UpgradeIntegrationTest` cover the supported paths.
3. Stop old schedulers and recovery callbacks before enabling the candidate. If ingress is separable, leave the tested atomic ingestion path running with scheduler execution disabled. Expect newly accepted events to remain PENDING with a task. During an incompatible schema transition or an ingress outage, let Stripe retry delivery rather than acknowledging without a durable handoff.
4. Verify the old deployment is at zero worker replicas or that all old processes have terminated. Check startup and shutdown records by revision and replica. Inspect `picked_by`, `last_heartbeat` and `version` on scheduled tasks. A stale picked row can outlive its process. Lack of recent heartbeats alone does not prove that all old workers stopped.
5. Bring up a candidate worker and confirm Flyway validation, task registration, and scheduler startup. Watch eligible PENDING/RETRYING work and aged picks progress without changing a future due time. Check that terminal rows stay terminal, successful terminal tasks are removed, and any exhausted interruption reaches DEAD without another reservation. Expand after the canary meets the environment's recovery target and rollback criteria.

The production defaults are a five-minute heartbeat, six missed heartbeats, dead scans every two heartbeat intervals, ten-second polling and bounded retry delays up to 30 minutes. Review the actual settings, worker shutdown grace period, PostgreSQL lock and connection timeouts, ingress retry horizon, expected backlog and recovery objective in the target environment. Alert on sustained overdue eligible work, nonterminal rows missing tasks, repeated recovery failures and unexpectedly retained terminal tasks. Do not use the fixture's millisecond settings as deployment values.

## Rollback

Pause candidate rollout if migrations fail, webhook acceptance loses its atomic handoff, due times change unexpectedly, or recovery stops progressing past the agreed threshold. Disable candidate scheduler execution and confirm all candidate worker processes have drained or stopped. Preserve queued tasks, provider identities, durable outcomes, generations, retry times and reservation counts.

If the approved prior binary supports the current V4 schema and bounded worker protocol, it can resume after the exclusive worker transition. Its old callback behavior reopens the race described in Phase 5. Record that loss of protection and choose ingress-only operation if it is unacceptable. For an incompatible binary, leave execution disabled until the approved fix or rollback artifact is available. Do not reverse an applied migration on a live queue as part of this worker rollback. Any database restore is a separate recovery procedure with its own acceptance and data-loss assessment.

Rehearse isolated fresh and upgrade cases before promotion. Test ingress with workers disabled, verify a signed fixture queues once, then run the candidate worker and observe durable queue recovery. A prior binary must be positively identified before claiming a binary rollback rehearsal. Production rollout still requires the approved deployment inventory, rollback artifact, backup/restore readiness and operational thresholds.
