package com.stripe.inbox.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.inbox.config.StripeInboxProperties;
import com.stripe.inbox.service.IngestionOutcome;
import com.stripe.inbox.service.IngestionResult;
import com.stripe.inbox.service.MalformedEventException;
import com.stripe.inbox.service.StripeInboxIngestionService;
import com.stripe.inbox.testutil.StripeTestSignatureHelper;
import com.stripe.inbox.verification.WebhookSignatureVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class StripeWebhookControllerTest {

    private MockMvc mockMvc;
    private WebhookSignatureVerifier signatureVerifier;
    private StripeInboxIngestionService ingestionService;
    private StripeInboxProperties properties;

    private static final String SECRET = "whsec_mock_test_secret";
    private static final String VALID_PAYLOAD = """
        {
          "id": "evt_test_100",
          "type": "checkout.session.completed",
          "livemode": false,
          "data": { "object": { "id": "cs_test_100" } }
        }
        """;

    @BeforeEach
    void setUp() {
        properties = new StripeInboxProperties();
        properties.setWebhookSecrets(List.of(SECRET));
        properties.setMaxPayloadSizeBytes(256 * 1024);

        signatureVerifier = mock(WebhookSignatureVerifier.class);
        ingestionService = mock(StripeInboxIngestionService.class);

        StripeWebhookController controller = new StripeWebhookController(properties, signatureVerifier, ingestionService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("Valid signature and supported event returns HTTP 200 with accepted status")
    void validRequestAccepted() throws Exception {
        UUID inboxId = UUID.randomUUID();
        when(ingestionService.ingest(anyString()))
            .thenReturn(new IngestionResult(IngestionOutcome.ACCEPTED, inboxId, false));

        mockMvc.perform(post("/stripe/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", "t=123,v1=abc")
                .content(VALID_PAYLOAD))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("accepted"))
            .andExpect(jsonPath("$.inboxId").value(inboxId.toString()))
            .andExpect(jsonPath("$.duplicate").value(false));

        verify(signatureVerifier).verify(anyString(), anyString());
        verify(ingestionService).ingest(anyString());
    }

    @Test
    @DisplayName("Duplicate event returns HTTP 200 with duplicate status")
    void duplicateEventReturnsOk() throws Exception {
        UUID inboxId = UUID.randomUUID();
        when(ingestionService.ingest(anyString()))
            .thenReturn(new IngestionResult(IngestionOutcome.DUPLICATE, inboxId, true));

        mockMvc.perform(post("/stripe/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", "t=123,v1=abc")
                .content(VALID_PAYLOAD))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("duplicate"))
            .andExpect(jsonPath("$.duplicate").value(true));
    }

    @Test
    @DisplayName("Ignored unsupported event returns HTTP 200 with ignored status")
    void ignoredEventReturnsOk() throws Exception {
        UUID inboxId = UUID.randomUUID();
        when(ingestionService.ingest(anyString()))
            .thenReturn(new IngestionResult(IngestionOutcome.IGNORED, inboxId, false));

        mockMvc.perform(post("/stripe/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", "t=123,v1=abc")
                .content(VALID_PAYLOAD))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ignored"));
    }

    @Test
    @DisplayName("Missing signature header returns HTTP 400")
    void missingSignatureReturnsBadRequest() throws Exception {
        mockMvc.perform(post("/stripe/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_PAYLOAD))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Missing Stripe-Signature header"));

        verify(ingestionService, never()).ingest(anyString());
    }

    @Test
    @DisplayName("Invalid signature returns HTTP 400")
    void invalidSignatureReturnsBadRequest() throws Exception {
        doThrow(new SignatureVerificationException("Invalid signature", "sig"))
            .when(signatureVerifier).verify(anyString(), anyString());

        mockMvc.perform(post("/stripe/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", "invalid_sig")
                .content(VALID_PAYLOAD))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Invalid Stripe signature"));

        verify(ingestionService, never()).ingest(anyString());
    }

    @Test
    @DisplayName("Oversized payload exceeding maxPayloadSizeBytes returns HTTP 413 Payload Too Large")
    void oversizedPayloadReturns413() throws Exception {
        properties.setMaxPayloadSizeBytes(100); // 100 bytes limit

        String largeBody = "a".repeat(101);

        mockMvc.perform(post("/stripe/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", "t=123,v1=abc")
                .content(largeBody))
            .andExpect(status().isPayloadTooLarge());

        verify(signatureVerifier, never()).verify(anyString(), anyString());
        verify(ingestionService, never()).ingest(anyString());
    }

    @Test
    @DisplayName("Malformed JSON payload returns HTTP 400")
    void malformedPayloadReturnsBadRequest() throws Exception {
        when(ingestionService.ingest(anyString()))
            .thenThrow(new MalformedEventException("Missing or invalid required 'id' field"));

        mockMvc.perform(post("/stripe/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", "t=123,v1=abc")
                .content("{\"type\":\"checkout.session.completed\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("Missing or invalid required 'id' field"));
    }
}
