package com.stripe.inbox.repository;

import com.stripe.inbox.testutil.PostgresIntegrationTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class BoundedRetryMigrationIntegrationTest extends PostgresIntegrationTestBase {
    @Test
    void upgradePreservesHistoricalCountsAndDoesNotInventTerminalTimestamps() {
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).target("3").load().migrate();
        var jdbc = new JdbcTemplate(source);
        UUID id = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO stripe_inbox_events (id, stripe_account_id, livemode, stripe_event_id, event_type,
                status, payload, payload_digest, received_at, attempt_count, lease_generation)
            VALUES (?, '_platform_', false, 'evt_legacy', 'checkout.session.completed',
                'DEAD', '{}', repeat('a', 64), clock_timestamp(), 12, 12)
            """, id);
        Flyway.configure().dataSource(source).load().migrate();
        var state = new JdbcStripeInboxRepository(jdbc).findProcessingState(id).orElseThrow();
        assertThat(state.attempts()).isEqualTo(12);
        assertThat(state.deadAt()).isNull();
        assertThat(state.failureCode()).isNull();
        assertThatThrownBy(() -> jdbc.update("UPDATE stripe_inbox_events SET attempt_count = -1 WHERE id = ?", id))
            .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }
}
