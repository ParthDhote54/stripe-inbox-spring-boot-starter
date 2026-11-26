# Bounded processing: upgrade and investigation

Phase 4 defaults to eight **total committed reservations per inbox event**, including the initial reservation. A claim that commits before a process dies is consumed even if no Stripe response was obtained. This does not cap aggregate calls across different provider events, browser returns or future reconciliation.

```yaml
stripe:
  inbox:
    scheduler-execution-enabled: true
    stripe-api-key: ${STRIPE_API_KEY}
    retry:
      max-attempts: 8
      initial-delay: 30s
      max-delay: 30m
      multiplier: 2
```

Equal jitter is always applied: retry n's ceiling is capped exponential, and the chosen delay lies between half and all of that ceiling. Settings are policy defaults, not measured capacity recommendations. Valid bounds: 1–1000 reservations, delays 1ms–7d, maximum at least initial, finite multiplier 1–10. Do not use millisecond test settings in a production deployment.

## Upgrade an existing database deliberately

1. Inspect the backlog and existing attempt counts; changing policy can terminalize a high-count row on its next admission. No migration resets counters, reopens IGNORED/DEAD or fabricates legacy failure timestamps.
2. Stop/drain old unbounded worker deployments. Mixed protocols cannot establish the new global admission invariant. Keep provider identity and durable scheduler instructions intact.
3. Review migration history. In the sample's shared Flyway history, merchant migrations already reach V102. Starter V4 is lower-numbered and therefore needs explicitly reviewed `spring.flyway.out-of-order=true`. The sample enables this setting; the library does not silently customize a consumer's Flyway. Audit any other pending lower-numbered merchant migrations before enabling it.
4. Apply V4 alongside unchanged historical migrations. It adds latest safe failure fields, due/dead timestamps, dead reason and nonnegative counter constraints. Invalid legacy negative counters fail migration rather than being silently rewritten. Legacy DEAD rows can have unknown/null diagnostics.
5. Start only upgraded bounded workers. Verify failures become RETRYING with a durable due or DEAD, and terminal scheduler tasks disappear when cleanup is healthy.

The upgrade test builds the previous six-migration V102 database, verifies default validation refuses the pending V4, then applies V4 with the explicit policy while retaining a merchant row. The separate starter V3-to-V4 test preserves a historical DEAD row/count without inventing a timestamp. Out-of-order Flyway warnings are expected under this deliberately selected policy; they are not proof that arbitrary mixed migration orders are safe.

## Investigate using safe columns

Recent terminal work, bounded to 50 records:

```sql
SELECT id, status, attempt_count, lease_generation,
       failure_category, failure_code, failure_stage,
       last_failure_at, dead_at, dead_reason
FROM stripe_inbox_events
WHERE status = 'DEAD' AND dead_at IS NOT NULL
ORDER BY dead_at DESC, id DESC
LIMIT 50;
```

Do not paste payload, webhook signatures, raw last_error from a legacy deployment, customer fields or provider response bodies into logs/issues. The new writer stores canonical last_error codes, but does not scrub old free-text data or purge existing webhook payloads. Legacy DEAD rows with null timestamps need a separate bounded review by inbox ID.

Known inbox tasks awaiting retry or cleanup:

```sql
SELECT i.id, i.status, i.attempt_count, i.next_attempt_at,
       s.execution_time, s.picked, s.last_heartbeat, s.consecutive_failures
FROM stripe_inbox_events i
JOIN scheduled_tasks s ON s.task_name = 'stripe-inbox-process-event'
                     AND s.task_instance = i.id::text
ORDER BY s.execution_time, i.id
LIMIT 50;
```

Scheduler consecutive_failures is infrastructure history, not the business budget: preclaim failure, early delivery and dead revival can increase it without an inbox reservation. A terminal row with a retained task is a cleanup problem; normal revival can remove it without new business work. A nonterminal row without a task is a serious handoff/administrative inconsistency and is not repaired by a built-in reconciliation job.

## Interpret outcomes

- COMPLETED: database fulfillment committed or was already present. Remote effects still require their own idempotency/outbox.
- IGNORED: unsupported ingress or an expected non-fulfilling observation such as unpaid Checkout. It does not mean a pending merchant order will never be fulfilled by another trigger.
- DEAD/PERMANENT_FAILURE: accepted work failed merchant/resource validation. A Stripe 404 may be a wrong account/mode/configuration; inspect the association rather than declaring payment declined.
- DEAD/ATTEMPT_LIMIT: the last failed reservation reached the budget; failure_code retains its safe underlying cause.
- DEAD/RECOVERY_LIMIT: admission found an already-exhausted budget. The last reservation may have been interrupted or the row may predate the bounded policy. No extra Stripe call was made to guess the outcome.
- RETRYING: failure and due were committed. Early engine execution defers to the same due timestamp without incrementing.
- PROCESSING: a reservation is durable. On dead execution, a safe due is retained/established and recovery either reserves again or terminalizes the exhausted budget. Old workers are fenced by generation at protected outcome writes.

Malformed/orphan tasks are retained with ERROR-level code and SHA-256 fingerprint. They cannot be given a fabricated inbox DEAD row. Repair requires controlled operator investigation; this version has no automatic quarantine/replay API. Application fingerprints avoid raw corrupt task data, but third-party scheduler metadata/debug/SQL logging remains a deployment boundary.

## Recovery limits and release gates

No deletion is allowed merely because DEAD persistence failed. Database outages may therefore cause repeated infrastructure attempts or picked tasks until persistence/revival recovers. Default scheduler heartbeat is five minutes with six missed heartbeats; dead detection is not instantaneous, and test heartbeat intervals do not describe production recovery latency.

There is no supported manual replay endpoint or bare UPDATE recipe. Provider redelivery deduplicates and does not reopen DEAD. A future replay needs authorization, an audit reason, new-cycle/lifetime accounting and atomic enqueue; future reconciliation recovers known orders through shared fulfillment, not arbitrary unknown Stripe history.

Real child-JVM kills were tested with a fixture gateway, including kill before scheduler cleanup of committed terminal work. Live Stripe E2E, hosted Linux CI, network partitions, power/storage failure and full two-live-process stale resumption remain separate validation. Phase 5 has not been started or authorized by this milestone.
