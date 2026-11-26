package com.stripe.sample;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.FailureHandler;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.stripe.inbox.domain.*;
import com.stripe.inbox.repository.JdbcStripeInboxRepository;
import com.stripe.inbox.scheduler.*;
import com.stripe.inbox.worker.*;
import com.stripe.sample.domain.Order;
import com.stripe.sample.repository.SampleCheckoutRepository;
import com.stripe.sample.service.CheckoutFulfillmentService;
import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.*;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class Phase4RetryIntegrationTest extends SamplePostgresTestBase {
    static DriverManagerDataSource source;
    static JdbcTemplate jdbc;
    static DataSourceTransactionManager manager;
    static JdbcStripeInboxRepository inbox;
    static SampleCheckoutRepository merchant;
    static CheckoutFulfillmentService fulfillment;
    StripeCheckoutSessionGateway gateway;
    UUID orderId;
    UUID inboxId;

    @BeforeAll
    static void database() {
        source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source);
        inbox = new JdbcStripeInboxRepository(jdbc);
        merchant = new SampleCheckoutRepository(jdbc);
        fulfillment = new CheckoutFulfillmentService(merchant);
    }

    @BeforeEach
    void fixture() {
        jdbc.execute("TRUNCATE entitlements, orders, scheduled_tasks, stripe_inbox_events");
        gateway = mock(StripeCheckoutSessionGateway.class);
        orderId = UUID.randomUUID();
        merchant.createOrder(new Order(orderId, "ORDER-" + orderId, "cs_retry", "fixture@example.com",
            1200, "usd", "PENDING", Instant.now(), "unpaid", "cus_retry", false));
        var event = StripeInboxEvent.createNewPending(ProviderEventIdentity.of(null, false, "evt_" + UUID.randomUUID()),
            "checkout.session.completed", "cs_retry", "{}");
        inbox.insert(event);
        inboxId = event.getId();
        when(gateway.retrieve("cs_retry")).thenAnswer(call -> paid());
    }

    @Test
    void finalAllowedSuccessAndFinalFailureHavePreciseBounds() {
        var worker = worker(policy(2, 1));
        when(gateway.retrieve("cs_retry")).thenThrow(new TransientStripeException("private"));
        assertThatThrownBy(() -> worker.process(inboxId)).isInstanceOf(ProcessingFailure.class);
        eligible();
        doReturn(paid()).when(gateway).retrieve("cs_retry");
        worker.process(inboxId);
        assertThat(state().status()).isEqualTo(InboxStatus.COMPLETED);
        assertThat(state().attempts()).isEqualTo(2);
        worker.process(inboxId);
        verify(gateway, times(2)).retrieve("cs_retry");
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    @Test
    void budgetOneTerminalizesPoisonAndPreservesDiagnostic(CapturedOutput output) {
        when(gateway.retrieve("cs_retry")).thenThrow(new RuntimeException("sk_live_SECRET customer@example.com"));
        var worker = worker(policy(1, 10));
        var engine = engine(worker, policy(1, 10));
        enqueue();
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(state().status()).isEqualTo(InboxStatus.DEAD);
                assertThat(taskCount()).isZero();
            });
        } finally { engine.stop(); }
        assertThat(state().failureCode()).isEqualTo(FailureCode.UNEXPECTED_FAILURE);
        assertThat(state().deadReason()).isEqualTo("ATTEMPT_LIMIT");
        assertThat(state().deadAt()).isNotNull();
        assertThat(state().attempts()).isEqualTo(1);
        assertThat(state().nextAttemptAt()).isNull();
        worker.process(inboxId);
        verify(gateway, times(1)).retrieve("cs_retry");
        assertThat(output.getAll()).doesNotContain("sk_live_SECRET", "customer@example.com");
        assertThat(inbox.findById(inboxId).orElseThrow().getLastError()).isEqualTo("UNEXPECTED_FAILURE");
    }

    @Test
    void earlyDeliveryAndDeadRevivalReuseDueWithoutChargingAnotherReservation() {
        var policy = policy(3, 60_000);
        when(gateway.retrieve("cs_retry")).thenThrow(new TransientStripeException("private"));
        var worker = worker(policy);
        assertThatThrownBy(() -> worker.process(inboxId)).isInstanceOf(ProcessingFailure.class);
        Instant due = state().nextAttemptAt();
        assertThatThrownBy(() -> worker.process(inboxId)).hasMessage("RETRY_NOT_DUE");
        enqueue();
        jdbc.update("UPDATE scheduled_tasks SET picked=true, picked_by='dead', last_heartbeat=?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(3600)));
        var engine = engine(worker, policy);
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT picked FROM scheduled_tasks", Boolean.class)).isFalse());
            assertThat(jdbc.queryForObject("SELECT execution_time FROM scheduled_tasks", java.sql.Timestamp.class).toInstant())
                .isEqualTo(due);
            assertThat(state().nextAttemptAt()).isEqualTo(due);
            assertThat(state().attempts()).isEqualTo(1);
        } finally { engine.stop(); }
        verify(gateway, times(1)).retrieve("cs_retry");
    }

    @Test
    void failureToPersistDeadRetainsInstructionAndNeverAdmitsExtraBusinessWork(CapturedOutput output) {
        rejectDead();
        when(gateway.retrieve("cs_retry")).thenThrow(new TransientStripeException("private"));
        var policy = policy(1, 20);
        enqueue();
        var engine = engine(worker(policy), policy);
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(state().status()).isEqualTo(InboxStatus.PROCESSING);
                assertThat(jdbc.queryForObject("SELECT consecutive_failures FROM scheduled_tasks", Integer.class)).isGreaterThan(0);
            });
            assertThat(taskCount()).isEqualTo(1);
            assertThat(state().attempts()).isEqualTo(1);
            jdbc.execute("ALTER TABLE stripe_inbox_events DROP CONSTRAINT reject_dead");
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(state().status()).isEqualTo(InboxStatus.DEAD);
                assertThat(taskCount()).isZero();
            });
        } finally {
            engine.stop();
            jdbc.execute("ALTER TABLE stripe_inbox_events DROP CONSTRAINT IF EXISTS reject_dead");
        }
        verify(gateway, times(1)).retrieve("cs_retry");
        assertThat(state().attempts()).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain("fixture@example.com", "private");
    }

    @Test
    void pinnedMaxWrapperRemovesBeforeItsFailingExhaustionCallback() {
        rejectDead();
        AtomicBoolean removedBeforeCallback = new AtomicBoolean();
        CountDownLatch callback = new CountDownLatch(1);
        var unsafe = Tasks.oneTime("native-exhaustion-proof").onFailure(new FailureHandler.MaxRetriesFailureHandler<Void>(
            0, new FailureHandler.OnFailureRetryLater<>(Duration.ofMillis(1)), (execution, operations) -> {
                removedBeforeCallback.set(jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class) == 0);
                try { jdbc.update("UPDATE stripe_inbox_events SET status='DEAD' WHERE id=?", inboxId); }
                finally { callback.countDown(); }
            })).execute((instance, context) -> { throw new IllegalStateException("expected native failure"); });
        var client = StripeInboxTaskDefinitions.createSchedulerClient(source, unsafe);
        client.schedule(unsafe.instance(inboxId.toString()), Instant.now());
        var engine = Scheduler.create(source, unsafe).pollingInterval(Duration.ofMillis(20)).threads(1).build();
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).until(() -> callback.getCount() == 0);
            assertThat(removedBeforeCallback).isTrue();
            assertThat(taskCount()).isZero();
            assertThat(state().status()).isEqualTo(InboxStatus.PENDING);
        } finally {
            engine.stop();
            jdbc.execute("ALTER TABLE stripe_inbox_events DROP CONSTRAINT reject_dead");
        }
    }

    @Test
    void failedRescheduleLeavesPickedTaskAndDurableDueForRecovery() {
        jdbc.execute("CREATE SEQUENCE rejected_unpicks");
        jdbc.execute("CREATE FUNCTION reject_unpick() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN " +
            "IF OLD.picked AND NOT NEW.picked THEN PERFORM nextval('rejected_unpicks'); " +
            "RAISE EXCEPTION 'private scheduler failure'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER reject_unpick BEFORE UPDATE ON scheduled_tasks FOR EACH ROW EXECUTE FUNCTION reject_unpick()");
        when(gateway.retrieve("cs_retry")).thenThrow(new TransientStripeException("private"));
        var policy = policy(3, 5_000);
        enqueue();
        var engine = engine(worker(policy), policy);
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(state().status()).isEqualTo(InboxStatus.RETRYING);
                assertThat(jdbc.queryForObject("SELECT picked FROM scheduled_tasks", Boolean.class)).isTrue();
                // Sequence advancement survives rollback and proves the failing DB operation actually ran.
                assertThat(jdbc.queryForObject("SELECT is_called FROM rejected_unpicks", Boolean.class)).isTrue();
            });
            Instant due = state().nextAttemptAt();
            jdbc.execute("DROP TRIGGER reject_unpick ON scheduled_tasks");
            await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT picked FROM scheduled_tasks", Boolean.class)).isFalse());
            assertThat(jdbc.queryForObject("SELECT execution_time FROM scheduled_tasks", java.sql.Timestamp.class).toInstant())
                .isEqualTo(due);
            assertThat(state().attempts()).isEqualTo(1);
        } finally {
            engine.stop();
            jdbc.execute("DROP TRIGGER IF EXISTS reject_unpick ON scheduled_tasks");
            jdbc.execute("DROP FUNCTION reject_unpick()");
            jdbc.execute("DROP SEQUENCE rejected_unpicks");
        }
    }

    @Test
    void uncertainClaimCommitIsNotRefundedAndCannotBypassLimit() {
        var unreliable = afterCommitFailure(1);
        var worker = new CheckoutEventProcessingService(inbox, gateway, fulfillment, unreliable, policy(1, 1));
        assertThatThrownBy(() -> worker.process(inboxId)).isInstanceOf(ProcessingFailure.class);
        assertThat(state().attempts()).isEqualTo(1);
        worker(policy(1, 1)).process(inboxId);
        assertThat(state().status()).isEqualTo(InboxStatus.DEAD);
        assertThat(state().deadReason()).isEqualTo("RECOVERY_LIMIT");
        verifyNoInteractions(gateway);
    }

    @Test
    void uncertainFulfillmentCommitNeverOverwritesCommittedSuccess() {
        var worker = new CheckoutEventProcessingService(inbox, gateway, fulfillment, afterCommitFailure(2), policy(2, 1));
        assertThatThrownBy(() -> worker.process(inboxId)).isInstanceOf(ProcessingFailure.class);
        assertThat(state().status()).isEqualTo(InboxStatus.COMPLETED);
        assertThat(merchant.countEntitlements()).isEqualTo(1);
        worker(policy(2, 1)).process(inboxId);
        assertThat(state().attempts()).isEqualTo(1);
    }

    @Test
    void transientDatabaseLockFailureBeforeClaimConsumesNoReservation() throws Exception {
        var timedSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var options = new Properties();
        options.setProperty("options", "-c lock_timeout=100ms");
        timedSource.setConnectionProperties(options);
        var timedWorker = new CheckoutEventProcessingService(new JdbcStripeInboxRepository(new JdbcTemplate(timedSource)),
            gateway, fulfillment, new DataSourceTransactionManager(timedSource), policy(2, 1));
        try (var lock = source.getConnection()) {
            lock.setAutoCommit(false);
            try (var statement = lock.prepareStatement("SELECT id FROM stripe_inbox_events WHERE id=? FOR UPDATE")) {
                statement.setObject(1, inboxId);
                statement.executeQuery();
                assertThatThrownBy(() -> timedWorker.process(inboxId)).hasMessage("DB_TRANSIENT");
                assertThat(state().attempts()).isZero();
            } finally { lock.rollback(); }
        }
        verifyNoInteractions(gateway);
        worker(policy(2, 1)).process(inboxId);
        assertThat(state().status()).isEqualTo(InboxStatus.COMPLETED);
    }

    @Test
    void concurrentReservationsNeverExceedBudgetAndStaleFailuresCannotOverwriteDead() throws Exception {
        var policy = policy(3, 1);
        CountDownLatch admitted = new CountDownLatch(3);
        CountDownLatch resume = new CountDownLatch(1);
        when(gateway.retrieve("cs_retry")).thenAnswer(call -> {
            admitted.countDown();
            if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Claims did not finish");
            throw new TransientStripeException(FailureCode.STRIPE_RATE_LIMIT);
        });
        try (var pool = Executors.newFixedThreadPool(6)) {
            var futures = new ArrayList<Future<?>>();
            for (int n=0; n<6; n++) futures.add(pool.submit(() -> {
                try { worker(policy).process(inboxId); } catch (ProcessingFailure expected) { }
            }));
            try {
                assertThat(admitted.await(10, TimeUnit.SECONDS)).isTrue();
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(state().status()).isEqualTo(InboxStatus.DEAD));
            } finally { resume.countDown(); }
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
        }
        assertThat(state().attempts()).isEqualTo(3);
        assertThat(state().failureCode()).isEqualTo(FailureCode.RECOVERY_LIMIT_REACHED);
        assertThat(merchant.countEntitlements()).isZero();
        verify(gateway, times(3)).retrieve("cs_retry");
    }

    @Test
    void absentMerchantOrderRetriesThenConvergesWhenReady() {
        jdbc.execute("DELETE FROM orders");
        var worker = worker(policy(2, 1));
        assertThatThrownBy(() -> worker.process(inboxId)).hasMessage("MERCHANT_NOT_READY");
        assertThat(state().failureCode()).isEqualTo(FailureCode.MERCHANT_NOT_READY);
        eligible();
        merchant.createOrder(new Order(orderId, "ORDER-" + orderId, "cs_retry", "fixture@example.com",
            1200, "usd", "PENDING", Instant.now(), "unpaid", "cus_retry", false));
        worker.process(inboxId);
        assertThat(state().status()).isEqualTo(InboxStatus.COMPLETED);
        assertThat(state().failureCode()).isEqualTo(FailureCode.MERCHANT_NOT_READY);
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    @Test
    void malformedAndOrphanTasksAreRetainedWithoutBusinessReservations(CapturedOutput output) {
        var policy = policy(2, 60_000);
        var worker = worker(policy);
        var handler = new StripeInboxFailureHandler(inbox, policy, manager, jdbc);
        var task = StripeInboxTaskDefinitions.buildProcessEventTask(worker, handler);
        var client = StripeInboxTaskDefinitions.createSchedulerClient(source, task);
        String malformed = "sk_live_corrupt_task_secret";
        String orphan = UUID.randomUUID().toString();
        client.schedule(task.instance(malformed), Instant.now());
        client.schedule(task.instance(orphan), Instant.now());
        var engine = engine(worker, policy);
        try {
            engine.start();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks WHERE consecutive_failures >= 1", Integer.class)).isEqualTo(2));
            assertThat(taskCount()).isEqualTo(2);
            assertThat(state().attempts()).isZero();
            verifyNoInteractions(gateway);
            assertThat(output.getAll()).contains("MALFORMED_TASK", "MISSING_INBOX").doesNotContain(malformed);
        } finally { engine.stop(); }
    }

    @Test
    void transientDatabaseFailureDuringFulfillmentRollsBackAndCanRecover() throws Exception {
        var timedFulfillment = (CheckoutFulfillmentSpi) (session, eventId) -> {
            jdbc.execute("SET LOCAL lock_timeout='100ms'");
            return fulfillment.fulfill(session, eventId);
        };
        var worker = new CheckoutEventProcessingService(inbox, gateway, timedFulfillment, manager, policy(2, 1));
        try (var lock = source.getConnection()) {
            lock.setAutoCommit(false);
            try (var statement = lock.prepareStatement("SELECT id FROM orders WHERE id=? FOR UPDATE")) {
                statement.setObject(1, orderId);
                statement.executeQuery();
                assertThatThrownBy(() -> worker.process(inboxId)).hasMessage("DB_TRANSIENT");
                assertThat(state().attempts()).isEqualTo(1);
                assertThat(state().failureStage()).isEqualTo(FailureStage.FULFILLMENT);
                assertThat(merchant.countEntitlements()).isZero();
            } finally { lock.rollback(); }
        }
        eligible();
        worker.process(inboxId);
        assertThat(state().status()).isEqualTo(InboxStatus.COMPLETED);
        assertThat(state().attempts()).isEqualTo(2);
        assertThat(merchant.countEntitlements()).isEqualTo(1);
    }

    @Test
    void existingHighCountsAreNotResetAndProviderIdentityCannotReactivateDead() {
        jdbc.update("UPDATE stripe_inbox_events SET attempt_count=12, status='RETRYING' WHERE id=?", inboxId);
        worker(policy(8, 1)).process(inboxId);
        assertThat(state().attempts()).isEqualTo(12);
        assertThat(state().status()).isEqualTo(InboxStatus.DEAD);
        var stored = inbox.findById(inboxId).orElseThrow();
        assertThat(inbox.insert(StripeInboxEvent.createNewPending(stored.getProviderIdentity(),
            stored.getEventType(), stored.getResourceId(), "{}")))
            .isEqualTo(com.stripe.inbox.repository.InsertResult.DUPLICATE);
        assertThatThrownBy(() -> inbox.updateStatus(inboxId, InboxStatus.DEAD, InboxStatus.PENDING))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(state().status()).isEqualTo(InboxStatus.DEAD);
        verifyNoInteractions(gateway);
    }

    private PlatformTransactionManager afterCommitFailure(int target) {
        AtomicInteger commits = new AtomicInteger();
        return new PlatformTransactionManager() {
            public TransactionStatus getTransaction(TransactionDefinition definition) { return manager.getTransaction(definition); }
            public void commit(TransactionStatus status) {
                manager.commit(status);
                if (commits.incrementAndGet() == target) throw new TransactionSystemException("private lost commit acknowledgement");
            }
            public void rollback(TransactionStatus status) { manager.rollback(status); }
        };
    }

    private void rejectDead() { jdbc.execute("ALTER TABLE stripe_inbox_events ADD CONSTRAINT reject_dead CHECK (status <> 'DEAD')"); }
    private void eligible() { await().atMost(Duration.ofSeconds(5)).until(() -> state().due()); }
    private InboxProcessingState state() { return inbox.findProcessingState(inboxId).orElseThrow(); }
    private int taskCount() { return jdbc.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class); }
    private CheckoutRetryPolicy policy(int attempts, long millis) {
        return new CheckoutRetryPolicy(attempts, Duration.ofMillis(millis), Duration.ofMillis(millis), 2, () -> 0);
    }
    private CheckoutEventProcessingService worker(CheckoutRetryPolicy policy) {
        return new CheckoutEventProcessingService(inbox, gateway, fulfillment, manager, policy);
    }
    private void enqueue() {
        StripeInboxTaskDefinitions.createSchedulerClient(source).schedule(
            StripeInboxTaskDefinitions.PROCESS_EVENT_TASK.instance(inboxId.toString()), Instant.now());
    }
    private Scheduler engine(CheckoutEventProcessingService worker, CheckoutRetryPolicy policy) {
        var handler = new StripeInboxFailureHandler(inbox, policy, manager, jdbc);
        return Scheduler.create(source, StripeInboxTaskDefinitions.buildProcessEventTask(worker, handler))
            .pollingInterval(Duration.ofMillis(20)).heartbeatInterval(Duration.ofMillis(50))
            .missedHeartbeatsLimit(4).threads(1).build();
    }
    private StripeCheckoutSessionView paid() {
        return StripeCheckoutSessionView.builder("cs_retry").paymentStatus("paid").status("complete")
            .clientReferenceId(orderId.toString()).metadata(Map.of("order_id", orderId.toString()))
            .customerId("cus_retry").amountTotal(1200L).currency("usd").livemode(false).build();
    }
}
