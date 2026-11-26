package com.stripe.inbox.repository;

import com.stripe.inbox.domain.InboxStatus;
import com.stripe.inbox.domain.ProviderEventIdentity;
import com.stripe.inbox.domain.StripeInboxEvent;
import com.stripe.inbox.testutil.PostgresIntegrationTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StripeInboxRepositoryIntegrationTest extends PostgresIntegrationTestBase {

    private static DataSource dataSource;
    private static JdbcTemplate jdbcTemplate;
    private static StripeInboxRepository repository;

    @BeforeAll
    static void initDatabase() {
        dataSource = new DriverManagerDataSource(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword()
        );

        Flyway flyway = Flyway.configure()
            .dataSource(dataSource)
            .locations("classpath:db/migration")
            .cleanDisabled(false)
            .load();
        flyway.migrate();

        jdbcTemplate = new JdbcTemplate(dataSource);
        repository = new JdbcStripeInboxRepository(jdbcTemplate);
    }

    @BeforeEach
    void cleanTables() {
        jdbcTemplate.execute("TRUNCATE TABLE stripe_inbox_events");
    }

    @Test
    @DisplayName("Single insert persists row and returns INSERTED")
    void singleInsertSucceeds() {
        ProviderEventIdentity identity = ProviderEventIdentity.of(null, false, "evt_single_1");
        String payload = "{\"id\":\"evt_single_1\",\"type\":\"checkout.session.completed\"}";
        StripeInboxEvent event = StripeInboxEvent.createNewPending(identity, "checkout.session.completed", "cs_123", payload);

        InsertResult result = repository.insert(event);

        assertThat(result).isEqualTo(InsertResult.INSERTED);
        assertThat(repository.count()).isEqualTo(1);

        Optional<StripeInboxEvent> found = repository.findById(event.getId());
        assertThat(found).isPresent();
        assertThat(found.get().getStripeEventId()).isEqualTo("evt_single_1");
        assertThat(found.get().getStripeAccountId()).isEqualTo(ProviderEventIdentity.PLATFORM_ACCOUNT_ID);
        assertThat(found.get().getStatus()).isEqualTo(InboxStatus.PENDING);
        assertThat(found.get().getPayload()).isEqualTo(payload);
        assertThat(found.get().getPayloadDigest()).isEqualTo(StripeInboxEvent.calculateDigest(payload));
    }

    @Test
    @DisplayName("Duplicate insert with identical provider identity returns DUPLICATE and preserves original row")
    void duplicateInsertHandledSafely() {
        ProviderEventIdentity identity = ProviderEventIdentity.of("acct_merchant_1", true, "evt_dup_1");
        String payload1 = "{\"id\":\"evt_dup_1\",\"delivery\":1}";
        String payload2 = "{\"id\":\"evt_dup_1\",\"delivery\":2}";

        StripeInboxEvent first = StripeInboxEvent.createNewPending(identity, "checkout.session.completed", "cs_1", payload1);
        StripeInboxEvent second = StripeInboxEvent.createNewPending(identity, "checkout.session.completed", "cs_1", payload2);

        InsertResult res1 = repository.insert(first);
        InsertResult res2 = repository.insert(second);

        assertThat(res1).isEqualTo(InsertResult.INSERTED);
        assertThat(res2).isEqualTo(InsertResult.DUPLICATE);
        assertThat(repository.count()).isEqualTo(1);

        // Original row is preserved without modification
        Optional<StripeInboxEvent> found = repository.findByProviderIdentity(identity);
        assertThat(found).isPresent();
        assertThat(found.get().getId()).isEqualTo(first.getId());
        assertThat(found.get().getPayload()).isEqualTo(payload1);
    }

    @Test
    @DisplayName("Same event ID with different account or livemode are distinct provider events")
    void differentAccountOrLivemodeAllowed() {
        ProviderEventIdentity platformTest = ProviderEventIdentity.of(null, false, "evt_shared_id");
        ProviderEventIdentity platformLive = ProviderEventIdentity.of(null, true, "evt_shared_id");
        ProviderEventIdentity connectedTest = ProviderEventIdentity.of("acct_partner_99", false, "evt_shared_id");

        StripeInboxEvent event1 = StripeInboxEvent.createNewPending(platformTest, "checkout.session.completed", "cs_1", "{}");
        StripeInboxEvent event2 = StripeInboxEvent.createNewPending(platformLive, "checkout.session.completed", "cs_1", "{}");
        StripeInboxEvent event3 = StripeInboxEvent.createNewPending(connectedTest, "checkout.session.completed", "cs_1", "{}");

        assertThat(repository.insert(event1)).isEqualTo(InsertResult.INSERTED);
        assertThat(repository.insert(event2)).isEqualTo(InsertResult.INSERTED);
        assertThat(repository.insert(event3)).isEqualTo(InsertResult.INSERTED);

        assertThat(repository.count()).isEqualTo(3);
    }

    @Test
    @DisplayName("Platform account variants (null, empty, 'platform') normalize to _platform_ and conflict safely")
    void platformVariantsConflictSafely() {
        ProviderEventIdentity idNull = ProviderEventIdentity.of(null, false, "evt_norm_1");
        ProviderEventIdentity idEmpty = ProviderEventIdentity.of("   ", false, "evt_norm_1");
        ProviderEventIdentity idPlatform = ProviderEventIdentity.of("platform", false, "evt_norm_1");

        StripeInboxEvent e1 = StripeInboxEvent.createNewPending(idNull, "checkout.session.completed", "cs_1", "{}");
        StripeInboxEvent e2 = StripeInboxEvent.createNewPending(idEmpty, "checkout.session.completed", "cs_1", "{}");
        StripeInboxEvent e3 = StripeInboxEvent.createNewPending(idPlatform, "checkout.session.completed", "cs_1", "{}");

        assertThat(repository.insert(e1)).isEqualTo(InsertResult.INSERTED);
        assertThat(repository.insert(e2)).isEqualTo(InsertResult.DUPLICATE);
        assertThat(repository.insert(e3)).isEqualTo(InsertResult.DUPLICATE);

        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Concurrent duplicate inserts: exactly 1 succeeds with INSERTED and exactly 1 row persists")
    void concurrentDuplicateDeliveryRaceSafety() throws Exception {
        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch readyLatch = new CountDownLatch(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);

        AtomicInteger insertedCount = new AtomicInteger();
        AtomicInteger duplicateCount = new AtomicInteger();

        ProviderEventIdentity identity = ProviderEventIdentity.of("acct_race_test", false, "evt_race_1");

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    StripeInboxEvent event = StripeInboxEvent.createNewPending(
                        identity, "checkout.session.completed", "cs_race", "{\"race\":true}"
                    );
                    InsertResult res = repository.insert(event);
                    if (res == InsertResult.INSERTED) {
                        insertedCount.incrementAndGet();
                    } else if (res == InsertResult.DUPLICATE) {
                        duplicateCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();
        startLatch.countDown(); // Release all threads at once
        doneLatch.await();
        executor.shutdown();

        assertThat(insertedCount.get()).isEqualTo(1);
        assertThat(duplicateCount.get()).isEqualTo(threads - 1);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Status updates validate allowed transitions")
    void statusTransitionValidation() {
        ProviderEventIdentity identity = ProviderEventIdentity.of(null, false, "evt_status_1");
        StripeInboxEvent event = StripeInboxEvent.createNewPending(identity, "checkout.session.completed", "cs_1", "{}");
        repository.insert(event);

        // Valid transition: PENDING -> PROCESSING
        boolean updatedToProcessing = repository.updateStatus(event.getId(), InboxStatus.PENDING, InboxStatus.PROCESSING);
        assertThat(updatedToProcessing).isTrue();

        // Valid transition: PROCESSING -> COMPLETED
        boolean updatedToCompleted = repository.updateStatus(event.getId(), InboxStatus.PROCESSING, InboxStatus.COMPLETED);
        assertThat(updatedToCompleted).isTrue();

        Optional<StripeInboxEvent> completedEvent = repository.findById(event.getId());
        assertThat(completedEvent).isPresent();
        assertThat(completedEvent.get().getStatus()).isEqualTo(InboxStatus.COMPLETED);
        assertThat(completedEvent.get().getCompletedAt()).isNotNull();

        // Invalid transition: COMPLETED -> PROCESSING should throw IllegalStateException
        assertThatThrownBy(() -> repository.updateStatus(event.getId(), InboxStatus.COMPLETED, InboxStatus.PROCESSING))
            .isInstanceOf(IllegalStateException.class);
    }
}
