package com.stripe.inbox.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;
import java.time.Duration;

@ConfigurationProperties(prefix = "stripe.inbox")
public class StripeInboxProperties {

    /**
     * Whether Stripe Inbox webhook ingestion is enabled.
     */
    private boolean enabled = true;

    /**
     * URL path for the Stripe webhook ingestion endpoint.
     */
    private String webhookPath = "/stripe/webhook";

    /**
     * Configured Stripe webhook signing secrets.
     * Supports multiple secrets to facilitate zero-downtime secret rotation.
     * Must be provided via environment variable; never hardcode.
     */
    private List<String> webhookSecrets = new ArrayList<>();

    /**
     * Maximum allowed request body size in bytes.
     * Defaults to 256 KiB (262,144 bytes).
     */
    private int maxPayloadSizeBytes = 256 * 1024;

    /**
     * Maximum allowed clock drift tolerance in seconds for signature verification.
     * Defaults to 300 seconds (5 minutes), matching Stripe SDK default.
     *
     * <p>Security note: this tolerance prevents the SDK from rejecting legitimate events
     * delivered with minor clock drift. It does NOT prevent replay attacks within the
     * tolerance window — persistent deduplication via the inbox unique constraint handles that.
     */
    private long signatureToleranceSeconds = 300L;

    /**
     * Whether the db-scheduler background polling and execution is enabled.
     * Set true only when a real CheckoutFulfillmentSpi implementation is registered.
     * Kept false by default so that tests and applications that have not yet registered
     * a fulfillment SPI do not accidentally consume and fail events.
     */
    private boolean schedulerExecutionEnabled = false;

    /**
     * Stripe REST API key used by the worker to retrieve Checkout Session details.
     * Must be supplied via environment variable (STRIPE_API_KEY or similar).
     * Never log or print this value.
     * Required only when schedulerExecutionEnabled=true.
     */
    private String stripeApiKey;

    /**
     * db-scheduler polling interval in seconds. Defaults to 10 seconds.
     * Lower values increase database load; higher values increase event latency.
     */
    private int schedulerPollingIntervalSeconds = 10;
    private Retry retry = new Retry();

    public Retry getRetry() { return retry; }
    public void setRetry(Retry retry) { this.retry = retry; }

    public static class Retry {
        private int maxAttempts = 8;
        private Duration initialDelay = Duration.ofSeconds(30);
        private Duration maxDelay = Duration.ofMinutes(30);
        private double multiplier = 2;
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int value) { maxAttempts = value; }
        public Duration getInitialDelay() { return initialDelay; }
        public void setInitialDelay(Duration value) { initialDelay = value; }
        public Duration getMaxDelay() { return maxDelay; }
        public void setMaxDelay(Duration value) { maxDelay = value; }
        public double getMultiplier() { return multiplier; }
        public void setMultiplier(double value) { multiplier = value; }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getWebhookPath() {
        return webhookPath;
    }

    public void setWebhookPath(String webhookPath) {
        this.webhookPath = webhookPath;
    }

    public List<String> getWebhookSecrets() {
        return webhookSecrets;
    }

    public void setWebhookSecrets(List<String> webhookSecrets) {
        this.webhookSecrets = webhookSecrets;
    }

    public int getMaxPayloadSizeBytes() {
        return maxPayloadSizeBytes;
    }

    public void setMaxPayloadSizeBytes(int maxPayloadSizeBytes) {
        this.maxPayloadSizeBytes = maxPayloadSizeBytes;
    }

    public long getSignatureToleranceSeconds() {
        return signatureToleranceSeconds;
    }

    public void setSignatureToleranceSeconds(long signatureToleranceSeconds) {
        this.signatureToleranceSeconds = signatureToleranceSeconds;
    }

    public boolean isSchedulerExecutionEnabled() {
        return schedulerExecutionEnabled;
    }

    public void setSchedulerExecutionEnabled(boolean schedulerExecutionEnabled) {
        this.schedulerExecutionEnabled = schedulerExecutionEnabled;
    }

    public String getStripeApiKey() {
        return stripeApiKey;
    }

    public void setStripeApiKey(String stripeApiKey) {
        this.stripeApiKey = stripeApiKey;
    }

    public int getSchedulerPollingIntervalSeconds() {
        return schedulerPollingIntervalSeconds;
    }

    public void setSchedulerPollingIntervalSeconds(int schedulerPollingIntervalSeconds) {
        this.schedulerPollingIntervalSeconds = schedulerPollingIntervalSeconds;
    }
}
