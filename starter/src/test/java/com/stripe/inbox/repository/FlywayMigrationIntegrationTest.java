package com.stripe.inbox.repository;

import com.stripe.inbox.testutil.PostgresIntegrationTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayMigrationIntegrationTest extends PostgresIntegrationTestBase {

    @Test
    @DisplayName("Fresh migrations apply cleanly to empty PostgreSQL and create required tables and constraints")
    void migrationsApplyCleanly() {
        DataSource dataSource = new DriverManagerDataSource(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword()
        );

        Flyway flyway = Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .cleanDisabled(false)
            .load();

        flyway.migrate();

        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);

        // Verify stripe_inbox_events table exists
        Integer inboxTableCount = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_name = 'stripe_inbox_events'",
            Integer.class
        );
        assertThat(inboxTableCount).isEqualTo(1);

        // Verify scheduled_tasks table exists
        Integer schedulerTableCount = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_name = 'scheduled_tasks'",
            Integer.class
        );
        assertThat(schedulerTableCount).isEqualTo(1);

        // Verify unique constraint on (stripe_account_id, livemode, stripe_event_id)
        List<Map<String, Object>> constraints = jdbcTemplate.queryForList("""
            SELECT tc.constraint_name, tc.constraint_type
            FROM information_schema.table_constraints tc
            WHERE tc.table_name = 'stripe_inbox_events' AND tc.constraint_type = 'UNIQUE'
            """);
        assertThat(constraints).isNotEmpty();
        assertThat(constraints.stream().anyMatch(c -> "uq_stripe_inbox_provider_event".equals(c.get("constraint_name"))))
            .isTrue();

        // Verify check constraint on status
        List<Map<String, Object>> checkConstraints = jdbcTemplate.queryForList("""
            SELECT tc.constraint_name
            FROM information_schema.table_constraints tc
            WHERE tc.table_name = 'stripe_inbox_events' AND tc.constraint_type = 'CHECK'
            """);
        assertThat(checkConstraints.stream().anyMatch(c -> "chk_stripe_inbox_status".equals(c.get("constraint_name"))))
            .isTrue();
    }
}
