package com.stripe.inbox.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.stripe.inbox.classification.EventClassifier;
import com.stripe.inbox.controller.StripeWebhookController;
import com.stripe.inbox.repository.JdbcStripeInboxRepository;
import com.stripe.inbox.repository.StripeInboxRepository;
import com.stripe.inbox.scheduler.StripeInboxTaskDefinitions;
import com.stripe.inbox.scheduler.StripeInboxFailureHandler;
import com.stripe.inbox.service.StripeInboxIngestionService;
import com.stripe.inbox.verification.WebhookSignatureVerifier;
import com.stripe.inbox.worker.CheckoutEventProcessingService;
import com.stripe.inbox.worker.CheckoutFulfillmentSpi;
import com.stripe.inbox.worker.StripeCheckoutSessionGateway;
import com.stripe.inbox.worker.CheckoutRetryPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.time.Duration;

/**
 * Spring Boot auto-configuration for the Stripe Inbox starter.
 *
 * <h2>Bean activation model:</h2>
 * <ul>
 *   <li>All ingestion beans (repository, classifier, ingestion service, controller) are
 *       always created when the auto-configuration runs.</li>
 *   <li>The {@link CheckoutEventProcessingService} and {@link StripeCheckoutSessionGateway}
 *       are only created when a {@link CheckoutFulfillmentSpi} bean is present in the
 *       application context (provided by the integrating application).</li>
 *   <li>The {@link Scheduler} (background polling) is only started when both
 *       {@code stripe.inbox.scheduler-execution-enabled=true} AND a {@link CheckoutFulfillmentSpi}
 *       is present. This prevents background processing in applications that have not
 *       yet implemented the SPI.</li>
 * </ul>
 *
 * <h2>Transaction awareness:</h2>
 * The enqueue client wraps the application DataSource in
 * {@link TransactionAwareDataSourceProxy}. This makes the db-scheduler's JDBC calls
 * participate in the Spring transaction currently bound to the thread, which is how
 * TX1 (inbox INSERT + scheduled_tasks INSERT) stays atomic.
 */
@AutoConfiguration(after = DataSourceAutoConfiguration.class)
@EnableConfigurationProperties(StripeInboxProperties.class)
public class StripeInboxAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(StripeInboxAutoConfiguration.class);

    // ─── Core infrastructure ──────────────────────────────────────────────────

    // ─── Ingestion beans (always present) ────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    public EventClassifier eventClassifier(ObjectMapper objectMapper) {
        return new EventClassifier(objectMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    public WebhookSignatureVerifier webhookSignatureVerifier(StripeInboxProperties properties) {
        return new WebhookSignatureVerifier(
            properties.getWebhookSecrets(),
            properties.getSignatureToleranceSeconds()
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public StripeInboxRepository stripeInboxRepository(JdbcTemplate jdbcTemplate) {
        return new JdbcStripeInboxRepository(jdbcTemplate);
    }

    // ─── Worker beans (only when SPI is provided) ─────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    public CheckoutRetryPolicy checkoutRetryPolicy(StripeInboxProperties properties) {
        var retry = properties.getRetry();
        return new CheckoutRetryPolicy(retry.getMaxAttempts(), retry.getInitialDelay(), retry.getMaxDelay(), retry.getMultiplier());
    }

    /**
     * The session gateway performs Stripe API calls OUTSIDE transactions.
     * Only created if a Stripe API key is configured and a fulfillment SPI exists.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(CheckoutFulfillmentSpi.class)
    @ConditionalOnProperty(prefix = "stripe.inbox", name = "stripe-api-key", matchIfMissing = false)
    public StripeCheckoutSessionGateway stripeCheckoutSessionGateway(StripeInboxProperties properties) {
        String apiKey = properties.getStripeApiKey();
        // Never log the API key — log only that it was configured
        log.info("Configuring StripeCheckoutSessionGateway with livemode={}", apiKey.startsWith("sk_live_"));
        return new StripeCheckoutSessionGateway(apiKey);
    }

    /**
     * The processing service orchestrates TX2, Stripe API call, and TX3.
     * Only created when all three dependencies are available.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({CheckoutFulfillmentSpi.class, StripeCheckoutSessionGateway.class})
    public CheckoutEventProcessingService checkoutEventProcessingService(
        StripeInboxRepository inboxRepository,
        StripeCheckoutSessionGateway sessionGateway,
        CheckoutFulfillmentSpi fulfillmentSpi,
        PlatformTransactionManager transactionManager,
        CheckoutRetryPolicy retryPolicy
    ) {
        return new CheckoutEventProcessingService(
            inboxRepository, sessionGateway, fulfillmentSpi, transactionManager, retryPolicy
        );
    }

    /**
     * The task definition. When a {@link CheckoutEventProcessingService} is available,
     * we create a real handler. Otherwise execution fails explicitly so a scheduler
     * cannot mistake unfinished work for successful completion.
     */
    @Bean
    @ConditionalOnMissingBean(name = "stripeInboxProcessEventTask")
    public OneTimeTask<Void> stripeInboxProcessEventTask(
        java.util.Optional<CheckoutEventProcessingService> processingServiceOpt,
        StripeInboxFailureHandler failureHandler
    ) {
        if (processingServiceOpt.isPresent()) {
            log.info("Registering Stripe Inbox task handler with real CheckoutEventProcessingService");
            return StripeInboxTaskDefinitions.buildProcessEventTask(processingServiceOpt.get(), failureHandler);
        } else {
            return StripeInboxTaskDefinitions.PROCESS_EVENT_TASK;
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public StripeInboxFailureHandler stripeInboxFailureHandler(StripeInboxRepository repository,
            CheckoutRetryPolicy policy, PlatformTransactionManager manager, JdbcTemplate jdbcTemplate) {
        return new StripeInboxFailureHandler(repository, policy, manager, jdbcTemplate);
    }

    @Bean
    @Primary
    @ConditionalOnMissingBean(value = SchedulerClient.class, ignored = Scheduler.class)
    public SchedulerClient schedulerClient(
        DataSource dataSource,
        OneTimeTask<Void> stripeInboxProcessEventTask
    ) {
        // Wrap only the scheduler client; leave Boot's DataSource and transaction manager intact.
        DataSource transactional = dataSource instanceof TransactionAwareDataSourceProxy
            ? dataSource : new TransactionAwareDataSourceProxy(dataSource);
        return StripeInboxTaskDefinitions.createSchedulerClient(transactional, stripeInboxProcessEventTask);
    }

    @Bean
    @ConditionalOnMissingBean
    public StripeInboxIngestionService stripeInboxIngestionService(
        EventClassifier eventClassifier,
        StripeInboxRepository inboxRepository,
        SchedulerClient schedulerClient
    ) {
        return new StripeInboxIngestionService(eventClassifier, inboxRepository, schedulerClient);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "stripe.inbox", name = "enabled", havingValue = "true", matchIfMissing = true)
    public StripeWebhookController stripeWebhookController(
        StripeInboxProperties properties,
        WebhookSignatureVerifier signatureVerifier,
        StripeInboxIngestionService ingestionService
    ) {
        return new StripeWebhookController(properties, signatureVerifier, ingestionService);
    }

    // ─── Background scheduler (opt-in) ───────────────────────────────────────

    /**
     * The db-scheduler {@link Scheduler} bean — starts background polling when:
     * <ol>
     *   <li>{@code stripe.inbox.scheduler-execution-enabled=true}</li>
     *   <li>A {@link CheckoutFulfillmentSpi} bean is registered</li>
     * </ol>
     *
     * <p>Interview: Why not always start the scheduler?
     * An application may import the starter to get the ingestion HTTP endpoint
     * (webhook receiver) without being ready to process events yet. Keeping the
     * Scheduler disabled by default prevents premature execution. The property flag
     * is an explicit operator decision: "I have configured an API key and an SPI,
     * and I am ready for the worker to run."
     *
     * <p>Interview: Why is this NOT a {@code SchedulerClient}?
     * {@code SchedulerClient} only enqueues tasks. {@code Scheduler} also polls and
     * executes them. We always need a {@code SchedulerClient} (for TX1 enqueueing).
     * We only need the full {@code Scheduler} when we want background execution.
     */
    @Bean(destroyMethod = "stop")
    @DependsOnDatabaseInitialization
    @ConditionalOnMissingBean(Scheduler.class)
    @ConditionalOnProperty(prefix = "stripe.inbox", name = "scheduler-execution-enabled", havingValue = "true")
    public Scheduler stripeInboxScheduler(
        DataSource dataSource,
        OneTimeTask<Void> stripeInboxProcessEventTask,
        CheckoutEventProcessingService processingService,
        StripeInboxProperties properties
    ) {
        int pollingIntervalSeconds = properties.getSchedulerPollingIntervalSeconds();
        if (pollingIntervalSeconds < 1) {
            throw new IllegalArgumentException("Scheduler polling interval must be positive");
        }
        log.info("Starting Stripe Inbox db-scheduler with polling interval {}s", pollingIntervalSeconds);

        Scheduler scheduler = Scheduler.create(dataSource, stripeInboxProcessEventTask)
            .pollingInterval(Duration.ofSeconds(pollingIntervalSeconds))
            .schedulerName(new com.github.kagkarlsson.scheduler.SchedulerName.Fixed(
                "stripe-inbox-" + java.util.UUID.randomUUID()))
            .build();

        scheduler.start();
        log.info("Stripe Inbox db-scheduler started");
        return scheduler;
    }
}
