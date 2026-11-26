package com.stripe.sample;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.stripe.inbox.domain.InboxStatus;
import com.stripe.inbox.domain.ProviderEventIdentity;
import com.stripe.inbox.domain.StripeInboxEvent;
import com.stripe.inbox.repository.StripeInboxRepository;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import com.stripe.inbox.service.StripeInboxIngestionService;
import com.stripe.inbox.worker.*;
import com.stripe.sample.domain.Order;
import com.stripe.sample.repository.SampleCheckoutRepository;
import com.stripe.sample.service.CheckoutReturnService;
import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"sample.checkout.return-enabled=true", "stripe.inbox.stripe-api-key=sk_test_fixture",
    "stripe.inbox.retry.initial-delay=1ms", "stripe.inbox.retry.max-delay=1ms"})
@AutoConfigureMockMvc
class CheckoutProcessingIntegrationTest extends SamplePostgresTestBase {
    @Autowired StripeInboxIngestionService ingestion;
    @Autowired CheckoutEventProcessingService worker;
    @Autowired SampleCheckoutRepository merchant;
    @Autowired CheckoutReturnService returns;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired OneTimeTask<Void> stripeInboxProcessEventTask;
    @Autowired SchedulerClient client;
    @Autowired MockMvc http;
    @SpyBean StripeInboxRepository inbox;
    @MockBean StripeCheckoutSessionGateway gateway;
    UUID orderId;

    @BeforeEach
    void prepare() {
        jdbc.execute("TRUNCATE entitlements, orders, scheduled_tasks, stripe_inbox_events");
        orderId = UUID.randomUUID();
        merchant.createOrder(new Order(orderId, "ORD-" + orderId, "cs_work", "buyer@example.com",
            2999, "usd", "PENDING", Instant.now(), "unpaid", "cus_buyer", false));
        when(gateway.retrieve("cs_work")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return session("paid", "complete");
        });
    }

    @ParameterizedTest
    @CsvSource({
        "checkout.session.completed,paid,COMPLETED,1",
        "checkout.session.completed,unpaid,IGNORED,0",
        "checkout.session.async_payment_succeeded,paid,COMPLETED,1",
        "checkout.session.async_payment_failed,unpaid,IGNORED,0"
    })
    void paymentStateControlsEntitlement(String type, String payment, InboxStatus expected, long grants) {
        when(gateway.retrieve("cs_work")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return session(payment, "complete");
        });
        UUID id = accept(type);
        worker.process(id);
        assertThat(inbox.findById(id).orElseThrow().getStatus()).isEqualTo(expected);
        assertThat(merchant.countEntitlements()).isEqualTo(grants);
    }

    @Test
    void distinctEventsAndDuplicateExecutionGrantOneEntitlementWithoutRegression() {
        UUID first = accept("checkout.session.completed");
        worker.process(first);
        worker.process(first);
        UUID next = accept("checkout.session.async_payment_succeeded");
        worker.process(next);
        when(gateway.retrieve("cs_work")).thenReturn(session("unpaid", "complete"));
        worker.process(accept("checkout.session.async_payment_failed"));
        assertThat(merchant.countEntitlements()).isEqualTo(1);
        assertThat(merchant.findOrder(orderId).orElseThrow().status()).isEqualTo("FULFILLED");
        assertThat(inbox.findById(first).orElseThrow().getAttemptCount()).isEqualTo(1);
    }

    @Test
    void transientStripeFailureIsRecoverableAndAttemptCountIncrementsOncePerClaim() {
        UUID id = accept("checkout.session.completed");
        when(gateway.retrieve("cs_work")).thenThrow(new TransientStripeException("private details"));
        assertThatThrownBy(() -> worker.process(id)).isInstanceOf(ProcessingFailure.class);
        var failed = inbox.findById(id).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(InboxStatus.RETRYING);
        assertThat(failed.getLastError()).isEqualTo("STRIPE_UNAVAILABLE");
        assertThat(merchant.countEntitlements()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class)).isEqualTo(1);
        doReturn(session("paid", "complete")).when(gateway).retrieve("cs_work");
        worker.process(id);
        assertThat(inbox.findById(id).orElseThrow().getAttemptCount()).isEqualTo(2);
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    @Test
    void outcomeWriteFailureRollsBackMerchantWrites() {
        UUID id = accept("checkout.session.completed");
        doReturn(false).when(inbox).markCompleted(id);
        assertThatThrownBy(() -> worker.process(id)).isInstanceOf(ProcessingFailure.class);
        assertThat(merchant.countEntitlements()).isZero();
        assertThat(merchant.findOrder(orderId).orElseThrow().status()).isEqualTo("PENDING");
        assertThat(inbox.findById(id).orElseThrow().getStatus()).isEqualTo(InboxStatus.RETRYING);
        doCallRealMethod().when(inbox).markCompleted(id);
        worker.process(id);
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"reference", "metadata", "amount", "currency", "customer", "mode", "open", "session"})
    void mismatchedAuthoritativeSessionNeverGrants(String mismatch) {
        var builder = builder("paid", "complete");
        switch (mismatch) {
            case "reference" -> builder.clientReferenceId(UUID.randomUUID().toString());
            case "metadata" -> builder.metadata(Map.of("order_id", "other"));
            case "amount" -> builder.amountTotal(1L);
            case "currency" -> builder.currency("eur");
            case "customer" -> builder.customerId("cus_other");
            case "mode" -> builder.livemode(true);
            case "open" -> builder.status("open");
            case "session" -> builder = StripeCheckoutSessionView.builder("cs_other")
                .paymentStatus("paid").status("complete");
        }
        when(gateway.retrieve("cs_work")).thenReturn(builder.build());
        UUID id = accept("checkout.session.completed");
        worker.process(id);
        assertThat(merchant.countEntitlements()).isZero();
        // Phase 4 makes accepted-work validation failures operationally visible.
        assertThat(inbox.findById(id).orElseThrow().getStatus()).isEqualTo(InboxStatus.DEAD);
    }

    @Test
    void browserAndWebhookConvergeConcurrentlyAndTokenIsOrderBound() throws Exception {
        UUID id = accept("checkout.session.completed");
        String token = returns.issueToken(orderId);
        assertThatThrownBy(() -> returns.fulfill(orderId, "wrong")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> returns.fulfill(UUID.randomUUID(), token)).isInstanceOf(SecurityException.class);
        verifyNoInteractions(gateway);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var webhook = executor.submit(() -> { start.await(); worker.process(id); return null; });
            var browser = executor.submit(() -> { start.await(); return returns.fulfill(orderId, token); });
            start.countDown();
            webhook.get(10, TimeUnit.SECONDS);
            browser.get(10, TimeUnit.SECONDS);
        }
        assertThat(merchant.countEntitlements()).isEqualTo(1);
        assertThat(merchant.findOrder(orderId).orElseThrow().status()).isEqualTo("FULFILLED");
    }

    @Test
    void realSchedulerRecoversClaimAndRemovesTaskThenRestartDoesNotDuplicate() {
        UUID id = accept("checkout.session.completed");
        new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
            inbox.claimForProcessing(id, InboxStatus.PENDING, 8).orElseThrow());
        // Model the durable state of a dead worker, including the scheduler's picked execution.
        jdbc.update("""
            UPDATE scheduled_tasks SET picked = true, picked_by = 'terminated-worker',
                last_heartbeat = ?, version = version + 1
            """, java.sql.Timestamp.from(Instant.now().minusSeconds(3600)));
        Scheduler scheduler = engine();
        try {
            scheduler.start();
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(inbox.findById(id).orElseThrow().getStatus()).isEqualTo(InboxStatus.COMPLETED);
                assertThat(taskCount()).isZero();
            });
        } finally {
            scheduler.stop();
        }
        // Replay the task after fulfillment commit, as if completion/removal had been interrupted.
        client.schedule(StripeInboxTaskDefinitions.PROCESS_EVENT_TASK.instance(id.toString()), Instant.now());
        Scheduler restarted = engine();
        try {
            restarted.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(taskCount()).isZero());
        } finally {
            restarted.stop();
        }
        assertThat(merchant.countEntitlements()).isEqualTo(1);
        assertThat(inbox.findById(id).orElseThrow().getAttemptCount()).isEqualTo(2);
    }

    @Test
    void engineFailureExhaustsBudgetAndPersistsDeadBeforeCleanup() {
        UUID id = accept("checkout.session.completed");
        when(gateway.retrieve("cs_work")).thenThrow(new TransientStripeException("network"));
        Scheduler scheduler = engine();
        try {
            scheduler.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(inbox.findById(id).orElseThrow().getStatus()).isEqualTo(InboxStatus.DEAD);
                assertThat(taskCount()).isZero();
            });
        } finally {
            scheduler.stop();
        }
        assertThat(inbox.findById(id).orElseThrow().getAttemptCount()).isEqualTo(8);
        assertThat(merchant.countEntitlements()).isZero();
    }

    @Test
    void ambientTransactionIsRejectedBeforeClaimOrStripeRequest() {
        UUID id = accept("checkout.session.completed");
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> worker.process(id)))
            .isInstanceOf(IllegalStateException.class);
        assertThat(inbox.findById(id).orElseThrow().getAttemptCount()).isZero();
        verifyNoInteractions(gateway);
    }

    @Test
    void missingAndIgnoredRecordsDoNotInvokeStripe() {
        assertThatThrownBy(() -> worker.process(UUID.randomUUID())).isInstanceOf(ProcessingFailure.class);
        var ignored = StripeInboxEvent.createIgnored(ProviderEventIdentity.of(null, false, "evt_ignored"),
            "unsupported", null, "{}", "UNSUPPORTED");
        inbox.insert(ignored);
        worker.process(ignored.getId());
        verifyNoInteractions(gateway);
    }

    @Test
    void supersededAttemptCannotOverwriteCompletedOutcome() throws Exception {
        UUID id = accept("checkout.session.completed");
        CountDownLatch retrieved = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(gateway.retrieve("cs_work")).thenAnswer(call -> {
            if (calls.incrementAndGet() == 1) {
                retrieved.countDown();
                if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Recovery did not run");
            }
            return session("paid", "complete");
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<?> stale = executor.submit(() -> worker.process(id));
            try {
                assertThat(retrieved.await(10, TimeUnit.SECONDS)).isTrue();
                worker.process(id);
            } finally {
                resume.countDown();
            }
            assertThatThrownBy(() -> stale.get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(ProcessingFailure.class);
        }
        assertThat(inbox.findById(id).orElseThrow().getStatus()).isEqualTo(InboxStatus.COMPLETED);
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    @Test
    void noPaymentRequiredOnlyFulfillsZeroAmountOrder() {
        when(gateway.retrieve("cs_work")).thenReturn(session("no_payment_required", "complete"));
        worker.process(accept("checkout.session.completed"));
        assertThat(merchant.countEntitlements()).isZero();
        jdbc.update("UPDATE orders SET amount_cents = 0 WHERE id = ?", orderId);
        when(gateway.retrieve("cs_work")).thenReturn(builder("no_payment_required", "complete").amountTotal(0L).build());
        worker.process(accept("checkout.session.completed"));
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    @Test
    void browserEndpointRequiresCapabilityAndUsesStoredSession() throws Exception {
        String token = returns.issueToken(orderId);
        http.perform(post("/checkout/orders/{id}/return", orderId)
            .header("X-Checkout-Return-Token", "wrong")).andExpect(status().isForbidden());
        verifyNoInteractions(gateway);
        http.perform(post("/checkout/orders/{id}/return", orderId)
            .header("X-Checkout-Return-Token", token).param("session_id", "cs_untrusted"))
            .andExpect(status().isOk());
        verify(gateway).retrieve("cs_work");
        verify(gateway, never()).retrieve("cs_untrusted");
        worker.process(accept("checkout.session.completed"));
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    private Scheduler engine() {
        return Scheduler.create(dataSource, stripeInboxProcessEventTask).threads(1)
            .pollingInterval(Duration.ofMillis(100)).heartbeatInterval(Duration.ofMillis(100))
            .missedHeartbeatsLimit(4).build();
    }

    private int taskCount() {
        return jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class);
    }

    private UUID accept(String type) {
        return ingestion.ingest("""
            {"id":"evt_%s","type":"%s","livemode":false,"data":{"object":{"id":"cs_work"}}}
            """.formatted(UUID.randomUUID(), type)).inboxId();
    }

    private StripeCheckoutSessionView session(String payment, String status) {
        return builder(payment, status).build();
    }

    private StripeCheckoutSessionView.Builder builder(String payment, String status) {
        return StripeCheckoutSessionView.builder("cs_work").clientReferenceId(orderId.toString())
            .metadata(Map.of("order_id", orderId.toString())).customerId("cus_buyer")
            .amountTotal(2999L).currency("usd").paymentStatus(payment).status(status).livemode(false);
    }
}
