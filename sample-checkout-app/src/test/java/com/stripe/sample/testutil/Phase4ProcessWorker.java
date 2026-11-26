package com.stripe.sample.testutil;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.stripe.inbox.repository.JdbcStripeInboxRepository;
import com.stripe.inbox.scheduler.*;
import com.stripe.inbox.worker.*;
import com.stripe.sample.repository.SampleCheckoutRepository;
import com.stripe.sample.service.CheckoutFulfillmentService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

/** Test-only child JVM. Parent terminates this OS process at a durable execution boundary. */
public class Phase4ProcessWorker {
    public static void main(String[] args) throws Exception {
        String mode = System.getenv("P4_TEST_MODE");
        UUID orderId = UUID.fromString(System.getenv("P4_TEST_ORDER"));
        var source = new DriverManagerDataSource(System.getenv("P4_TEST_DB_URL"),
            System.getenv("P4_TEST_DB_USER"), System.getenv("P4_TEST_DB_PASSWORD"));
        var jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var inbox = new JdbcStripeInboxRepository(jdbc);
        var policy = new CheckoutRetryPolicy(mode.equals("exhausted") ? 1 : 2, Duration.ofMillis(1), Duration.ofMillis(1), 2);
        var gateway = new StripeCheckoutSessionGateway("sk_test_fixture") {
            @Override public StripeCheckoutSessionView retrieve(String id) {
                if (mode.equals("retrieval") || mode.equals("exhausted")) barrier();
                if (mode.equals("dead")) throw new PermanentStripeException(404, "test resource missing");
                return StripeCheckoutSessionView.builder(id).clientReferenceId(orderId.toString())
                    .metadata(Map.of("order_id", orderId.toString())).paymentStatus("paid").status("complete")
                    .customerId("cus_process").amountTotal(1200L).currency("usd").livemode(false).build();
            }
        };
        var worker = new CheckoutEventProcessingService(inbox, gateway,
            new CheckoutFulfillmentService(new SampleCheckoutRepository(jdbc)), manager, policy);
        var failures = new StripeInboxFailureHandler(inbox, policy, manager, jdbc);
        var task = Tasks.oneTime(StripeInboxTaskDefinitions.PROCESS_EVENT_TASK_NAME)
            .onFailure(failures).onDeadExecution(failures).execute((instance, context) -> {
                worker.process(UUID.fromString(instance.getId()));
                barrier(); // committed terminal outcome, before one-time completion/removal
            });
        Scheduler engine = Scheduler.create(source, task).threads(1).pollingInterval(Duration.ofMillis(20))
            .heartbeatInterval(Duration.ofMillis(50)).missedHeartbeatsLimit(4).build();
        engine.start();
        new CountDownLatch(1).await();
    }

    private static void barrier() {
        try {
            Files.writeString(Path.of(System.getenv("P4_TEST_READY")), "ready");
            new CountDownLatch(1).await();
        } catch (Exception failure) {
            throw new IllegalStateException("Test barrier failed", failure);
        }
    }
}
