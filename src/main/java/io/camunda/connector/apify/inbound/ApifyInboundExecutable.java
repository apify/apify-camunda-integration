package io.camunda.connector.apify.inbound;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.connector.api.annotation.InboundConnector;
import io.camunda.connector.api.inbound.Health;
import io.camunda.connector.api.inbound.InboundConnectorContext;
import io.camunda.connector.api.inbound.webhook.MappedHttpRequest;
import io.camunda.connector.api.inbound.webhook.WebhookConnectorException;
import io.camunda.connector.api.inbound.webhook.WebhookConnectorException.WebhookSecurityException;
import io.camunda.connector.api.inbound.webhook.WebhookConnectorExecutable;
import io.camunda.connector.api.inbound.webhook.WebhookHttpResponse;
import io.camunda.connector.api.inbound.webhook.WebhookProcessingPayload;
import io.camunda.connector.api.inbound.webhook.WebhookResult;
import io.camunda.connector.api.inbound.webhook.WebhookResultContext;
import io.camunda.connector.apify.common.ApifyClient;
import io.camunda.connector.apify.common.URLValidator;
import io.camunda.connector.apify.inbound.dto.ApifyWebhookResponse;
import io.camunda.connector.apify.inbound.dto.ApifyPayloadTemplate;
import io.camunda.connector.apify.inbound.dto.ResourceType;
import io.camunda.connector.generator.java.annotation.ElementTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Apify Inbound Connector implementation that listens for Apify webhook events.
 */
@InboundConnector(name = "Apify Inbound Connector", type = "io.camunda:apify-inbound:1")
@ElementTemplate(id = "io.camunda.connector.inbound.Apify.v1", name = "Apify Connector", version = 1, description = "Creates an Apify webhook for completed Actor or Task runs, receives event updates, and automatically deletes the webhook on closure.", icon = "icon.svg", documentationRef = "https://docs.apify.com/integrations/camunda", inputDataClass = ApifyInboundProperties.class)
public class ApifyInboundExecutable implements WebhookConnectorExecutable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ApifyInboundExecutable.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    /**
     * Users can't subscribe to all event types at once, so we use all of them.
     */
    private static final List<String> EVENT_TYPES = List.of(
            "ACTOR.RUN.SUCCEEDED",
            "ACTOR.RUN.FAILED",
            "ACTOR.RUN.TIMED_OUT",
            "ACTOR.RUN.ABORTED");
    private static final String PAYLOAD_TEMPLATE = ApifyPayloadTemplate.getContent();
    private static final String AUTHORIZATION_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String PARSE_FAILURE_MESSAGE = "Failed to parse Apify webhook body as ApifyInboundEvent.";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private InboundConnectorContext context;
    private ApifyInboundProperties properties;
    private String callbackUrl;
    private String webhookId;
    /**
     * Secret that Apify sends as {@code Authorization: Bearer <secret>} with every delivery, through
     * the webhook's headers template. Apify webhooks carry no signature, so this is how requests
     * from anyone else who learns the inbound URL are rejected.
     */
    private volatile String webhookSecret;
    private ApifyClient apifyClient;

    /**
     * Activates the inbound connector by creating a webhook subscription in Apify.
     * 
     * @param context The inbound connector context.
     * @throws Exception If webhook creation fails.
     */
    @Override
    public void activate(InboundConnectorContext context) throws Exception {
        LOGGER.debug("Activating Apify inbound connector.");
        this.context = context;

        try {
            this.properties = context.bindProperties(ApifyInboundProperties.class);
            this.callbackUrl = getCallbackUrl();

            // Validate callback URL format
            URLValidator.validateUrl(callbackUrl);

            this.apifyClient = new ApifyClient();

            // Resolve slug-based resource IDs (e.g., "username~actor-name") to actual IDs
            final var resolvedResourceId = resolveResourceId(properties.getNormalizedResourceId());

            // Create webhook in Apify
            createApifyWebhook(resolvedResourceId, generateWebhookSecret());
            LOGGER.info("Successfully created Apify webhook with webhook ID: {}.", webhookId);
            context.reportHealth(Health.up());
        } catch (Exception e) {
            LOGGER.error("Failed to activate Apify inbound connector: {}.", e.getMessage(), e);
            context.reportHealth(Health.down(e));
            closeApifyClient();
            throw e;
        }
    }

    /**
     * Closes the ApifyClient, logging any errors but not throwing them.
     */
    private void closeApifyClient() {
        if (apifyClient != null) {
            try {
                apifyClient.close();
            } catch (IOException e) {
                LOGGER.warn("Failed to close ApifyClient during cleanup: {}.", e.getMessage());
            } finally {
                apifyClient = null;
            }
        }
    }

    /**
     * Deactivates the inbound connector and deletes the webhook from Apify.
     * 
     * @throws Exception If webhook deletion fails.
     */
    @Override
    public void deactivate() throws Exception {
        if (webhookId != null && apifyClient != null && properties != null) {
            final var currentWebhookId = webhookId;
            webhookId = null;
            webhookSecret = null;
            LOGGER.info("Deactivating Apify webhook with webhook ID: {}.", currentWebhookId);
            try {
                apifyClient.deleteWebhook(properties.authentication().token(), currentWebhookId);
                LOGGER.info("Successfully deleted Apify webhook with webhook ID: {}.", currentWebhookId);
            } catch (IOException e) {
                LOGGER.error("Failed to delete Apify webhook with webhook ID: {}: {}.", currentWebhookId, e.getMessage(), e);
                if (context != null) {
                    context.reportHealth(Health.down(e));
                }
            }
        }

        closeApifyClient();
    }

    /**
     * Processes incoming webhook requests from Apify.
     * 
     * @param payload The webhook payload containing headers and body.
     * <p>Every {@link WebhookResult} returned here is correlated by the runtime, so a request that
     * must not reach the process is rejected by throwing a {@link WebhookConnectorException}, which
     * the runtime turns into the HTTP status without correlating.
     *
     * @return WebhookResult indicating how to handle the webhook.
     * @throws WebhookConnectorException If the request is rejected (401, 400) or cannot be processed (500).
     */
    @Override
    public WebhookResult triggerWebhook(WebhookProcessingPayload payload) throws Exception {
        LOGGER.debug("Received Apify webhook payload.");

        verifyWebhookSecret(payload.headers());

        byte[] rawBody = payload.rawBody();

        if (rawBody == null || rawBody.length == 0) {
            LOGGER.warn("Received Apify webhook with empty body.");
            throw new WebhookConnectorException(400, "Received Apify webhook with empty body.");
        }

        JsonNode jsonNode;
        ApifyInboundEvent event;
        try {
            jsonNode = OBJECT_MAPPER.readTree(new String(rawBody, StandardCharsets.UTF_8));
            event = OBJECT_MAPPER.treeToValue(jsonNode, ApifyInboundEvent.class);
        } catch (JsonProcessingException e) {
            LOGGER.warn("Failed to parse Apify webhook body as ApifyInboundEvent.", e);
            throw new WebhookConnectorException(400, PARSE_FAILURE_MESSAGE);
        }

        if (event == null) {
            LOGGER.warn("Failed to parse Apify webhook body as ApifyInboundEvent.");
            throw new WebhookConnectorException(400, PARSE_FAILURE_MESSAGE);
        }

        try {
            // Build the result map to pass to the process
            ApifyWebhookResponse connectorData = buildConnectorData(event);

            // Reuse the parsed JSON for MappedHttpRequest
            Object parsedBody = OBJECT_MAPPER.treeToValue(jsonNode, Object.class);
            MappedHttpRequest mappedRequest = new MappedHttpRequest(
                    parsedBody,
                    withoutAuthorization(payload.headers()),
                    payload.params());

            // Return successful result with correlation data
            return createSuccessResult(mappedRequest, connectorData);

        } catch (Exception e) {
            LOGGER.error("Failed to process Apify webhook as ApifyInboundEvent: {}.", e.getMessage(), e);
            throw new WebhookConnectorException(500,
                    "Failed to process Apify webhook as ApifyInboundEvent: " + e.getMessage() + ".");
        }
    }

    /**
     * Returns the public connector runtime URL from the element template property.
     *
     * <p>The Camunda Connector SDK does not expose this, so we require users to
     * configure it explicitly for a unified experience across SaaS and Self-Managed.
     *
     * @return The connector base URL with trailing slash removed.
     * @throws IllegalArgumentException if the property is missing or blank.
     */
    private String getBaseUrl() {
        String fromProperty = properties != null ? properties.connectorWebhookUrl() : null;
        if (fromProperty == null || fromProperty.isBlank()) {
            throw new IllegalArgumentException(
                    "Camunda webhook URL is not configured. Set the 'Camunda webhook URL' field "
                            + "in the element template. See https://docs.apify.com/integrations/camunda for details.");
        }
        return stripTrailingSlash(fromProperty.trim());
    }

    private static String stripTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /**
     * Gets the callback URL from context properties.
     * Camunda does not provide a default programmatic api to retrieve full
     * redirect url
     * Connector runtime must know its own listening address
     * Camunda exposes just the path component via bpmn properties
     * 
     * @return The webhook callback URL, or null if not available
     * @throws IllegalArgumentException if the callback URL is not available
     */
    private String getCallbackUrl() {
        LOGGER.debug("Getting Apify webhook callback URL from Camunda runtime context.");

        // Get the inbound context from properties
        Object inboundObj = context.getProperties().get("inbound");
        Map<String, Object> inboundContext = inboundObj != null ? OBJECT_MAPPER.convertValue(
                inboundObj,
                new TypeReference<Map<String, Object>>() {
                }) : null;
        if (inboundContext == null) {
            throw new IllegalStateException("Inbound context configuration is missing from BPMN properties");
        }

        String contextValue = (String) inboundContext.get("context");
        if (contextValue == null) {
            throw new IllegalStateException("Inbound context path is not configured in BPMN element");
        }

        String baseUrl = getBaseUrl();

        if (contextValue.startsWith("/")) {
            contextValue = contextValue.substring(1);
        }

        return baseUrl + "/inbound/" + contextValue;
    }

    /**
     * Creates a webhook subscription in Apify for the configured resource and sets
     * {@link #webhookSecret}.
     *
     * <p>When the idempotency key matches an existing webhook (a runtime restart, or another runtime
     * replica), Apify returns that webhook unchanged, so its registered secret is adopted instead of
     * {@code newSecret}. A webhook without one (created by an older connector version) gets a
     * secret from {@link #deriveWebhookSecret(String, String)} added.
     *
     * @param resolvedResourceId The resolved Apify resource ID.
     * @param newSecret          The secret to create a new webhook with.
     * @throws IOException If the webhook creation fails.
     */
    private void createApifyWebhook(String resolvedResourceId, String newSecret) throws IOException {
        LOGGER.debug("Creating Apify webhook with callback URL: {}.", callbackUrl);

        String webhookJson = buildWebhookPayload(resolvedResourceId, newSecret);

        // Create the webhook
        ApifyClient.ResponseResult result = apifyClient.createWebhook(properties.authentication().token(), webhookJson);
        String responseBody = result.getResponseBody();
        JsonNode responseNode = OBJECT_MAPPER.readTree(responseBody);
        JsonNode dataNode = responseNode.path("data");

        // If there is no data node, use the response
        if (dataNode.isMissingNode()) {
            dataNode = responseNode;
        }

        // Extract webhook ID from response
        if (dataNode.has("id")) {
            webhookId = dataNode.get("id").asText();
        } else {
            throw new IOException("Failed to extract webhook ID from response: " + responseBody);
        }

        String registeredSecret = extractBearerSecret(dataNode.path("headersTemplate").asText(null));
        if (registeredSecret != null) {
            webhookSecret = registeredSecret;
            return;
        }

        LOGGER.info("Apify webhook {} has no webhook secret yet, adding one.", webhookId);
        ObjectNode update = OBJECT_MAPPER.createObjectNode();
        String addedSecret = deriveWebhookSecret(properties.authentication().token(),
                generateIdempotencyKey(callbackUrl, resolvedResourceId));
        update.put("headersTemplate", buildHeadersTemplate(addedSecret));
        apifyClient.updateWebhook(properties.authentication().token(), webhookId, OBJECT_MAPPER.writeValueAsString(update));
        webhookSecret = addedSecret;
    }

    /**
     * Rejects a delivery that doesn't carry {@link #webhookSecret}. Throwing (rather than returning an
     * error result) makes the runtime answer 401 without correlating the request.
     */
    private void verifyWebhookSecret(Map<String, String> headers) {
        final var expected = webhookSecret;
        final var presented = findHeader(headers, AUTHORIZATION_HEADER);
        if (expected == null || presented == null || !MessageDigest.isEqual(
                (BEARER_PREFIX + expected).getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8))) {
            LOGGER.warn("Rejected an Apify webhook request without a valid webhook secret.");
            throw new WebhookSecurityException(401, WebhookSecurityException.Reason.INVALID_CREDENTIALS,
                    "Missing or invalid Apify webhook secret.");
        }
    }

    private static String findHeader(Map<String, String> headers, String name) {
        if (headers == null) {
            return null;
        }
        return headers.entrySet().stream()
                .filter(entry -> name.equalsIgnoreCase(entry.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }

    /**
     * Drops the webhook secret from the headers passed to the process, so it doesn't end up in
     * process variables.
     */
    private static Map<String, String> withoutAuthorization(Map<String, String> headers) {
        if (headers == null) {
            return null;
        }
        Map<String, String> filtered = new LinkedHashMap<>(headers);
        filtered.keySet().removeIf(AUTHORIZATION_HEADER::equalsIgnoreCase);
        return filtered;
    }

    /**
     * Secret for an existing webhook that has none. Runtime replicas activating at the same moment
     * each PUT a secret and Apify keeps the last one, so they must all derive the same value from
     * what they share. Computing it needs the Apify token, which can read the webhook anyway.
     */
    private static String deriveWebhookSecret(String token, String idempotencyKey) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] secret = mac.doFinal(("webhook-secret:" + idempotencyKey).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 not available", e);
        }
    }

    private static String generateWebhookSecret() {
        byte[] secret = new byte[32];
        SECURE_RANDOM.nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    private static String buildHeadersTemplate(String secret) throws JsonProcessingException {
        return OBJECT_MAPPER.writeValueAsString(Map.of(AUTHORIZATION_HEADER, BEARER_PREFIX + secret));
    }

    /**
     * Reads the secret from a webhook's headers template, or returns null when it has none.
     */
    private static String extractBearerSecret(String headersTemplate) {
        if (headersTemplate == null || headersTemplate.isBlank()) {
            return null;
        }
        try {
            String authorization = OBJECT_MAPPER.readTree(headersTemplate).path(AUTHORIZATION_HEADER).asText("");
            if (authorization.startsWith(BEARER_PREFIX) && authorization.length() > BEARER_PREFIX.length()) {
                return authorization.substring(BEARER_PREFIX.length());
            }
        } catch (JsonProcessingException e) {
            LOGGER.warn("Apify webhook headers template is not valid JSON, replacing it.");
        }
        return null;
    }

    /**
     * Resolves a resource identifier to its actual Apify resource ID.
     * If the identifier contains a tilde (~), it is a slug (e.g., "username~actor-name")
     * and needs to be resolved via the Apify API. Otherwise, it is already an ID.
     *
     * @param normalizedResourceId The normalized resource ID (with ~ instead of /)
     * @return The actual Apify resource ID
     * @throws IOException              if the API call fails or the response cannot be parsed
     * @throws IllegalArgumentException if the resource ID is null or empty
     */
    private String resolveResourceId(String normalizedResourceId) throws IOException {
        if (normalizedResourceId == null || normalizedResourceId.isBlank()) {
            throw new IllegalArgumentException("Resource ID must not be null or empty.");
        }

        if (!normalizedResourceId.contains("~")) {
            LOGGER.debug("Resource ID '{}' does not contain '~', using as-is.", normalizedResourceId);
            return normalizedResourceId;
        }

        LOGGER.debug("Resource ID '{}' contains '~', resolving via Apify API.", normalizedResourceId);
        final var authToken = properties.authentication().token();
        final var result = switch (properties.resourceType()) {
            case ACTOR -> apifyClient.getActor(normalizedResourceId, authToken);
            case TASK -> apifyClient.getTask(normalizedResourceId, authToken);
        };

        // Check the status code of the API response
        final int statusCode = result.getStatusCode();
        if (statusCode < 200 || statusCode >= 300) {
            throw new IOException(String.format(
                    "Failed to resolve resource ID '%s': Apify API returned HTTP %d.",
                    normalizedResourceId, statusCode));
        }

        final var responseBody = result.getResponseBody();
        final var responseNode = OBJECT_MAPPER.readTree(responseBody);
        final var idNode = responseNode.path("data").path("id");

        if (idNode.isMissingNode() || idNode.isNull()) {
            final var truncatedBody = responseBody.length() > 500
                    ? responseBody.substring(0, 500) + "..." : responseBody;
            throw new IOException("Failed to resolve resource ID from API response: " + truncatedBody);
        }

        final var resolvedId = idNode.asText();
        LOGGER.info("Resolved resource '{}' to ID '{}'.", normalizedResourceId, resolvedId);
        return resolvedId;
    }

    /**
     * Builds the JSON payload for creating an Apify webhook.
     * 
     * @param resolvedResourceId The resolved Apify resource ID.
     * @param secret             The webhook secret to send in the headers template.
     * @return The JSON payload for creating an Apify webhook.
     * @throws JsonProcessingException If the JSON payload cannot be created.
     */
    private String buildWebhookPayload(String resolvedResourceId, String secret) throws JsonProcessingException {
        LOGGER.debug("Building Apify webhook payload with callback URL: {}.", callbackUrl);
        ObjectNode webhookNode = OBJECT_MAPPER.createObjectNode();

        // Add all event types to the webhook
        ArrayNode eventTypesArray = webhookNode.putArray("eventTypes");
        for (String eventType : EVENT_TYPES) {
            eventTypesArray.add(eventType);
        }

        // Set the condition based on resource type
        ObjectNode conditionNode = OBJECT_MAPPER.createObjectNode();
        conditionNode.put(properties.resourceType().getConditionKey(), resolvedResourceId);
        webhookNode.set("condition", conditionNode);
        webhookNode.put("requestUrl", callbackUrl);
        webhookNode.put("payloadTemplate", PAYLOAD_TEMPLATE);
        webhookNode.put("shouldInterpolateStrings", true);
        webhookNode.put("headersTemplate", buildHeadersTemplate(secret));
        webhookNode.put("idempotencyKey", generateIdempotencyKey(callbackUrl, resolvedResourceId));

        return OBJECT_MAPPER.writeValueAsString(webhookNode);
    }

    /**
     * Generates a SHA-256 hash to use as the idempotency key for webhook creation.
     * <p>
     * Package-private for unit testing.
     *
     * @param callbackUrl The webhook callback URL.
     * @param resourceId  The resolved Apify resource ID.
     * @return A hex-encoded SHA-256 hash string.
     */
    static String generateIdempotencyKey(String callbackUrl, String resourceId) {
        try {
            final var digest = MessageDigest.getInstance("SHA-256");
            final var input = (callbackUrl + ":" + resourceId).getBytes(StandardCharsets.UTF_8);
            final var hash = digest.digest(input);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    /**
     * Builds the connector data map from the Apify event.
     * 
     * @param event The Apify event to build the connector data from.
     * @return The connector data map.
     */
    private ApifyWebhookResponse buildConnectorData(ApifyInboundEvent event) {
        LOGGER.debug("Building connector data map from Apify event.");
        return ApifyWebhookResponse.fromEvent(event);
    }

    /**
     * Creates a successful WebhookResult.
     * 
     * @param request       The MappedHttpRequest object.
     * @param connectorData The connector data map.
     * @return The WebhookResult object.
     */
    private WebhookResult createSuccessResult(MappedHttpRequest request, ApifyWebhookResponse connectorData) {
        LOGGER.debug("Creating successful WebhookResult.");
        return new SuccessWebhookResult(request,
                OBJECT_MAPPER.convertValue(connectorData, new TypeReference<Map<String, Object>>() {
                }));
    }

    /**
     * Record-based implementation of WebhookResult for successful webhook
     * processing.
     * Returns HTTP 200 with a success status.
     * 
     * @param request       The MappedHttpRequest object.
     * @param connectorData The connector data map.
     * @return The WebhookResult object.
     */
    private record SuccessWebhookResult(
            MappedHttpRequest request,
            Map<String, Object> connectorData) implements WebhookResult {

        @Override
        public Function<WebhookResultContext, WebhookHttpResponse> response() {
            return ctx -> new WebhookHttpResponse(
                    Map.of("status", "ok"),
                    Map.of("Content-Type", "application/json"),
                    200);
        }
    }
}
