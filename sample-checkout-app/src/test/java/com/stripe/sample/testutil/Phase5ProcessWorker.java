package com.stripe.sample.testutil;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerName;
import com.github.kagkarlsson.scheduler.event.AbstractSchedulerListener;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.stripe.inbox.repository.JdbcStripeInboxRepository;
import com.stripe.inbox.scheduler.StripeInboxFailureHandler;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import com.stripe.inbox.worker.CheckoutEventProcessingService;
import com.stripe.inbox.worker.CheckoutRetryPolicy;
import com.stripe.inbox.worker.FailureCode;
import com.stripe.inbox.worker.ProcessingFailure;
import com.stripe.inbox.worker.StripeCheckoutSessionGateway;
import com.stripe.inbox.worker.StripeCheckoutSessionView;
import com.stripe.sample.repository.SampleCheckoutRepository;
import com.stripe.sample.service.CheckoutFulfillmentService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only worker with the real task, repository and scheduler lifecycle. */
public final class Phase5ProcessWorker {
    public static final Duration HEARTBEAT = Duration.ofMillis(100);
    public static final int MISSED_HEARTBEATS = 4;
    public static final Duration POLL = Duration.ofMillis(20);
    public static final Duration BACKOFF_CAP = Duration.ofMillis(200);
    private static final Duration BARRIER_TIMEOUT = Duration.ofSeconds(45);

    public static CheckoutRetryPolicy policy(int budget) {
        return new CheckoutRetryPolicy(budget, Duration.ofMillis(100), BACKOFF_CAP, 2, () -> 0.5);
    }

    public static void main(String[] args) {
        var control = Path.of(args[0]);
        var name = args[1];
        var mode = args[2];
        int budget = Integer.parseInt(args[3]);
        var orderId = UUID.fromString(args[4]);
        var source = new DriverManagerDataSource(System.getenv("P5_TEST_DB_URL"),
            System.getenv("P5_TEST_DB_USER"), System.getenv("P5_TEST_DB_PASSWORD"));
        var properties = new Properties();
        properties.setProperty("ApplicationName", name);
        properties.setProperty("options", "-c lock_timeout=800ms");
        source.setConnectionProperties(properties);
        var jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var inbox = new JdbcStripeInboxRepository(jdbc);
        var merchant = new CheckoutFulfillmentService(new SampleCheckoutRepository(jdbc));
        var retry = policy(budget);
        var calls = new AtomicInteger();
        var gateway = new StripeCheckoutSessionGateway("sk_test_fixture") {
            @Override
            public StripeCheckoutSessionView retrieve(String sessionId) {
                requireTransaction(false);
                signal(control, "retrieval-" + calls.incrementAndGet());
                if ("hold-paid".equals(mode) || "hold-failure".equals(mode)) await(control, "release-retrieval");
                switch (mode) {
                    case "hold-failure" -> throw new ProcessingFailure(FailureCode.STRIPE_NETWORK);
                    case "retry" -> throw new ProcessingFailure(FailureCode.STRIPE_RATE_LIMIT);
                    default -> {
                        return StripeCheckoutSessionView.builder(sessionId)
                            .clientReferenceId(orderId.toString()).metadata(Map.of("order_id", orderId.toString()))
                            .status("complete").paymentStatus("paid").customerId("cus_fixture")
                            .amountTotal(1200L).currency("usd").livemode(false).build();
                    }
                }
            }
        };
        var fulfillments = new AtomicInteger();
        var worker = new CheckoutEventProcessingService(inbox, gateway, (session, eventId) -> {
            requireTransaction(true);
            signal(control, "fulfillment-" + fulfillments.incrementAndGet());
            var result = merchant.fulfill(session, eventId);
            if ("hold-transaction".equals(mode)) {
                signal(control, "merchant-writes");
                await(control, "release-transaction");
            }
            return result;
        }, manager, retry);
        var handler = new StripeInboxFailureHandler(inbox, retry, manager, jdbc);
        var task = StripeInboxTaskDefinitions.buildProcessEventTask(worker, handler);
        var builder = Scheduler.create(source, task).schedulerName(new SchedulerName.Fixed(name))
            .threads(1).pollingInterval(POLL).heartbeatInterval(HEARTBEAT)
            .missedHeartbeatsLimit(MISSED_HEARTBEATS)
            .addExecutionInterceptor((instance, context, chain) -> {
                try {
                    var completion = chain.proceed(instance, context);
                    if ("hold-cleanup".equals(mode) || "hold-failed-dead".equals(mode)) {
                        signal(control, "terminal-committed");
                        await(control, "release-cleanup");
                    }
                    return completion;
                } catch (ProcessingFailure failure) {
                    if ("retry".equals(mode) || "hold-failed-dead".equals(mode)) {
                        signal(control, "before-callback-" + failure.code());
                        await(control, "release-callback");
                    }
                    throw failure;
                }
            })
            .addSchedulerListener(new AbstractSchedulerListener() {
                @Override
                public void onExecutionComplete(ExecutionComplete execution) {
                    String result = execution.getCause().filter(ProcessingFailure.class::isInstance)
                        .map(ProcessingFailure.class::cast).map(failure -> failure.code().name())
                        .orElse(execution.getResult().name());
                    signal(control, "finished-" + result);
                }

                @Override
                public void onSchedulerEvent(SchedulerEventType event) {
                    if (event == SchedulerEventType.UNEXPECTED_ERROR) signal(control, "scheduler-error");
                }
            });
        if (Boolean.parseBoolean(args[5])) builder.housekeeperExecutor(pausableHousekeeper(control));
        var engine = builder.build();
        signal(control, "ready");
        await(control, "start");
        engine.start();
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            engine.stop();
        }
    }

    private static ScheduledThreadPoolExecutor pausableHousekeeper(Path control) {
        return new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long initialDelay, long delay, TimeUnit unit) {
                return super.scheduleWithFixedDelay(() -> {
                    if (Files.exists(control.resolve("pause-housekeeping"))) {
                        signal(control, "housekeeping-paused");
                    } else {
                        task.run();
                    }
                }, initialDelay, delay, unit);
            }
        };
    }

    private static void requireTransaction(boolean expected) {
        if (TransactionSynchronizationManager.isActualTransactionActive() != expected) {
            throw new AssertionError("Unexpected transaction state");
        }
    }

    private static void signal(Path control, String name) {
        try {
            Files.writeString(control.resolve(name), "");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void await(Path control, String name) {
        long deadline = System.nanoTime() + BARRIER_TIMEOUT.toNanos();
        while (!Files.exists(control.resolve(name))) {
            if (System.nanoTime() >= deadline) throw new IllegalStateException("Timed out at barrier " + name);
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted at barrier " + name, e);
            }
        }
    }
}
