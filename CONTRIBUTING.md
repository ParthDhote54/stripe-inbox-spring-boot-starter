# Contributing to Stripe Inbox for Spring Boot

Thank you for your interest in contributing. We follow an evidence-based engineering standard where all architecture claims must be proven with automated tests.

## Development Setup

### Prerequisites
- JDK 21 (Temurin or OpenJDK)
- Apache Maven 3.9+
- Docker Desktop / Docker Engine (for Testcontainers)

### Running Tests
Execute the complete test suite against real PostgreSQL Testcontainers:
```bash
mvn clean test
```

### Running the Critical T06 Rollback Test Independently
```bash
mvn test -pl starter -Dtest=T06AtomicRollbackIntegrationTest
```

### Building Jars
```bash
mvn clean package
```

## Engineering Rules
1. **No Mocks for Database Correctness:** All persistence, atomicity, and concurrency behavior must be verified against real PostgreSQL via Testcontainers.
2. **Architecture Decision Records:** Any non-trivial architectural change must be accompanied by an ADR in `docs/adr/`.
3. **Traceability:** Any new guarantee must be added to `docs/CLAIMS-TO-TESTS.md` with a passing automated test.
