package com.stripe.sample;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerName;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.stripe.inbox.classification.EventClassifier;
import com.stripe.inbox.domain.InboxProcessingState;
import com.stripe.inbox.domain.InboxStatus;
import com.stripe.inbox.repository.JdbcStripeInboxRepository;
import com.stripe.inbox.scheduler.StripeInboxFailureHandler;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import com.stripe.inbox.service.StripeInboxIngestionService;
import com.stripe.inbox.worker.FailureCode;
import com.stripe.inbox.worker.FailureStage;
import com.stripe.sample.domain.Order;
import com.stripe.sample.repository.SampleCheckoutRepository;
import com.stripe.sample.testutil.Phase5ProcessWorker;
import com.stripe.sample.testutil.SamplePostgresTestBase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.stripe.sample.testutil.Phase5ProcessWorker.HEARTBEAT;
import static com.stripe.sample.testutil.Phase5ProcessWorker.MISSED_HEARTBEATS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Timeout(120)
class Phase5OwnershipIntegrationTest extends SamplePostgresTestBase {
    private static final Duration STARTUP_BOUND = Duration.ofSeconds(40);
    private static final Duration RECOVERY_BOUND = HEARTBEAT.multipliedBy(MISSED_HEARTBEATS + 2)
        .plus(Phase5ProcessWorker.BACKOFF_CAP).plus(Phase5ProcessWorker.POLL).plusSeconds(12);
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    private static final boolean LINUX = System.getProperty("os.name").equals("Linux");
    private static final String WINDOWS_PYTHON = System.getProperty("phase5.windows.python", "");
    private static final boolean COOPERATIVE = !LINUX && !(WINDOWS && !WINDOWS_PYTHON.isBlank());
    private static final String SESSION = "cs_phase5_fixture";

    private static DriverManagerDataSource source;
    private static DataSourceTransactionManager manager;
    private static JdbcTemplate jdbc;
    private static JdbcStripeInboxRepository inbox;
    private static SampleCheckoutRepository merchant;
    private static StripeInboxIngestionService ingestion;
    @TempDir Path controls;
    private UUID orderId;

    @BeforeAll
    static void migrate() {
        source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        manager = new DataSourceTransactionManager(source);
        jdbc = new JdbcTemplate(source);
        inbox = new JdbcStripeInboxRepository(jdbc);
        merchant = new SampleCheckoutRepository(jdbc);
        ingestion = new StripeInboxIngestionService(new EventClassifier(new ObjectMapper()), inbox,
            StripeInboxTaskDefinitions.createSchedulerClient(new TransactionAwareDataSourceProxy(source)));
        System.out.println("Phase 5 pause mode: " + (COOPERATIVE ? "cooperative housekeeping pause" : "OS suspend/resume"));
    }

    @BeforeEach
    void seedOrder() {
        jdbc.execute("TRUNCATE entitlements, orders, scheduled_tasks, stripe_inbox_events");
        orderId = UUID.randomUUID();
        merchant.createOrder(new Order(orderId, "PHASE5-" + orderId, SESSION, "fixture@example.invalid",
            1200, "usd", "PENDING", Instant.now(), "unpaid", "cus_fixture", false));
    }

    @Test
    void resumedSuccessCannotFulfillAfterAnotherJvmCompletes() throws Exception {
        try (var a = launch("a", "hold-paid", 3); var b = launch("b", "hold-cleanup", 3)) {
            UUID id = enqueue("evt_phase5_success");
            TaskRow original = pauseAt(a, id, "retrieval-1");
            b.start();
            b.awaitMarker("terminal-committed");
            assertState(id, InboxStatus.COMPLETED, 2, 2, null);
            assertNewPick(id, b, original.version());
            assertMerchant("FULFILLED", 1);
            assertThat(a.calls("retrieval")).isEqualTo(1);
            assertThat(b.calls("retrieval")).isEqualTo(1);
            assertThat(b.calls("fulfillment")).isEqualTo(1);

            a.resumeAt("release-retrieval");
            a.awaitMarker("finished-STALE_LEASE");
            assertState(id, InboxStatus.COMPLETED, 2, 2, null);
            assertNewPick(id, b, original.version());
            assertThat(a.calls("fulfillment")).isZero();
            assertMerchant("FULFILLED", 1);
            b.signal("release-cleanup");
            await().atMost(RECOVERY_BOUND).until(() -> task(id) == null);
        }
    }

    @Test
    void resumedFailureCannotOverwriteNewerRetryOrChangeItsTask() throws Exception {
        try (var a = launch("a", "hold-failure", 3); var b = launch("b", "retry", 3)) {
            UUID id = enqueue("evt_phase5_failure");
            TaskRow original = pauseAt(a, id, "retrieval-1");
            b.start();
            b.awaitMarker("before-callback-STRIPE_RATE_LIMIT");
            var retry = state(id);
            assertThat(retry.nextAttemptAt()).isNotNull();
            assertState(id, InboxStatus.RETRYING, 2, 2, retry.nextAttemptAt());
            assertThat(retry.failureCode()).isEqualTo(FailureCode.STRIPE_RATE_LIMIT);
            assertThat(retry.failureStage()).isEqualTo(FailureStage.RETRIEVAL);
            var currentPick = assertNewPick(id, b, original.version());
            assertThat(b.calls("retrieval")).isEqualTo(1);

            a.resumeAt("release-retrieval");
            a.awaitMarker("finished-STALE_LEASE");
            assertState(id, InboxStatus.RETRYING, 2, 2, retry.nextAttemptAt());
            assertThat(state(id)).usingRecursiveComparison().ignoringFields("databaseNow").isEqualTo(retry);
            assertThat(task(id)).usingRecursiveComparison().ignoringFields("heartbeat").isEqualTo(currentPick);
            assertThat(a.calls("retrieval")).isEqualTo(1);
            assertThat(a.calls("fulfillment") + b.calls("fulfillment")).isZero();
            assertMerchant("PENDING", 0);
        }
    }

    @Test
    void delayedDeadCallbackCannotSetDueOnNewerProcessingGeneration() throws Exception {
        var callbackSeen = new CountDownLatch(1);
        var releaseCallback = new CountDownLatch(1);
        var callbackFinished = new CountDownLatch(1);
        var capturedVersion = new AtomicLong();
        var handler = new StripeInboxFailureHandler(inbox, Phase5ProcessWorker.policy(3), manager, jdbc);
        var detectorTask = Tasks.oneTime(StripeInboxTaskDefinitions.PROCESS_EVENT_TASK_NAME)
            .onDeadExecution((execution, operations) -> {
                try {
                    capturedVersion.set(execution.getExecution().version);
                    callbackSeen.countDown();
                    if (!releaseCallback.await(20, TimeUnit.SECONDS)) throw new AssertionError("Callback barrier timed out");
                    handler.deadExecution(execution, operations);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Callback barrier interrupted", error);
                } finally {
                    callbackFinished.countDown();
                }
            })
            .execute((instance, context) -> { throw new AssertionError("Detector unexpectedly picked work"); });
        var detector = Scheduler.create(source, detectorTask).schedulerName(new SchedulerName.Fixed("p5-detector"))
            .threads(1).pollingInterval(Duration.ofMinutes(1)).heartbeatInterval(HEARTBEAT)
            .missedHeartbeatsLimit(MISSED_HEARTBEATS).build();

        try (var a = launch("a", "hold-paid", 3); var b = launch("b", "hold-paid", 3)) {
            UUID id = enqueue("evt_phase5_delayed_callback");
            TaskRow original = pauseAt(a, id, "retrieval-1");
            detector.start();
            try {
                assertThat(callbackSeen.await(RECOVERY_BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
                assertThat(capturedVersion.get()).isEqualTo(original.version());
                b.start();
                b.awaitMarker("retrieval-1");
                assertState(id, InboxStatus.PROCESSING, 2, 2, null);
                var currentPick = assertNewPick(id, b, original.version());
                releaseCallback.countDown();
                assertThat(callbackFinished.await(RECOVERY_BOUND.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
                assertState(id, InboxStatus.PROCESSING, 2, 2, null);
                assertThat(task(id)).usingRecursiveComparison().ignoringFields("heartbeat").isEqualTo(currentPick);
                b.signal("release-retrieval");
                b.awaitMarker("finished-OK");
                assertState(id, InboxStatus.COMPLETED, 2, 2, null);
                assertThat(task(id)).isNull();
                assertMerchant("FULFILLED", 1);
            } finally {
                releaseCallback.countDown();
                detector.stop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void openFulfillmentTransactionBlocksRecoveryUntilItResolves(boolean rollback) throws Exception {
        String replacementMode = rollback ? "hold-cleanup" : "paid";
        try (var a = launch("a", "hold-transaction", 3); var b = launch("b", replacementMode, 3)) {
            UUID id = enqueue("evt_phase5_locked");
            TaskRow original = pauseAt(a, id, "merchant-writes");
            b.start();
            await().pollInterval(Duration.ofMillis(20)).atMost(RECOVERY_BOUND).until(() -> Boolean.TRUE.equals(
                jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                    WHERE application_name = ? AND cardinality(pg_blocking_pids(pid)) > 0)
                    """, Boolean.class, b.name)));
            b.awaitMarker("scheduler-error");
            assertState(id, InboxStatus.PROCESSING, 1, 1, null);
            assertThat(task(id).version()).isEqualTo(original.version());
            assertThat(b.calls("retrieval")).isZero();
            assertThat(b.calls("fulfillment")).isZero();
            assertMerchant("PENDING", 0);

            if (rollback) {
                // Only the isolated worker's open transaction is terminated. The old JVM stays paused.
                assertThat(jdbc.queryForObject("""
                    SELECT pg_terminate_backend(pid) FROM pg_stat_activity
                    WHERE application_name = ? AND state = 'idle in transaction'
                    """, Boolean.class, a.name)).isTrue();
                b.awaitMarker("terminal-committed");
                assertNewPick(id, b, original.version());
                assertState(id, InboxStatus.COMPLETED, 2, 2, null);
                a.resumeAt("release-transaction");
                a.awaitMarker("finished-STALE_LEASE");
                b.signal("release-cleanup");
            } else {
                a.resumeAt("release-transaction");
            }
            await().atMost(RECOVERY_BOUND).until(() -> task(id) == null);
            int reservations = rollback ? 2 : 1;
            assertState(id, InboxStatus.COMPLETED, reservations, reservations, null);
            assertMerchant("FULFILLED", 1);
            assertThat(a.calls("retrieval")).isEqualTo(1);
            assertThat(a.calls("fulfillment")).isEqualTo(1);
            assertThat(b.calls("retrieval")).isEqualTo(rollback ? 1 : 0);
        }
    }

    @Test
    void failedExhaustedRecoveryRetainsTaskWithoutAdditionalRetrieval() throws Exception {
        try (var a = launch("a", "hold-paid", 1); var b = launch("b", "hold-failed-dead", 1)) {
            UUID id = enqueue("evt_phase5_exhausted");
            TaskRow original = pauseAt(a, id, "retrieval-1");
            jdbc.execute("CREATE SEQUENCE phase5_dead_writes");
            jdbc.execute("""
                CREATE FUNCTION phase5_reject_dead() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.status = 'DEAD' THEN
                        PERFORM nextval('phase5_dead_writes');
                        RAISE check_violation USING MESSAGE = 'Fixture rejected DEAD';
                    END IF;
                    RETURN NEW;
                END $$
                """);
            jdbc.execute("""
                CREATE TRIGGER phase5_reject_dead BEFORE UPDATE ON stripe_inbox_events
                FOR EACH ROW EXECUTE FUNCTION phase5_reject_dead()
                """);
            try {
                b.start();
                b.awaitMarker("before-callback-UNEXPECTED_FAILURE");
                // Sequence state survives rollback and proves the terminal write actually reached PostgreSQL.
                assertThat(jdbc.queryForObject("SELECT is_called FROM phase5_dead_writes", Boolean.class)).isTrue();
                assertThat(jdbc.queryForObject("SELECT last_value FROM phase5_dead_writes", Long.class)).isEqualTo(1);
                var delayed = state(id).nextAttemptAt();
                assertThat(delayed).isNotNull();
                assertState(id, InboxStatus.PROCESSING, 1, 1, delayed);
                assertNewPick(id, b, original.version());
                assertThat(b.calls("retrieval") + b.calls("fulfillment")).isZero();
                assertMerchant("PENDING", 0);
            } finally {
                jdbc.execute("DROP TRIGGER phase5_reject_dead ON stripe_inbox_events");
                jdbc.execute("DROP FUNCTION phase5_reject_dead()");
                jdbc.execute("DROP SEQUENCE phase5_dead_writes");
            }
            b.signal("release-callback");
            b.awaitMarker("terminal-committed");
            assertState(id, InboxStatus.DEAD, 2, 1, null);
            assertThat(task(id).owner()).isEqualTo(b.name);
            b.signal("release-cleanup");
            b.awaitMarker("finished-OK");
            assertState(id, InboxStatus.DEAD, 2, 1, null);
            assertThat(state(id).deadReason()).isEqualTo("RECOVERY_LIMIT");
            assertThat(state(id).deadAt()).isNotNull();
            assertThat(task(id)).isNull();
            a.resumeAt("release-retrieval");
            a.awaitMarker("finished-STALE_LEASE");
            assertState(id, InboxStatus.DEAD, 2, 1, null);
            assertThat(state(id).failureCode()).isEqualTo(FailureCode.RECOVERY_LIMIT_REACHED);
            assertThat(a.calls("retrieval")).isEqualTo(1);
            assertThat(b.calls("retrieval") + b.calls("fulfillment") + a.calls("fulfillment")).isZero();
            assertMerchant("PENDING", 0);
        }
    }

    @Test
    void overlappingDifferentProviderEventsCompleteWithOneEntitlement() throws Exception {
        try (var a = launch("a", "hold-paid", 3); var b = launch("b", "hold-paid", 3)) {
            UUID first = enqueue("evt_phase5_first");
            a.start();
            a.awaitMarker("retrieval-1");
            UUID second = enqueue("evt_phase5_second");
            assertThat(second).isNotEqualTo(first);
            b.start();
            b.awaitMarker("retrieval-1");
            assertState(first, InboxStatus.PROCESSING, 1, 1, null);
            assertState(second, InboxStatus.PROCESSING, 1, 1, null);
            assertThat(task(first).owner()).isEqualTo(a.name);
            assertThat(task(second).owner()).isEqualTo(b.name);
            a.signal("release-retrieval");
            b.signal("release-retrieval");
            a.awaitMarker("finished-OK");
            b.awaitMarker("finished-OK");
            assertState(first, InboxStatus.COMPLETED, 1, 1, null);
            assertState(second, InboxStatus.COMPLETED, 1, 1, null);
            assertThat(task(first)).isNull();
            assertThat(task(second)).isNull();
            assertThat(a.calls("retrieval")).isEqualTo(1);
            assertThat(b.calls("retrieval")).isEqualTo(1);
            assertThat(a.calls("fulfillment")).isEqualTo(1);
            assertThat(b.calls("fulfillment")).isEqualTo(1);
            assertMerchant("FULFILLED", 1);
        }
    }

    private UUID enqueue(String eventId) {
        return new TransactionTemplate(manager).execute(tx -> ingestion.ingest("""
            {"id":"%s","type":"checkout.session.completed","livemode":false,"data":{"object":{"id":"%s"}}}
            """.formatted(eventId, SESSION)).inboxId());
    }

    private InboxProcessingState state(UUID id) {
        return inbox.findProcessingState(id).orElseThrow();
    }

    private void assertState(UUID id, InboxStatus status, long generation, int attempts, Instant due) {
        var state = state(id);
        assertThat(state.status()).isEqualTo(status);
        assertThat(state.generation()).isEqualTo(generation);
        assertThat(state.attempts()).isEqualTo(attempts);
        assertThat(state.nextAttemptAt()).as("persisted due for generation %d", generation).isEqualTo(due);
    }

    private void assertMerchant(String status, long entitlements) {
        assertThat(merchant.countOrders()).isEqualTo(1);
        assertThat(merchant.findOrder(orderId).orElseThrow().status()).isEqualTo(status);
        assertThat(merchant.countEntitlements()).isEqualTo(entitlements);
    }

    private TaskRow assertNewPick(UUID id, Child child, long previousVersion) {
        var pick = task(id);
        assertThat(pick).isNotNull();
        assertThat(pick.picked()).isTrue();
        assertThat(pick.owner()).isEqualTo(child.name);
        assertThat(pick.version()).isGreaterThan(previousVersion);
        return pick;
    }

    private TaskRow pauseAt(Child a, UUID id, String checkpoint) throws Exception {
        a.start();
        a.awaitMarker(checkpoint);
        assertState(id, InboxStatus.PROCESSING, 1, 1, null);
        a.pause();
        var pick = task(id);
        assertThat(pick.picked()).isTrue();
        assertThat(pick.owner()).isEqualTo(a.name);
        assertThat(pick.heartbeat()).isNotNull();
        await().pollInterval(HEARTBEAT).during(HEARTBEAT.multipliedBy(MISSED_HEARTBEATS + 1))
            .atMost(RECOVERY_BOUND).untilAsserted(() -> assertThat(task(id).heartbeat()).isEqualTo(pick.heartbeat()));
        return pick;
    }

    private TaskRow task(UUID id) {
        return jdbc.query("""
            SELECT picked, picked_by, version, last_heartbeat, execution_time, consecutive_failures
            FROM scheduled_tasks WHERE task_name = ? AND task_instance = ?
            """, (rs, n) -> new TaskRow(rs.getBoolean("picked"), rs.getString("picked_by"), rs.getLong("version"),
                rs.getTimestamp("last_heartbeat") == null ? null : rs.getTimestamp("last_heartbeat").toInstant(),
                rs.getTimestamp("execution_time").toInstant(), rs.getInt("consecutive_failures")),
            StripeInboxTaskDefinitions.PROCESS_EVENT_TASK_NAME, id.toString()).stream().findFirst().orElse(null);
    }

    private Child launch(String label, String mode, int budget) throws Exception {
        Path control = Files.createDirectory(controls.resolve(label));
        String name = "p5-" + label;
        String java = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java").toString();
        var builder = new ProcessBuilder(java, "-Xms32m", "-Xmx128m", "-XX:ActiveProcessorCount=2", "-cp",
            System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
            Phase5ProcessWorker.class.getName(), control.toString(), name, mode, Integer.toString(budget),
            orderId.toString(), Boolean.toString(COOPERATIVE));
        builder.environment().putAll(Map.of("P5_TEST_DB_URL", postgres.getJdbcUrl(),
            "P5_TEST_DB_USER", postgres.getUsername(), "P5_TEST_DB_PASSWORD", postgres.getPassword()));
        var process = builder.redirectErrorStream(true).start();
        var output = new ByteArrayOutputStream();
        var capture = Thread.ofPlatform().daemon().name(name + "-output").start(() -> {
            try (var stream = process.getInputStream()) {
                stream.transferTo(output);
            } catch (IOException ignored) {
                // Forcibly exiting a test child may close the pipe.
            }
        });
        var worker = new Child(process, control, name, output, capture);
        try {
            worker.awaitMarker(STARTUP_BOUND, "ready");
            return worker;
        } catch (Exception | AssertionError error) {
            worker.close();
            throw error;
        }
    }

    private record TaskRow(boolean picked, String owner, long version, Instant heartbeat, Instant executionTime, int failures) {}

    private record Child(Process process, Path control, String name, ByteArrayOutputStream output, Thread capture)
            implements AutoCloseable {
        void start() throws IOException {
            signal("start");
        }

        void signal(String marker) throws IOException {
            Files.writeString(control.resolve(marker), "");
        }

        void awaitMarker(String... markers) {
            awaitMarker(RECOVERY_BOUND, markers);
        }

        void awaitMarker(Duration timeout, String... markers) {
            await().alias(name + " " + String.join(" or ", markers)).pollInterval(Duration.ofMillis(20))
                .atMost(timeout).untilAsserted(() -> {
                    assertThat(process.isAlive()).withFailMessage(() -> "Fixture worker exited.\n" + outputText()).isTrue();
                    assertThat(markers).withFailMessage(() -> "Fixture barrier not reached.\n" + outputText())
                        .anyMatch(marker -> Files.exists(control.resolve(marker)));
                });
        }

        long calls(String operation) throws IOException {
            try (var files = Files.list(control)) {
                return files.filter(file -> file.getFileName().toString().startsWith(operation + "-")).count();
            }
        }

        void pause() throws Exception {
            if (COOPERATIVE) {
                signal("pause-housekeeping");
                awaitMarker("housekeeping-paused");
            } else {
                processControl(true);
            }
        }

        void resumeAt(String checkpoint) throws Exception {
            signal(checkpoint);
            if (COOPERATIVE) {
                Files.deleteIfExists(control.resolve("pause-housekeeping"));
            } else {
                processControl(false);
            }
        }

        private void processControl(boolean suspend) throws Exception {
            assertThat(process.isAlive()).isTrue();
            String pid = Long.toString(process.pid());
            var command = LINUX ? new ProcessBuilder("kill", suspend ? "-STOP" : "-CONT", pid)
                : new ProcessBuilder(WINDOWS_PYTHON, "-c",
                    "import psutil,sys; p=psutil.Process(int(sys.argv[1])); "
                        + "p.suspend() if sys.argv[2]=='stop' else p.resume()", pid, suspend ? "stop" : "resume");
            var helper = command.redirectErrorStream(true).start();
            try {
                assertThat(helper.waitFor(5, TimeUnit.SECONDS)).isTrue();
                assertThat(helper.exitValue()).withFailMessage("Process control failed: %s",
                    new String(helper.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).isZero();
            } finally {
                if (helper.isAlive()) helper.destroyForcibly();
            }
            if (LINUX && suspend) {
                await().atMost(Duration.ofSeconds(2)).until(() -> Files.readAllLines(Path.of("/proc", pid, "status"))
                    .stream().anyMatch(line -> line.matches("State:\\s+T.*")));
            }
        }

        private String outputText() {
            return output.toString(StandardCharsets.UTF_8);
        }

        @Override
        public void close() throws InterruptedException {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(capture.join(Duration.ofSeconds(5))).isTrue();
        }
    }
}
