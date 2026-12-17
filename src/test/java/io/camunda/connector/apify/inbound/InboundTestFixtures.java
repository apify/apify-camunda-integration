package io.camunda.connector.apify.inbound;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.connector.api.inbound.InboundConnectorContext;
import io.camunda.connector.api.inbound.webhook.WebhookProcessingPayload;
import io.camunda.connector.apify.common.ApifyClient;
import io.camunda.connector.apify.common.dto.Authentication;
import io.camunda.connector.apify.inbound.dto.ResourceType;
import org.mockito.MockedConstruction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Shared test fixtures and utilities for inbound connector tests.
 */
public final class InboundTestFixtures {

    /**
     * Shared ObjectMapper instance for all tests.
     */
    public static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * Valid webhook creation response from Apify API.
     */
    public static final String VALID_WEBHOOK_RESPONSE = """
            {"data":{"id":"webhook-123"}}
            """;

    /**
     * Webhook secret that {@link #webhookWithSecretMock(String)} reports as already registered in Apify.
     */
    public static final String TEST_WEBHOOK_SECRET = "test-webhook-secret";

    /**
     * Headers of a webhook delivery that carries {@link #TEST_WEBHOOK_SECRET}.
     */
    public static final Map<String, String> AUTHORIZED_HEADERS = Map.of(
            "Content-Type", "application/json",
            "Authorization", "Bearer " + TEST_WEBHOOK_SECRET);

    /**
     * Private constructor to prevent instantiation.
     */
    private InboundTestFixtures() {
    }

    /**
     * Creates a mock InboundConnectorContext with the specified properties.
     *
     * @param token          The Apify API token.
     * @param resourceType   The resource type (ACTOR or TASK).
     * @param resourceId     The resource ID.
     * @param inboundContext The inbound context path.
     * @return A mocked InboundConnectorContext.
     */
    public static InboundConnectorContext createMockContext(
            String token, ResourceType resourceType, String resourceId, String inboundContext) {
        return createMockContext(token, resourceType, resourceId, inboundContext, DEFAULT_TEST_WEBHOOK_URL);
    }

    /**
     * Test default for the {@code connectorWebhookUrl} template property. Used by
     * tests that don't care about URL composition specifics; they only need a
     * non-blank value so the {@code @NotEmpty} constraint and the activation
     * path are satisfied.
     */
    public static final String DEFAULT_TEST_WEBHOOK_URL = "http://example.com";

    /**
     * Variant of {@link #createMockContext(String, ResourceType, String, String)}
     * that lets callers explicitly set the {@code connectorWebhookUrl} property,
     * useful for tests that exercise URL composition.
     */
    public static InboundConnectorContext createMockContext(
            String token, ResourceType resourceType, String resourceId, String inboundContext,
            String connectorWebhookUrl) {
        InboundConnectorContext context = mock(InboundConnectorContext.class);
        ApifyInboundProperties properties = new ApifyInboundProperties(
                new Authentication(token), resourceType, resourceId, connectorWebhookUrl);
        when(context.bindProperties(ApifyInboundProperties.class)).thenReturn(properties);
        when(context.getProperties()).thenReturn(Map.of(
                "inbound", Map.of("context", inboundContext)));
        return context;
    }

    /**
     * Creates a mock WebhookProcessingPayload with the specified body.
     *
     * @param body The webhook body as a string.
     * @return A mocked WebhookProcessingPayload.
     */
    public static WebhookProcessingPayload createMockPayload(String body) {
        WebhookProcessingPayload payload = mock(WebhookProcessingPayload.class);
        when(payload.rawBody()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(payload.headers()).thenReturn(AUTHORIZED_HEADERS);
        when(payload.params()).thenReturn(Map.of());
        return payload;
    }

    /**
     * Activates the executable against an Apify webhook whose headers template already holds
     * {@link #TEST_WEBHOOK_SECRET}, so payloads from {@link #createMockPayload(String)} pass
     * the source check.
     */
    public static void activateWithTestSecret(ApifyInboundExecutable executable) throws Exception {
        InboundConnectorContext context = createMockContext("test-token", ResourceType.ACTOR, "my-actor-id",
                "test-context-123");
        try (MockedConstruction<ApifyClient> ignored = mockConstruction(ApifyClient.class,
                webhookWithSecretMock(TEST_WEBHOOK_SECRET))) {
            executable.activate(context);
        }
    }

    /**
     * Mock initializer for ApifyClient whose created (or deduplicated) webhook already has a
     * headers template with the given bearer secret.
     *
     * @param secret The secret in the webhook's {@code Authorization} header template.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> webhookWithSecretMock(String secret) {
        return (mock, ctx) -> {
            ApifyClient.ResponseResult createResult = mock(ApifyClient.ResponseResult.class);
            String headersTemplate = OBJECT_MAPPER.writeValueAsString(Map.of("Authorization", "Bearer " + secret));
            when(createResult.getResponseBody()).thenReturn(OBJECT_MAPPER.writeValueAsString(
                    Map.of("data", Map.of("id", "webhook-123", "headersTemplate", headersTemplate))));
            when(mock.createWebhook(anyString(), anyString())).thenReturn(createResult);
        };
    }

    /**
     * Creates a mock WebhookProcessingPayload with custom headers and params.
     *
     * @param body    The webhook body as a string.
     * @param headers The HTTP headers.
     * @param params  The query parameters.
     * @return A mocked WebhookProcessingPayload.
     */
    public static WebhookProcessingPayload createMockPayload(
            String body, Map<String, String> headers, Map<String, String> params) {
        WebhookProcessingPayload payload = mock(WebhookProcessingPayload.class);
        when(payload.rawBody()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        when(payload.headers()).thenReturn(headers);
        when(payload.params()).thenReturn(params);
        return payload;
    }

    /**
     * Default mock initializer for ApifyClient that sets up successful webhook operations.
     *
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> defaultActorClientMock() {
        return (mock, ctx) -> {
            ApifyClient.ResponseResult createResult = mock(ApifyClient.ResponseResult.class);
            when(createResult.getResponseBody()).thenReturn(VALID_WEBHOOK_RESPONSE);
            when(mock.createWebhook(anyString(), anyString())).thenReturn(createResult);
        };
    }

    /**
     * Mock initializer for ApifyClient that returns an existing webhook with a custom ID.
     *
     * @param webhookId The webhook ID to return.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> webhookCreationMockWithId(String webhookId) {
        return (mock, ctx) -> {
            ApifyClient.ResponseResult createResult = mock(ApifyClient.ResponseResult.class);
            when(createResult.getResponseBody()).thenReturn(
                    String.format("{\"data\":{\"id\":\"%s\"}}", webhookId));
            when(mock.createWebhook(anyString(), anyString())).thenReturn(createResult);
        };
    }

    /**
     * Mock initializer for ApifyClient that fails webhook creation.
     *
     * @param errorMessage The error message to throw.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> createWebhookFailsMock(String errorMessage) {
        return (mock, ctx) -> {
            when(mock.createWebhook(anyString(), anyString()))
                    .thenThrow(new IOException(errorMessage));
        };
    }

    /**
     * Mock initializer for ApifyClient with full lifecycle support (create and
     * delete).
     *
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> fullLifecycleActorMock() {
        return (mock, ctx) -> {
            ApifyClient.ResponseResult responseResult = mock(ApifyClient.ResponseResult.class);
            when(responseResult.getResponseBody()).thenReturn(VALID_WEBHOOK_RESPONSE);
            when(mock.createWebhook(anyString(), anyString())).thenReturn(responseResult);
            when(mock.deleteWebhook(anyString(), anyString())).thenReturn(responseResult);
        };
    }

    /**
     * Mock initializer for ApifyClient where delete fails.
     *
     * @param errorMessage The error message for delete failure.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> deleteWebhookFailsMock(String errorMessage) {
        return (mock, ctx) -> {
            ApifyClient.ResponseResult responseResult = mock(ApifyClient.ResponseResult.class);
            when(responseResult.getResponseBody()).thenReturn(VALID_WEBHOOK_RESPONSE);
            when(mock.createWebhook(anyString(), anyString())).thenReturn(responseResult);
            when(mock.deleteWebhook(anyString(), anyString()))
                    .thenThrow(new IOException(errorMessage));
        };
    }

    /**
     * Mock initializer for ApifyClient that resolves an Actor slug to a real ID
     * and sets up successful webhook creation.
     *
     * @param resolvedActorId The resolved Actor ID to return from getActor.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> actorSlugResolutionMock(String resolvedActorId) {
        return (mock, ctx) -> {
            // Mock getActor to return the resolved ID
            ApifyClient.ResponseResult actorResult = mock(ApifyClient.ResponseResult.class);
            when(actorResult.getStatusCode()).thenReturn(200);
            when(actorResult.getResponseBody()).thenReturn(
                    String.format("{\"data\":{\"id\":\"%s\"}}", resolvedActorId));
            when(mock.getActor(anyString(), anyString())).thenReturn(actorResult);

            // Mock webhook creation
            ApifyClient.ResponseResult createResult = mock(ApifyClient.ResponseResult.class);
            when(createResult.getResponseBody()).thenReturn(VALID_WEBHOOK_RESPONSE);
            when(mock.createWebhook(anyString(), anyString())).thenReturn(createResult);
        };
    }

    /**
     * Mock initializer for ApifyClient that resolves a Task slug to a real ID
     * and sets up successful webhook creation.
     *
     * @param resolvedTaskId The resolved Task ID to return from getTask.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> taskSlugResolutionMock(String resolvedTaskId) {
        return (mock, ctx) -> {
            // Mock getTask to return the resolved ID
            ApifyClient.ResponseResult taskResult = mock(ApifyClient.ResponseResult.class);
            when(taskResult.getStatusCode()).thenReturn(200);
            when(taskResult.getResponseBody()).thenReturn(
                    String.format("{\"data\":{\"id\":\"%s\"}}", resolvedTaskId));
            when(mock.getTask(anyString(), anyString())).thenReturn(taskResult);

            // Mock webhook creation
            ApifyClient.ResponseResult createResult = mock(ApifyClient.ResponseResult.class);
            when(createResult.getResponseBody()).thenReturn(VALID_WEBHOOK_RESPONSE);
            when(mock.createWebhook(anyString(), anyString())).thenReturn(createResult);
        };
    }

    /**
     * Mock initializer for ApifyClient where Actor resolution fails.
     *
     * @param errorMessage The error message to throw.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> actorResolutionFailsMock(String errorMessage) {
        return (mock, ctx) -> {
            when(mock.getActor(anyString(), anyString()))
                    .thenThrow(new IOException(errorMessage));
        };
    }

    /**
     * Mock initializer for ApifyClient where Task resolution fails.
     *
     * @param errorMessage The error message to throw.
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> taskResolutionFailsMock(String errorMessage) {
        return (mock, ctx) -> {
            when(mock.getTask(anyString(), anyString()))
                    .thenThrow(new IOException(errorMessage));
        };
    }

    /**
     * Mock initializer for ApifyClient where the API response is missing the data.id field.
     *
     * @param responseBody The JSON response body to return (missing data.id).
     * @return A MockInitializer for ApifyClient.
     */
    public static MockedConstruction.MockInitializer<ApifyClient> actorResolutionMissingIdMock(String responseBody) {
        return (mock, ctx) -> {
            ApifyClient.ResponseResult actorResult = mock(ApifyClient.ResponseResult.class);
            when(actorResult.getStatusCode()).thenReturn(200);
            when(actorResult.getResponseBody()).thenReturn(responseBody);
            when(mock.getActor(anyString(), anyString())).thenReturn(actorResult);
        };
    }
}
