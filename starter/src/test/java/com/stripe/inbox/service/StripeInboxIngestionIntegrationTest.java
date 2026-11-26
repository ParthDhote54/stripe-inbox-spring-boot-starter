package com.stripe.inbox.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.stripe.inbox.classification.EventClassifier;
import com.stripe.inbox.domain.InboxStatus;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class StripeInboxIngestionIntegrationTest extends PostgresIntegrationTestBase {

    private static DataSource rawDataSource;
    private static DataSource transactionAwareDataSource;
    private static JdbcTemplate jdbcTemplate;
    private static StripeInboxRepository repository;
    private static SchedulerClient schedulerClient;
    private static EventClassifier eventClassifier;
    private static StripeInboxIngestionService ingestionService;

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

        transactionAwareDataSource = new TransactionAwareDataSourceProxy(rawDataSource);
        PlatformTransactionManager txManager = new DataSourceTransactionManager(rawDataSource);
        jdbcTemplate = new JdbcTemplate(rawDataSource);

        repository = new JdbcStripeInboxRepository(new JdbcTemplate(transactionAwareDataSource));
        schedulerClient = StripeInboxTaskDefinitions.createSchedulerClient(transactionAwareDataSource);
        eventClassifier = new EventClassifier(new ObjectMapper());

        ingestionService = new StripeInboxIngestionService(eventClassifier, repository, schedulerClient);
    }

    @BeforeEach
    void cleanTables() {
        jdbcTemplate.execute("TRUNCATE TABLE stripe_inbox_events");
        jdbcTemplate.execute("TRUNCATE TABLE scheduled_tasks");
    }

    @Test
    @DisplayName("Supported checkout event is accepted, inbox row PENDING, and task scheduled")
    void supportedEventAcceptedAndScheduled() {
        String payload = """
            {
              "id": "evt_checkout_live_1",
              "type": "checkout.session.completed",
              "livemode": false,
              "data": { "object": { "id": "cs_test_session_live_1" } }
            }
            """;

        IngestionResult result = ingestionService.ingest(payload);

        assertThat(result.outcome()).isEqualTo(IngestionOutcome.ACCEPTED);
        assertThat(result.duplicate()).isFalse();

        // Check inbox table
        Integer inboxRows = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM stripe_inbox_events WHERE id = ? AND status = 'PENDING'",
            Integer.class,
            result.inboxId()
        );
        assertThat(inboxRows).isEqualTo(1);

        // Check scheduled_tasks table
        Integer taskRows = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM scheduled_tasks WHERE task_name = ? AND task_instance = ?",
            Integer.class,
            StripeInboxTaskDefinitions.PROCESS_EVENT_TASK_NAME,
            result.inboxId().toString()
        );
        assertThat(taskRows).isEqualTo(1);
    }

    @Test
    @DisplayName("Duplicate delivery of supported event returns DUPLICATE and does not create second task")
    void duplicateDeliveryDoesNotCreateSecondTask() {
        String payload = """
            {
              "id": "evt_checkout_dup_1",
              "type": "checkout.session.completed",
              "livemode": false,
              "data": { "object": { "id": "cs_test_session_dup_1" } }
            }
            """;

        IngestionResult firstResult = ingestionService.ingest(payload);
        IngestionResult secondResult = ingestionService.ingest(payload);

        assertThat(firstResult.outcome()).isEqualTo(IngestionOutcome.ACCEPTED);
        assertThat(firstResult.duplicate()).isFalse();

        assertThat(secondResult.outcome()).isEqualTo(IngestionOutcome.DUPLICATE);
        assertThat(secondResult.duplicate()).isTrue();

        // Verify total row counts in both tables
        Integer totalInboxRows = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM stripe_inbox_events",
            Integer.class
        );
        Integer totalTaskRows = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM scheduled_tasks",
            Integer.class
        );

        assertThat(totalInboxRows).isEqualTo(1);
        assertThat(totalTaskRows).isEqualTo(1);
    }

    @Test
    @DisplayName("Unsupported valid event persists IGNORED row but does not schedule any task")
    void unsupportedEventAuditedWithoutTask() {
        String payload = """
            {
              "id": "evt_sub_unsupported_1",
              "type": "customer.subscription.created",
              "livemode": false,
              "data": { "object": { "id": "sub_test_1" } }
            }
            """;

        IngestionResult result = ingestionService.ingest(payload);

        assertThat(result.outcome()).isEqualTo(IngestionOutcome.IGNORED);
        assertThat(result.duplicate()).isFalse();

        // Verify row exists as IGNORED
        Integer ignoredRows = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM stripe_inbox_events WHERE id = ? AND status = 'IGNORED' AND ignored_reason LIKE 'UNSUPPORTED_EVENT_TYPE%'",
            Integer.class,
            result.inboxId()
        );
        assertThat(ignoredRows).isEqualTo(1);

        // Verify NO tasks were created
        Integer totalTasks = jdbcTemplate.queryForObject(
            "SELECT count(*) FROM scheduled_tasks",
            Integer.class
        );
        assertThat(totalTasks).isEqualTo(0);
    }
}
