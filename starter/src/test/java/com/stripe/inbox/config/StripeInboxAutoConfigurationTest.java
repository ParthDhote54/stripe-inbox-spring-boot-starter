package com.stripe.inbox.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.stripe.inbox.testutil.PostgresIntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

class StripeInboxAutoConfigurationTest extends PostgresIntegrationTestBase {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(StripeInboxAutoConfiguration.class))
        .withUserConfiguration(Infrastructure.class);

    @Test
    void explicitlyRequestedExecutionFailsWithoutWorkerDependencies() {
        context.withPropertyValues("stripe.inbox.scheduler-execution-enabled=true").run(result -> {
            assertThat(result).hasFailed();
            assertThat(result.getStartupFailure()).hasStackTraceContaining("CheckoutEventProcessingService");
        });
    }

    @Test
    void invalidRetrySettingsFailAtStartup() {
        context.withPropertyValues("stripe.inbox.retry.max-attempts=0").run(result -> {
            assertThat(result).hasFailed();
            assertThat(result.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class);
        });
    }

    @Test
    void defaultIsIngestionOnlyAndDoesNotReplaceApplicationDataSource() {
        context.run(result -> {
            assertThat(result).hasNotFailed().doesNotHaveBean(Scheduler.class).hasSingleBean(DataSource.class);
            assertThat(result.getBean(DataSource.class)).isInstanceOf(DriverManagerDataSource.class);
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class Infrastructure {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        }
        @Bean JdbcTemplate jdbcTemplate(DataSource source) { return new JdbcTemplate(source); }
        @Bean PlatformTransactionManager transactionManager(DataSource source) {
            return new DataSourceTransactionManager(source);
        }
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
    }
}
