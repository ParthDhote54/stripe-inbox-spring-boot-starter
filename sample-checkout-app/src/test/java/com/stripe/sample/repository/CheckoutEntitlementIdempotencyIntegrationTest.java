package com.stripe.sample.repository;

import com.stripe.sample.domain.Entitlement;
import com.stripe.sample.domain.Order;
import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class CheckoutEntitlementIdempotencyIntegrationTest extends SamplePostgresTestBase {

    private static DataSource dataSource;
    private static JdbcTemplate jdbcTemplate;
    private static SampleCheckoutRepository checkoutRepository;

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
        checkoutRepository = new SampleCheckoutRepository(jdbcTemplate);
    }

    @BeforeEach
    void cleanTables() {
        jdbcTemplate.execute("TRUNCATE TABLE entitlements");
        jdbcTemplate.execute("TRUNCATE TABLE orders");
    }

    @Test
    @DisplayName("Duplicate entitlement grant attempt with same checkout_session_id returns ALREADY_GRANTED and preserves single record")
    void duplicateEntitlementIsIdempotent() {
        String checkoutSessionId = "cs_idempotent_test_100";
        Entitlement firstGrant = Entitlement.grant(checkoutSessionId, "cus_123", "PRO_MEMBERSHIP");
        Entitlement secondGrant = Entitlement.grant(checkoutSessionId, "cus_123", "PRO_MEMBERSHIP");

        SampleCheckoutRepository.EntitlementGrantResult res1 = checkoutRepository.grantEntitlement(firstGrant);
        SampleCheckoutRepository.EntitlementGrantResult res2 = checkoutRepository.grantEntitlement(secondGrant);

        assertThat(res1).isEqualTo(SampleCheckoutRepository.EntitlementGrantResult.GRANTED);
        assertThat(res2).isEqualTo(SampleCheckoutRepository.EntitlementGrantResult.ALREADY_GRANTED);
        assertThat(checkoutRepository.countEntitlements()).isEqualTo(1);

        assertThat(checkoutRepository.findEntitlementBySessionId(checkoutSessionId))
            .isPresent()
            .get()
            .extracting(Entitlement::id)
            .isEqualTo(firstGrant.id());
    }

    @Test
    @DisplayName("Concurrent entitlement grant: exactly 1 thread succeeds with GRANTED and 1 record is persisted")
    void concurrentEntitlementGrantRaceSafety() throws Exception {
        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch readyLatch = new CountDownLatch(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);

        AtomicInteger grantedCount = new AtomicInteger();
        AtomicInteger alreadyGrantedCount = new AtomicInteger();

        String checkoutSessionId = "cs_concurrent_race_session_200";

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    Entitlement entitlement = Entitlement.grant(checkoutSessionId, "cus_race_user", "COURSE_ACCESS");
                    SampleCheckoutRepository.EntitlementGrantResult res = checkoutRepository.grantEntitlement(entitlement);
                    if (res == SampleCheckoutRepository.EntitlementGrantResult.GRANTED) {
                        grantedCount.incrementAndGet();
                    } else {
                        alreadyGrantedCount.incrementAndGet();
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        readyLatch.await();
        startLatch.countDown();
        doneLatch.await();
        executor.shutdown();

        assertThat(grantedCount.get()).isEqualTo(1);
        assertThat(alreadyGrantedCount.get()).isEqualTo(threads - 1);
        assertThat(checkoutRepository.countEntitlements()).isEqualTo(1);
    }

    @Test
    @DisplayName("Orders table enforces unique checkout_session_id constraint")
    void ordersTableEnforcesUniqueCheckoutSessionId() {
        String checkoutSessionId = "cs_order_session_300";
        Order order1 = new Order(
            UUID.randomUUID(), "ORD-1", checkoutSessionId, "buyer@example.com", 2999, "usd", "PAID", Instant.now()
        );
        Order order2 = new Order(
            UUID.randomUUID(), "ORD-2", checkoutSessionId, "buyer@example.com", 2999, "usd", "PAID", Instant.now()
        );

        boolean createdFirst = checkoutRepository.createOrder(order1);
        boolean createdSecond = checkoutRepository.createOrder(order2);

        assertThat(createdFirst).isTrue();
        assertThat(createdSecond).isFalse();
        assertThat(checkoutRepository.countOrders()).isEqualTo(1);
    }
}
