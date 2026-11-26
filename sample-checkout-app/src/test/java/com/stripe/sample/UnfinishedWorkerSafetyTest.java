package com.stripe.sample;

import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import org.springframework.jdbc.core.JdbcTemplate;
import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import static org.awaitility.Awaitility.await;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.stripe.inbox.config.StripeInboxProperties;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class UnfinishedWorkerSafetyTest extends SamplePostgresTestBase {

    @Autowired
    private StripeInboxProperties properties;

    @Autowired
    private OneTimeTask<Void> stripeInboxProcessEventTask;

    @Autowired DataSource dataSource;
    @Autowired SchedulerClient client;
    @Autowired JdbcTemplate jdbc;

    @Test
    void engineRetainsPrematurelyExecutedStagingTask() {
        String id = UUID.randomUUID().toString();
        client.schedule(stripeInboxProcessEventTask.instance(id), Instant.now());
        Scheduler engine = Scheduler.create(dataSource, stripeInboxProcessEventTask)
            .pollingInterval(Duration.ofMillis(100)).threads(1).build();
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("""
                    SELECT consecutive_failures FROM scheduled_tasks WHERE task_instance = ?
                    """, Integer.class, id)).isEqualTo(1));
        } finally {
            engine.stop();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks WHERE task_instance = ?",
            Integer.class, id)).isEqualTo(1);
    }

    @Test
    void productionStagingBeanAlsoRejectsPrematureExecution() {
        assertThatThrownBy(() -> stripeInboxProcessEventTask.execute(
            stripeInboxProcessEventTask.instance("unfinished"), null))
            .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("Scheduler background execution is disabled by default in Phase 2")
    void schedulerExecutionDisabledByDefault() {
        assertThat(properties.isSchedulerExecutionEnabled())
            .as("Phase 2 must not enable background task execution before Phase 3 worker exists")
            .isFalse();
    }

    @Test
    @DisplayName("Task definition execution throws UnsupportedOperationException if prematurely invoked")
    void taskDefinitionThrowsOnPrematureExecution() {
        OneTimeTask<Void> task = StripeInboxTaskDefinitions.PROCESS_EVENT_TASK;

        assertThatThrownBy(() -> task.execute(task.instance("test-inbox-id"), null))
            .isInstanceOf(UnsupportedOperationException.class)
            .hasMessageContaining("Phase 2 staging safety: Worker execution not yet activated until Phase 3.");
    }
}
