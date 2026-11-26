package com.stripe.inbox.service;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.stripe.inbox.domain.ProviderEventIdentity;
import com.stripe.inbox.domain.StripeInboxEvent;
import com.stripe.inbox.repository.JdbcStripeInboxRepository;
import com.stripe.inbox.repository.StripeInboxRepository;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import com.stripe.inbox.testutil.PostgresIntegrationTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * T06 — MANDATORY ATOMIC ROLLBACK PROOF
 *
 * Verifies that inbox record insertion and db-scheduler task persistence
 * participate in the same physical PostgreSQL transaction.
 *
 * Neither record may remain if the transaction rolls back.
 * Both records must persist if the transaction commits.
 */
class T06AtomicRollbackIntegrationTest extends PostgresIntegrationTestBase {

    private static DataSource rawDataSource;
    private static DataSource transactionAwareDataSource;
    private static PlatformTransactionManager transactionManager;
    private static TransactionTemplate transactionTemplate;
    private static JdbcTemplate independentJdbcTemplate;
    private static StripeInboxRepository repository;
    private static SchedulerClient schedulerClient;

    @BeforeAll
    static void initEnvironment() {
        rawDataSource = new DriverManagerDataSource(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword()
        );

        Flyway flyway = Flyway.configure()
            .dataSource(rawDataSource)
            .locations("classpath:db/migration")
            .cleanDisabled(false)
            .load();
        flyway.migrate();

        // Wrap DataSource in Spring's TransactionAwareDataSourceProxy
        transactionAwareDataSource = new TransactionAwareDataSourceProxy(rawDataSource);
        transactionManager = new DataSourceTransactionManager(rawDataSource);
        transactionTemplate = new TransactionTemplate(transactionManager);

        // Components participate in Spring transactions via transactionAwareDataSource
        repository = new JdbcStripeInboxRepository(new JdbcTemplate(transactionAwareDataSource));
        schedulerClient = StripeInboxTaskDefinitions.createSchedulerClient(transactionAwareDataSource);

        // Independent JdbcTemplate for post-transaction verification
        independentJdbcTemplate = new JdbcTemplate(rawDataSource);
    }

    @BeforeEach
    void cleanTables() {
        independentJdbcTemplate.execute("TRUNCATE TABLE stripe_inbox_events");
        independentJdbcTemplate.execute("TRUNCATE TABLE scheduled_tasks");
    }

    @Test
    @DisplayName("T06.1 - Successful transaction commit: both inbox record and scheduled task persist in PostgreSQL")
    void successfulTransactionPersistsBoth() {
        UUID inboxId = UUID.randomUUID();
        ProviderEventIdentity identity = ProviderEventIdentity.of(null, false, "evt_commit_test_1");
        String payload = "{\"id\":\"evt_commit_test_1\",\"type\":\"checkout.session.completed\"}";

        StripeInboxEvent event = new StripeInboxEvent(
            inboxId,
            identity,
            "checkout.session.completed",
            "cs_commit_1",
            com.stripe.inbox.domain.InboxStatus.PENDING,
            payload,
            StripeInboxEvent.calculateDigest(payload),
            Instant.now(),
            0,
            0L,
            null,
            null,
            null
        );

        transactionTemplate.execute(status -> {
            repository.insert(event);
            schedulerClient.schedule(
                StripeInboxTaskDefinitions.PROCESS_EVENT_TASK.instance(inboxId.toString()),
                Instant.now()
            );
            return true;
        });

        // Query independently on a separate unmanaged connection
        Integer inboxCount = independentJdbcTemplate.queryForObject(
            "SELECT count(*) FROM stripe_inbox_events WHERE id = ?",
            Integer.class,
            inboxId
        );
        Integer taskCount = independentJdbcTemplate.queryForObject(
            "SELECT count(*) FROM scheduled_tasks WHERE task_name = ? AND task_instance = ?",
            Integer.class,
            StripeInboxTaskDefinitions.PROCESS_EVENT_TASK_NAME,
            inboxId.toString()
        );

        assertThat(inboxCount).isEqualTo(1);
        assertThat(taskCount).isEqualTo(1);
    }

    @Test
    @DisplayName("T06.2 - Forced rollback: both inbox record and scheduled task are completely rolled back")
    void forcedRollbackRemovesBothRecords() {
        UUID inboxId = UUID.randomUUID();
        ProviderEventIdentity identity = ProviderEventIdentity.of(null, false, "evt_rollback_test_1");
        String payload = "{\"id\":\"evt_rollback_test_1\",\"type\":\"checkout.session.completed\"}";

        StripeInboxEvent event = new StripeInboxEvent(
            inboxId,
            identity,
            "checkout.session.completed",
            "cs_rollback_1",
            com.stripe.inbox.domain.InboxStatus.PENDING,
            payload,
            StripeInboxEvent.calculateDigest(payload),
            Instant.now(),
            0,
            0L,
            null,
            null,
            null
        );

        assertThatThrownBy(() -> {
            transactionTemplate.execute(status -> {
                // 1. Insert inbox record
                repository.insert(event);

                // 2. Schedule db-scheduler task via actual SchedulerClient
                schedulerClient.schedule(
                    StripeInboxTaskDefinitions.PROCESS_EVENT_TASK.instance(inboxId.toString()),
                    Instant.now()
                );

                // 3. Deliberately force an exception before transaction commit
                throw new IllegalStateException("Simulated application failure after task scheduling");
            });
        }).isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Simulated application failure");

        // Query independently on a separate unmanaged connection after rollback
        Integer inboxCount = independentJdbcTemplate.queryForObject(
            "SELECT count(*) FROM stripe_inbox_events WHERE id = ?",
            Integer.class,
            inboxId
        );
        Integer taskCount = independentJdbcTemplate.queryForObject(
            "SELECT count(*) FROM scheduled_tasks WHERE task_name = ? AND task_instance = ?",
            Integer.class,
            StripeInboxTaskDefinitions.PROCESS_EVENT_TASK_NAME,
            inboxId.toString()
        );

        // Verification proof: neither row survived the transaction rollback
        assertThat(inboxCount).as("Inbox event must be rolled back").isEqualTo(0);
        assertThat(taskCount).as("Scheduled task must be rolled back").isEqualTo(0);
    }
}
