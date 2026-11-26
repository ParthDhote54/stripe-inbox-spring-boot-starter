package com.stripe.inbox.repository;

import com.stripe.inbox.domain.InboxStatus;
import com.stripe.inbox.domain.ProviderEventIdentity;
import com.stripe.inbox.domain.StripeInboxEvent;
import com.stripe.inbox.domain.InboxProcessingState;
import com.stripe.inbox.worker.FailureCode;
import com.stripe.inbox.worker.FailureStage;
import java.time.Duration;
import java.time.Instant;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcStripeInboxRepository implements StripeInboxRepository {

    private static final String INSERT_SQL = """
        INSERT INTO stripe_inbox_events (
            id, stripe_account_id, livemode, stripe_event_id,
            event_type, resource_id, status, payload, payload_digest,
            received_at, attempt_count, lease_generation, last_error,
            ignored_reason, completed_at
        ) VALUES (
            ?, ?, ?, ?,
            ?, ?, ?, ?, ?,
            ?, ?, ?, ?,
            ?, ?
        )
        ON CONFLICT (stripe_account_id, livemode, stripe_event_id)
        DO NOTHING
        """;

    private static final String SELECT_BY_ID_SQL = """
        SELECT id, stripe_account_id, livemode, stripe_event_id,
               event_type, resource_id, status, payload, payload_digest,
               received_at, attempt_count, lease_generation, last_error,
               ignored_reason, completed_at, payload_purged_at
        FROM stripe_inbox_events
        WHERE id = ?
        """;

    private static final String SELECT_BY_IDENTITY_SQL = """
        SELECT id, stripe_account_id, livemode, stripe_event_id,
               event_type, resource_id, status, payload, payload_digest,
               received_at, attempt_count, lease_generation, last_error,
               ignored_reason, completed_at, payload_purged_at
        FROM stripe_inbox_events
        WHERE stripe_account_id = ? AND livemode = ? AND stripe_event_id = ?
        """;

    private static final String UPDATE_STATUS_SQL = """
        UPDATE stripe_inbox_events
        SET status = ?, completed_at = ?
        WHERE id = ? AND status = ?
        """;

    /**
     * TX2: Atomically claim the row for processing.
     * Increments attempt_count and lease_generation, sets status=PROCESSING.
     * Returns new lease_generation via the RETURNING clause.
     *
     * <p>Caller locks/reloads admission state first. PROCESSING recovery may supersede
     * a live worker; generation checks protect later outcomes. Budget and due guard
     * are repeated in SQL so a claim cannot bypass the admission invariant.
     */
    private static final String CLAIM_FOR_PROCESSING_SQL = """
        UPDATE stripe_inbox_events
        SET status           = 'PROCESSING',
            attempt_count    = attempt_count + 1,
            lease_generation = lease_generation + 1,
            next_attempt_at  = NULL
        WHERE id = ? AND status = ?
          AND attempt_count < ?
          AND (next_attempt_at IS NULL OR next_attempt_at <= clock_timestamp())
        RETURNING lease_generation
        """;

    /**
     * TX3: Take a pessimistic row lock and read lease_generation.
     * SELECT ... FOR UPDATE prevents another TX2 claim from winning between our
     * read and our write in the same TX3.
     */
    private static final String LOCK_READ_LEASE_SQL = """
        SELECT lease_generation
        FROM stripe_inbox_events
        WHERE id = ?
        FOR UPDATE
        """;

    private static final String MARK_COMPLETED_SQL = """
        UPDATE stripe_inbox_events
        SET status       = 'COMPLETED',
            completed_at = ?,
            next_attempt_at = NULL
        WHERE id = ? AND status = 'PROCESSING'
        """;

    private static final String MARK_IGNORED_SQL = """
        UPDATE stripe_inbox_events
        SET status        = 'IGNORED',
            ignored_reason = ?,
            completed_at  = ?, next_attempt_at = NULL
        WHERE id = ? AND status = 'PROCESSING'
        """;

    private static final String PROCESSING_STATE_SQL = """
        SELECT id, status, attempt_count, lease_generation, resource_id, livemode,
               next_attempt_at, failure_code, failure_stage, last_failure_at, dead_at, dead_reason,
               clock_timestamp() AS database_now
        FROM stripe_inbox_events WHERE id = ?
        """;

    private static final String COUNT_SQL = "SELECT COUNT(*) FROM stripe_inbox_events";

    private final JdbcTemplate jdbcTemplate;
    private final RowMapper<StripeInboxEvent> rowMapper = new StripeInboxEventRowMapper();

    public JdbcStripeInboxRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Override
    public InsertResult insert(StripeInboxEvent event) {
        int rowsAffected = jdbcTemplate.update(
            INSERT_SQL,
            event.getId(),
            event.getStripeAccountId(),
            event.isLivemode(),
            event.getStripeEventId(),
            event.getEventType(),
            event.getResourceId(),
            event.getStatus().name(),
            event.getPayload(),
            event.getPayloadDigest(),
            Timestamp.from(event.getReceivedAt()),
            event.getAttemptCount(),
            event.getLeaseGeneration(),
            event.getLastError(),
            event.getIgnoredReason(),
            event.getCompletedAt() != null ? Timestamp.from(event.getCompletedAt()) : null
        );

        return rowsAffected == 1 ? InsertResult.INSERTED : InsertResult.DUPLICATE;
    }

    @Override
    public Optional<StripeInboxEvent> findById(UUID id) {
        try {
            StripeInboxEvent event = jdbcTemplate.queryForObject(SELECT_BY_ID_SQL, rowMapper, id);
            return Optional.ofNullable(event);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<StripeInboxEvent> findByProviderIdentity(ProviderEventIdentity identity) {
        try {
            StripeInboxEvent event = jdbcTemplate.queryForObject(
                SELECT_BY_IDENTITY_SQL,
                rowMapper,
                identity.stripeAccountId(),
                identity.livemode(),
                identity.stripeEventId()
            );
            return Optional.ofNullable(event);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public boolean updateStatus(UUID id, InboxStatus currentStatus, InboxStatus newStatus) {
        if (newStatus == InboxStatus.DEAD || currentStatus == InboxStatus.DEAD) {
            throw new IllegalArgumentException("DEAD outcomes require guarded diagnostics; replay is not supported");
        }
        currentStatus.validateTransitionTo(newStatus);
        Timestamp completedAt = newStatus == InboxStatus.COMPLETED ? Timestamp.from(java.time.Instant.now()) : null;
        int rows = jdbcTemplate.update(UPDATE_STATUS_SQL, newStatus.name(), completedAt, id, currentStatus.name());
        return rows > 0;
    }

    @Override
    public Optional<Long> claimForProcessing(UUID id, InboxStatus currentStatus, int maxAttempts) {
        if (currentStatus != InboxStatus.PENDING && currentStatus != InboxStatus.RETRYING
                && currentStatus != InboxStatus.PROCESSING) {
            throw new IllegalArgumentException("Only pending, retrying or recovered processing events can be claimed");
        }
        // queryForObject returns null only if the RETURNING clause returns no rows
        // (i.e., the WHERE predicate matched zero rows — another worker won the race)
        try {
            Long newGeneration = jdbcTemplate.queryForObject(
                CLAIM_FOR_PROCESSING_SQL,
                Long.class,
                id,
                currentStatus.name(), maxAttempts
            );
            return Optional.ofNullable(newGeneration);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Long> lockAndReadLeaseGeneration(UUID id) {
        try {
            Long generation = jdbcTemplate.queryForObject(LOCK_READ_LEASE_SQL, Long.class, id);
            return Optional.ofNullable(generation);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public boolean markCompleted(UUID id) {
        int rows = jdbcTemplate.update(MARK_COMPLETED_SQL, Timestamp.from(java.time.Instant.now()), id);
        return rows > 0;
    }

    @Override
    public boolean markIgnored(UUID id, String reason) {
        int rows = jdbcTemplate.update(MARK_IGNORED_SQL, reason, Timestamp.from(java.time.Instant.now()), id);
        return rows > 0;
    }

    @Override
    public Optional<InboxProcessingState> findProcessingState(UUID id) {
        return processingState(id, false);
    }

    @Override
    public Optional<InboxProcessingState> lockProcessingState(UUID id) {
        return processingState(id, true);
    }

    private Optional<InboxProcessingState> processingState(UUID id, boolean lock) {
        return jdbcTemplate.query(PROCESSING_STATE_SQL + (lock ? " FOR UPDATE" : ""), (rs, row) -> {
            String code = rs.getString("failure_code");
            String stage = rs.getString("failure_stage");
            return new InboxProcessingState(rs.getObject("id", UUID.class), InboxStatus.valueOf(rs.getString("status")),
                rs.getInt("attempt_count"), rs.getLong("lease_generation"), rs.getString("resource_id"),
                rs.getBoolean("livemode"), instant(rs, "next_attempt_at"), code == null ? null : FailureCode.valueOf(code),
                stage == null ? null : FailureStage.valueOf(stage), instant(rs, "last_failure_at"),
                instant(rs, "dead_at"), rs.getString("dead_reason"), instant(rs, "database_now"));
        }, id).stream().findFirst();
    }

    @Override
    public boolean recordFailure(UUID id, long generation, FailureCode code, FailureStage stage,
            boolean dead, Duration delay) {
        return jdbcTemplate.update("""
            UPDATE stripe_inbox_events SET status = ?, failure_category = ?, failure_code = ?,
                failure_stage = ?, last_error = ?, last_failure_at = clock_timestamp(),
                next_attempt_at = CASE WHEN ? THEN NULL ELSE clock_timestamp() + ? * interval '1 millisecond' END,
                dead_at = CASE WHEN ? THEN clock_timestamp() ELSE NULL END,
                dead_reason = ?, lease_generation = lease_generation + ?
            WHERE id = ? AND status = 'PROCESSING' AND lease_generation = ?
            """, dead ? "DEAD" : "RETRYING", code.category().name(), code.name(), stage.name(), code.name(),
            dead, delay.toMillis(), dead, dead ? (code.permanent() ? "PERMANENT_FAILURE" : "ATTEMPT_LIMIT") : null,
            dead ? 1 : 0, id, generation) == 1;
    }

    @Override
    public boolean markExhausted(UUID id, long generation, int maxAttempts) {
        return jdbcTemplate.update("""
            UPDATE stripe_inbox_events SET status = 'DEAD', dead_at = clock_timestamp(),
                dead_reason = 'RECOVERY_LIMIT', next_attempt_at = NULL, lease_generation = lease_generation + 1,
                failure_category = COALESCE(failure_category, 'UNKNOWN'),
                failure_code = COALESCE(failure_code, 'RECOVERY_LIMIT_REACHED'),
                failure_stage = COALESCE(failure_stage, 'RECOVERY'),
                last_error = COALESCE(failure_code, 'RECOVERY_LIMIT_REACHED')
            WHERE id = ? AND lease_generation = ? AND attempt_count >= ?
                AND status IN ('PENDING', 'PROCESSING', 'RETRYING')
            """, id, generation, maxAttempts) == 1;
    }

    @Override
    public boolean deferRecovery(UUID id, long generation, Duration delay) {
        return jdbcTemplate.update("""
            UPDATE stripe_inbox_events SET next_attempt_at = clock_timestamp() + ? * interval '1 millisecond'
            WHERE id = ? AND lease_generation = ? AND next_attempt_at IS NULL
                AND status IN ('PENDING', 'PROCESSING', 'RETRYING')
            """, delay.toMillis(), id, generation) == 1;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    @Override
    public long count() {
        Long count = jdbcTemplate.queryForObject(COUNT_SQL, Long.class);
        return count != null ? count : 0L;
    }

    private static class StripeInboxEventRowMapper implements RowMapper<StripeInboxEvent> {
        @Override
        public StripeInboxEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
            UUID id = rs.getObject("id", UUID.class);
            String accountId = rs.getString("stripe_account_id");
            boolean livemode = rs.getBoolean("livemode");
            String eventId = rs.getString("stripe_event_id");
            String eventType = rs.getString("event_type");
            String resourceId = rs.getString("resource_id");
            InboxStatus status = InboxStatus.valueOf(rs.getString("status"));
            // payload is nullable after purge
            String payload = rs.getString("payload");
            String payloadDigest = rs.getString("payload_digest");
            Timestamp receivedAtTs = rs.getTimestamp("received_at");
            int attemptCount = rs.getInt("attempt_count");
            long leaseGeneration = rs.getLong("lease_generation");
            String lastError = rs.getString("last_error");
            String ignoredReason = rs.getString("ignored_reason");
            Timestamp completedAtTs = rs.getTimestamp("completed_at");
            Timestamp payloadPurgedAtTs = rs.getTimestamp("payload_purged_at");

            ProviderEventIdentity identity = ProviderEventIdentity.of(accountId, livemode, eventId);

            return new StripeInboxEvent(
                id,
                identity,
                eventType,
                resourceId,
                status,
                payload,          // may be null for purged events
                payloadDigest,
                receivedAtTs.toInstant(),
                attemptCount,
                leaseGeneration,
                lastError,
                ignoredReason,
                completedAtTs != null ? completedAtTs.toInstant() : null,
                payloadPurgedAtTs != null ? payloadPurgedAtTs.toInstant() : null
            );
        }
    }
}
