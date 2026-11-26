package com.stripe.sample;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.stripe.inbox.service.StripeInboxIngestionService;
import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
class ProductionIngestionAtomicityTest extends SamplePostgresTestBase {
    @Autowired StripeInboxIngestionService ingestion;
    @SpyBean SchedulerClient scheduler;
    JdbcTemplate independent;

    @BeforeEach
    void prepare() {
        independent = new JdbcTemplate(new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        independent.execute("TRUNCATE scheduled_tasks, stripe_inbox_events");
    }

    @Test
    void productionBeanCommitsBothAndReturnsPersistedDuplicateIdentity() {
        assertThat(AopUtils.isAopProxy(ingestion)).isTrue();
        var first = ingestion.ingest(payload("evt_prod_commit"));
        assertThat(ingestion.ingest(payload("evt_prod_commit")).inboxId()).isEqualTo(first.inboxId());
        assertCounts(1, 1);
    }

    @Test
    void failureAfterRealSchedulerInsertRollsBackBoth() {
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("after real enqueue");
        }).when(scheduler).schedule(any(), any(java.time.Instant.class));
        assertThatThrownBy(() -> ingestion.ingest(payload("evt_prod_rollback")))
            .isInstanceOf(IllegalStateException.class).hasMessage("after real enqueue");
        assertCounts(0, 0);
    }

    @Test
    void schedulerDatabaseFailureRollsBackInboxInsert() {
        independent.execute("ALTER TABLE scheduled_tasks ADD CONSTRAINT reject_task CHECK (false)");
        try {
            assertThatThrownBy(() -> ingestion.ingest(payload("evt_db_failure")))
                .isInstanceOf(RuntimeException.class);
            assertCounts(0, 0);
        } finally {
            independent.execute("ALTER TABLE scheduled_tasks DROP CONSTRAINT reject_task");
        }
    }

    private void assertCounts(int inbox, int tasks) {
        assertThat(independent.queryForObject("SELECT count(*) FROM stripe_inbox_events", Integer.class)).isEqualTo(inbox);
        assertThat(independent.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class)).isEqualTo(tasks);
    }

    static String payload(String id) {
        return """
            {"id":"%s","type":"checkout.session.completed","livemode":false,
             "data":{"object":{"id":"cs_prod"}}}
            """.formatted(id);
    }
}
