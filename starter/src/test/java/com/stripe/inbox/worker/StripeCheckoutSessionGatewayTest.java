package com.stripe.inbox.worker;

import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.model.checkout.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;

class StripeCheckoutSessionGatewayTest {
    @ParameterizedTest
    @CsvSource({"401,STRIPE_AUTH", "403,STRIPE_AUTH", "429,STRIPE_RATE_LIMIT", "503,STRIPE_SERVER",
        "404,STRIPE_RESOURCE_NOT_FOUND", "400,UNEXPECTED_FAILURE"})
    void providerStatusBecomesAllowlistedDiagnostic(int status, FailureCode expected) {
        var sdkFailure = org.mockito.Mockito.mock(com.stripe.exception.StripeException.class);
        org.mockito.Mockito.when(sdkFailure.getStatusCode()).thenReturn(status);
        var gateway = new StripeCheckoutSessionGateway("sk_test_fake", (id, options) -> { throw sdkFailure; });
        assertThatThrownBy(() -> gateway.retrieve("cs_1")).isInstanceOfSatisfying(ProcessingFailure.class, failure -> {
            assertThat(failure.code()).isEqualTo(expected);
            assertThat(failure.getCause()).isNull();
        });
    }
    @Test
    void mapsAuthoritativeFieldsAndUsesExplicitRequestPolicy() {
        var gateway = new StripeCheckoutSessionGateway("sk_test_fake", (id, options) -> {
            assertThat(options.getMaxNetworkRetries()).isZero();
            assertThat(options.getConnectTimeout()).isEqualTo(5000);
            assertThat(options.getReadTimeout()).isEqualTo(15000);
            Session session = new Session();
            session.setId(id);
            session.setClientReferenceId("order-1");
            session.setPaymentStatus("paid");
            session.setStatus("complete");
            session.setAmountTotal(1200L);
            session.setCurrency("usd");
            session.setCustomer("cus_1");
            session.setLivemode(false);
            return session;
        });
        var view = gateway.retrieve("cs_1");
        assertThat(view.getSessionId()).isEqualTo("cs_1");
        assertThat(view.getClientReferenceId()).isEqualTo("order-1");
        assertThat(view.getAmountTotal()).isEqualTo(1200);
        assertThat(view.getCustomerId()).isEqualTo("cus_1");
    }

    @Test
    void rejectsTransactionBeforeCallingTransport() {
        var gateway = new StripeCheckoutSessionGateway("sk_test_fake", (id, options) -> {
            throw new AssertionError("HTTP must not run");
        });
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> gateway.retrieve("cs_1")).isInstanceOf(IllegalStateException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void networkFailureWithNoHttpStatusRemainsRecoverable() {
        var gateway = new StripeCheckoutSessionGateway("sk_test_fake", (id, options) -> {
            throw new ApiConnectionException("private response");
        });
        assertThatThrownBy(() -> gateway.retrieve("cs_1"))
            .isInstanceOf(TransientStripeException.class).hasMessage("STRIPE_NETWORK");
    }

    @Test
    void credentialsCanBeRepairedButMissingResourceIsTerminal() {
        var auth = new StripeCheckoutSessionGateway("sk_test_fake", (id, options) -> {
            throw new AuthenticationException("private", "req_1", "bad_key", 401);
        });
        assertThatThrownBy(() -> auth.retrieve("cs_1")).isInstanceOf(TransientStripeException.class);
        var missing = new StripeCheckoutSessionGateway("sk_test_fake", (id, options) -> {
            throw new InvalidRequestException("private", "id", "req_1", "resource_missing", 404, null);
        });
        assertThatThrownBy(() -> missing.retrieve("cs_1")).isInstanceOf(PermanentStripeException.class);
    }
}
