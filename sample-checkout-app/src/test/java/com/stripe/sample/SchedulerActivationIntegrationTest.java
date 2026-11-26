package com.stripe.sample;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import com.stripe.inbox.worker.StripeCheckoutSessionGateway;
import com.stripe.inbox.domain.StripeInboxEvent;
import com.stripe.inbox.domain.ProviderEventIdentity;
import com.stripe.inbox.repository.StripeInboxRepository;
import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(properties = {"stripe.inbox.scheduler-execution-enabled=true",
    "stripe.inbox.stripe-api-key=sk_test_fixture", "stripe.inbox.scheduler-polling-interval-seconds=1"})
class SchedulerActivationIntegrationTest extends SamplePostgresTestBase {
    @Autowired Scheduler scheduler;
    @Autowired SchedulerClient client;
    @Autowired JdbcTemplate jdbc;
    @Autowired StripeInboxRepository inbox;
    @MockBean StripeCheckoutSessionGateway gateway;

    @AfterEach
    void stopEngineBeforeContainerShutdown() {
        scheduler.stop();
    }

    @Test
    void productionSchedulerStartsAfterMigrationsAndExecutesRegisteredHandler() {
        // Phase 4 retains orphan tasks; registration is proved with a real terminal inbox target.
        var ignored = StripeInboxEvent.createIgnored(ProviderEventIdentity.of(null, false, "evt_activation"),
            "unsupported", null, "{}", "UNSUPPORTED");
        inbox.insert(ignored);
        client.schedule(StripeInboxTaskDefinitions.PROCESS_EVENT_TASK.instance(ignored.getId().toString()), Instant.now());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
            assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class)).isZero());
        verifyNoInteractions(gateway);
    }
}
