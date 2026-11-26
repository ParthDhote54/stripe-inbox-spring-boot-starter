package com.stripe.sample;

import com.stripe.sample.testutil.SamplePostgresTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class SampleCheckoutAppStartupTest extends SamplePostgresTestBase {

    @Autowired
    private ApplicationContext applicationContext;

    @Test
    @DisplayName("Sample checkout application context loads cleanly with all migrations applied")
    void contextLoadsCleanly() {
        assertThat(applicationContext).isNotNull();
        assertThat(applicationContext.containsBean("stripeWebhookController")).isTrue();
        assertThat(applicationContext.containsBean("stripeInboxIngestionService")).isTrue();
        assertThat(applicationContext.containsBean("schedulerClient")).isTrue();
    }
}
