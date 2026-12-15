package io.camunda.connector.apify.inbound;

import static io.camunda.connector.apify.inbound.InboundTestFixtures.OBJECT_MAPPER;
import static io.camunda.connector.apify.inbound.InboundTestFixtures.TEST_WEBHOOK_SECRET;
import static io.camunda.connector.apify.inbound.InboundTestFixtures.activateWithTestSecret;
import static io.camunda.connector.apify.inbound.InboundTestFixtures.createMockContext;
import static io.camunda.connector.apify.inbound.InboundTestFixtures.createMockPayload;
import static io.camunda.connector.apify.inbound.InboundTestFixtures.defaultActorClientMock;
import static io.camunda.connector.apify.inbound.InboundTestFixtures.webhookWithSecretMock;
import static io.camunda.connector.apify.inbound.dto.ResourceType.ACTOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.camunda.connector.api.inbound.InboundConnectorContext;
import io.camunda.connector.api.inbound.webhook.WebhookConnectorException.WebhookSecurityException;
import io.camunda.connector.api.inbound.webhook.WebhookProcessingPayload;
import io.camunda.connector.apify.common.ApifyClient;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;

/**
 * Apify webhooks carry no signature, so the connector registers a secret in the webhook's
 * headers template and rejects deliveries that don't present it.
 */
class ApifyInboundWebhookAuthTest {

    private static final String EVENT = """
            {"eventType": "ACTOR.RUN.SUCCEEDED", "resource": {"id": "run123"}}
            """;

    @Nested
    class Registration {

        @Test
        void sendsARandomBearerSecretInTheHeadersTemplate() throws Exception {
            String first = activateAndCaptureCreatedSecret();
            String second = activateAndCaptureCreatedSecret();

            // 32 random bytes, base64url without padding.
            assertThat(first).matches("[A-Za-z0-9_-]{43}");
            assertThat(second).isNotEqualTo(first);
        }

        @Test
        void adoptsTheSecretOfAnExistingWebhook() throws Exception {
            // A restart or another runtime replica gets the existing webhook back for the same
            // idempotency key, so it must accept the secret already registered in Apify.
            ApifyInboundExecutable executable = new ApifyInboundExecutable();
            try (MockedConstruction<ApifyClient> mocked = Mockito.mockConstruction(ApifyClient.class,
                    webhookWithSecretMock("existing-secret"))) {
                executable.activate(context());
                verify(mocked.constructed().get(0), never()).updateWebhook(anyString(), anyString(), anyString());
            }

            assertThat(executable.triggerWebhook(payload("Authorization", "Bearer existing-secret"))
                    .connectorData()).containsEntry("runId", "run123");
        }

        @Test
        void addsTheSecretToAnExistingWebhookThatHasNone() throws Exception {
            // Webhooks created by connector versions without source authentication have no
            // headers template, so the secret has to be added to them.
            ApifyInboundExecutable executable = new ApifyInboundExecutable();
            String addedSecret = activateAndCaptureAddedSecret(executable, context());

            assertThat(addedSecret).matches("[A-Za-z0-9_-]{43}");
            assertThat(executable.triggerWebhook(payload("Authorization", "Bearer " + addedSecret))
                    .connectorData()).containsEntry("runId", "run123");
        }

        @Test
        void replicasAddTheSameSecretToAnExistingWebhookThatHasNone() throws Exception {
            // Replicas that activate at the same moment all PUT a secret, and Apify keeps the last
            // one. They must agree on it, or the replicas whose PUT lost reject every delivery.
            String first = activateAndCaptureAddedSecret(new ApifyInboundExecutable(), context());
            String second = activateAndCaptureAddedSecret(new ApifyInboundExecutable(), context());

            assertThat(second).isEqualTo(first);
        }

        @Test
        void addedSecretDiffersPerWebhookAndToken() throws Exception {
            String base = activateAndCaptureAddedSecret(new ApifyInboundExecutable(), context());
            String otherActor = activateAndCaptureAddedSecret(new ApifyInboundExecutable(),
                    createMockContext("test-token", ACTOR, "other-actor-id", "test-context-123"));
            String otherToken = activateAndCaptureAddedSecret(new ApifyInboundExecutable(),
                    createMockContext("other-token", ACTOR, "my-actor-id", "test-context-123"));

            assertThat(otherActor).isNotEqualTo(base);
            assertThat(otherToken).isNotEqualTo(base);
        }
    }

    private static String activateAndCaptureAddedSecret(
            ApifyInboundExecutable executable, InboundConnectorContext context) throws Exception {
        try (MockedConstruction<ApifyClient> mocked = Mockito.mockConstruction(ApifyClient.class,
                defaultActorClientMock())) {
            executable.activate(context);
            ArgumentCaptor<String> update = ArgumentCaptor.forClass(String.class);
            verify(mocked.constructed().get(0)).updateWebhook(anyString(), eq("webhook-123"), update.capture());
            return bearerSecret(update.getValue());
        }
    }

    @Nested
    class Verification {

        @Test
        void acceptsTheHeaderNameInAnyCase() throws Exception {
            ApifyInboundExecutable executable = activated();

            assertThat(executable.triggerWebhook(payload("authorization", "Bearer " + TEST_WEBHOOK_SECRET))
                    .connectorData()).containsEntry("runId", "run123");
        }

        @Test
        void rejectsAMissingHeader() throws Exception {
            assertUnauthorized(activated(), createMockPayload(EVENT, Map.of("Content-Type", "application/json"), Map.of()));
        }

        @Test
        void rejectsAWrongSecret() throws Exception {
            assertUnauthorized(activated(), payload("Authorization", "Bearer wrong-secret"));
        }

        @Test
        void rejectsTheSecretWithoutTheBearerScheme() throws Exception {
            assertUnauthorized(activated(), payload("Authorization", TEST_WEBHOOK_SECRET));
        }

        @Test
        void rejectsEverythingBeforeActivation() throws Exception {
            assertUnauthorized(new ApifyInboundExecutable(), payload("Authorization", "Bearer " + TEST_WEBHOOK_SECRET));
        }

        @Test
        void rejectsBeforeReadingTheBody() throws Exception {
            WebhookProcessingPayload payload = mock(WebhookProcessingPayload.class);
            when(payload.headers()).thenReturn(Map.of("Authorization", "Bearer wrong-secret"));

            assertUnauthorized(activated(), payload);
            verify(payload, never()).rawBody();
        }
    }

    private static void assertUnauthorized(ApifyInboundExecutable executable, WebhookProcessingPayload payload) {
        // A thrown security exception makes the runtime answer 401 without correlating;
        // a returned WebhookResult would still be correlated.
        assertThatThrownBy(() -> executable.triggerWebhook(payload))
                .isInstanceOfSatisfying(WebhookSecurityException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(401));
    }

    private static ApifyInboundExecutable activated() throws Exception {
        ApifyInboundExecutable executable = new ApifyInboundExecutable();
        activateWithTestSecret(executable);
        return executable;
    }

    private static String activateAndCaptureCreatedSecret() throws Exception {
        try (MockedConstruction<ApifyClient> mocked = Mockito.mockConstruction(ApifyClient.class,
                defaultActorClientMock())) {
            new ApifyInboundExecutable().activate(context());
            ArgumentCaptor<String> created = ArgumentCaptor.forClass(String.class);
            verify(mocked.constructed().get(0)).createWebhook(eq("test-token"), created.capture());
            return bearerSecret(created.getValue());
        }
    }

    private static String bearerSecret(String webhookJson) throws Exception {
        JsonNode webhook = OBJECT_MAPPER.readTree(webhookJson);
        JsonNode headers = OBJECT_MAPPER.readTree(webhook.path("headersTemplate").asText());
        String authorization = headers.path("Authorization").asText();
        assertThat(authorization).startsWith("Bearer ");
        return authorization.substring("Bearer ".length());
    }

    private static InboundConnectorContext context() {
        return createMockContext("test-token", ACTOR, "my-actor-id", "test-context-123");
    }

    private static WebhookProcessingPayload payload(String headerName, String headerValue) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put(headerName, headerValue);
        return createMockPayload(EVENT, headers, Map.of());
    }
}
