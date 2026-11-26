package com.stripe.sample;

import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class Phase4UpgradeIntegrationTest extends SamplePostgresTestBase {
    @TempDir Path oldRelease;

    @Test
    void existingMerchantHistoryRequiresExplicitOutOfOrderUpgradeAndPreservesRows() throws Exception {
        for (String name : List.of("V1__create_stripe_inbox_table.sql", "V2__create_db_scheduler_table.sql",
                "V3__make_payload_nullable_add_purged_at.sql", "V100__create_sample_checkout_tables.sql",
                "V101__add_order_payment_state_and_customer_id.sql", "V102__add_order_mode_and_return_authorization.sql")) {
            try (var stream = getClass().getResourceAsStream("/db/migration/" + name)) {
                Files.copy(java.util.Objects.requireNonNull(stream), oldRelease.resolve(name));
            }
        }
        var source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).locations("filesystem:" + oldRelease).load().migrate();
        var jdbc = new JdbcTemplate(source);
        UUID order = UUID.randomUUID();
        jdbc.update("""
            INSERT INTO orders(id, order_number, checkout_session_id, customer_email, amount_cents, currency, status, created_at)
            VALUES (?, 'OLD-1', 'cs_old', 'fixture@example.com', 1200, 'usd', 'PENDING', clock_timestamp())
            """, order);
        assertThatThrownBy(() -> Flyway.configure().dataSource(source).load().migrate())
            .isInstanceOf(org.flywaydb.core.api.FlywayException.class);
        Flyway.configure().dataSource(source).outOfOrder(true).load().migrate();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE id=?", Integer.class, order)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name='stripe_inbox_events' AND column_name='dead_at'", Integer.class))
            .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT success FROM flyway_schema_history WHERE version='4'", Boolean.class)).isTrue();
    }
}
