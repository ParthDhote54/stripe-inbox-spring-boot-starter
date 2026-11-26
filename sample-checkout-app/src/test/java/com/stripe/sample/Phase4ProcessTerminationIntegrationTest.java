package com.stripe.sample;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.stripe.inbox.domain.*;
import com.stripe.inbox.repository.JdbcStripeInboxRepository;
import com.stripe.inbox.scheduler.*;
import com.stripe.inbox.worker.*;
import com.stripe.sample.domain.Order;
import com.stripe.sample.repository.SampleCheckoutRepository;
import com.stripe.sample.service.CheckoutFulfillmentService;
import com.stripe.sample.testutil.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class Phase4ProcessTerminationIntegrationTest extends SamplePostgresTestBase {
    static DriverManagerDataSource source;
    static JdbcTemplate jdbc;
    static JdbcStripeInboxRepository inbox;
    static SampleCheckoutRepository merchant;
    @TempDir Path childFiles;

    @BeforeAll
    static void database() {
        source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        inbox = new JdbcStripeInboxRepository(jdbc);
        merchant = new SampleCheckoutRepository(jdbc);
    }

    @ParameterizedTest
    @ValueSource(strings = {"retrieval", "completed", "dead", "exhausted"})
    @Timeout(40)
    void killedWorkerRecoversUsingSameDatabaseAndDoesNotDuplicateBusinessRecords(String mode) throws Exception {
        jdbc.execute("TRUNCATE entitlements, orders, scheduled_tasks, stripe_inbox_events");
        UUID orderId = UUID.randomUUID();
        merchant.createOrder(new Order(orderId, "ORDER-" + orderId, "cs_process", "fixture@example.com",
            1200, "usd", "PENDING", Instant.now(), "unpaid", "cus_process", false));
        var event = StripeInboxEvent.createNewPending(ProviderEventIdentity.of(null, false, "evt_process"),
            "checkout.session.completed", "cs_process", "{}");
        inbox.insert(event);
        StripeInboxTaskDefinitions.createSchedulerClient(source).schedule(
            StripeInboxTaskDefinitions.PROCESS_EVENT_TASK.instance(event.getId().toString()), Instant.now());
        Path ready = childFiles.resolve("ready");
        Path output = childFiles.resolve("child.log");
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows")
            ? "java.exe" : "java").toString();
        var builder = new ProcessBuilder(java, "-cp", System.getProperty("surefire.test.class.path",
            System.getProperty("java.class.path")), Phase4ProcessWorker.class.getName());
        builder.environment().putAll(Map.of("P4_TEST_DB_URL", postgres.getJdbcUrl(), "P4_TEST_DB_USER", postgres.getUsername(),
            "P4_TEST_DB_PASSWORD", postgres.getPassword(), "P4_TEST_ORDER", orderId.toString(), "P4_TEST_MODE", mode,
            "P4_TEST_READY", ready.toString()));
        builder.redirectErrorStream(true).redirectOutput(output.toFile());
        Process child = builder.start();
        try {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(Files.exists(ready)).withFailMessage(() -> {
                    try { return Files.readString(output); } catch (Exception ignored) { return "No child output"; }
                }).isTrue());
            assertThat(inbox.findProcessingState(event.getId()).orElseThrow().attempts()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT picked FROM scheduled_tasks", Boolean.class)).isTrue();
            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isNotZero();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(10, TimeUnit.SECONDS);
            }
        }
        var manager = new DataSourceTransactionManager(source);
        var policy = new CheckoutRetryPolicy(mode.equals("exhausted") ? 1 : 2, Duration.ofMillis(1), Duration.ofMillis(1), 2);
        var gateway = mock(StripeCheckoutSessionGateway.class);
        when(gateway.retrieve("cs_process")).thenReturn(StripeCheckoutSessionView.builder("cs_process")
            .clientReferenceId(orderId.toString()).metadata(Map.of("order_id", orderId.toString()))
            .paymentStatus("paid").status("complete").customerId("cus_process")
            .amountTotal(1200L).currency("usd").livemode(false).build());
        var worker = new CheckoutEventProcessingService(inbox, gateway, new CheckoutFulfillmentService(merchant), manager, policy);
        var failures = new StripeInboxFailureHandler(inbox, policy, manager, jdbc);
        var engine = Scheduler.create(source, StripeInboxTaskDefinitions.buildProcessEventTask(worker, failures))
            .threads(1).pollingInterval(Duration.ofMillis(20)).heartbeatInterval(Duration.ofMillis(50)).missedHeartbeatsLimit(4).build();
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class)).isZero());
        } finally { engine.stop(); }
        var state = inbox.findProcessingState(event.getId()).orElseThrow();
        assertThat(state.status()).isEqualTo(mode.equals("dead") || mode.equals("exhausted") ? InboxStatus.DEAD : InboxStatus.COMPLETED);
        assertThat(state.attempts()).isEqualTo(mode.equals("retrieval") ? 2 : 1);
        assertThat(merchant.countEntitlements()).isEqualTo(mode.equals("dead") || mode.equals("exhausted") ? 0 : 1);
        if (mode.equals("retrieval")) verify(gateway, times(1)).retrieve("cs_process");
        else verifyNoInteractions(gateway);
    }
}
