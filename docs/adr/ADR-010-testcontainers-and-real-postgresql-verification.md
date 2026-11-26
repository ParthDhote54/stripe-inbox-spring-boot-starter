# ADR-010: Testcontainers for PostgreSQL Verification Instead of In-Memory H2

## Status
Accepted

## Context
Many Spring Boot projects use in-memory H2 for tests. However, our primary correctness and atomicity claims rely specifically on:
- PostgreSQL `INSERT ... ON CONFLICT (col1, col2, col3) DO NOTHING`
- PostgreSQL composite unique constraint NULL handling
- Real transaction rollback semantics across `TransactionAwareDataSourceProxy`
- Pinned `db-scheduler` PostgreSQL JDBC queries and type mapping

## Decision
All database and integration tests must run against real PostgreSQL using **Testcontainers (`postgres:16-alpine`)**. H2 is prohibited for database verification.

## Technical Reasoning
- H2's PostgreSQL compatibility mode does not accurately emulate PostgreSQL's conflict resolution, row locking, or transactional state abortion rules.
- Testcontainers ensures that every verified guarantee reflects the exact behavior that will run in production.

## Verification
- Verified across all repository integration tests (`FlywayMigrationIntegrationTest`, `StripeInboxRepositoryIntegrationTest`, `StripeInboxIngestionIntegrationTest`, `T06AtomicRollbackIntegrationTest`, `CheckoutEntitlementIdempotencyIntegrationTest`).
