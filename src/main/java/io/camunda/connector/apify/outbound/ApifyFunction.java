package io.camunda.connector.apify.outbound;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.connector.api.annotation.OutboundConnector;
import io.camunda.connector.apify.common.ApifyApiException;
import io.camunda.connector.apify.common.ApifyClient;
import io.camunda.connector.apify.common.RunOptions;
import io.camunda.connector.apify.common.URLValidator;
import io.camunda.connector.apify.common.dto.Authentication;
import io.camunda.connector.apify.outbound.dto.ApifyRequestInput;
import io.camunda.connector.apify.outbound.dto.GetDatasetItemsInput;
import io.camunda.connector.apify.outbound.dto.GetDatasetItemsResponse;
import io.camunda.connector.apify.outbound.dto.RunActorResponse;
import io.camunda.connector.apify.outbound.dto.RunTaskResponse;
import io.camunda.connector.apify.outbound.dto.ScrapeSingleUrlResponse;
import io.camunda.connector.apify.outbound.dto.GetKeyValueStoreRecordInput;
import io.camunda.connector.apify.outbound.dto.GetKeyValueStoreRecordResponse;
import io.camunda.connector.apify.outbound.dto.WebFetchInput;
import io.camunda.connector.apify.outbound.dto.WebFetchResponse;
import io.camunda.connector.api.error.ConnectorInputException;
import io.camunda.connector.api.outbound.OutboundConnectorContext;
import io.camunda.connector.api.outbound.OutboundConnectorFunction;
import io.camunda.connector.generator.java.annotation.ElementTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collections;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@OutboundConnector(
    name = "APIFY",
    inputVariables = {
        "authentication",
        "operation",
        "apifyRequestInput",
        "apifyRequestInput.runActorInput",
        "apifyRequestInput.runTaskInput",
        "apifyRequestInput.getDatasetItemsInput",
        "apifyRequestInput.scrapeSingleUrlInput",
        "apifyRequestInput.getKeyValueStoreRecordInput",
        "apifyRequestInput.webFetchInput"
    },
    type = "io.camunda:apify-outbound:1")
@ElementTemplate(
    id = "io.camunda.connector.outbound.Apify.v1",
    name = "Apify Connector",
    version = 1,
    description = "Access Apify tools for web scraping, data extraction, and automation.",
    icon = "icon.svg",
    documentationRef = "https://docs.apify.com/integrations/camunda",
    inputDataClass = ApifyRequest.class)
public class ApifyFunction implements OutboundConnectorFunction {

  private static final Logger LOGGER = LoggerFactory.getLogger(ApifyFunction.class);
  private static final ObjectMapper objectMapper = new ObjectMapper();
  private static final Set<String> TERMINAL_STATUSES = Set.of("SUCCEEDED", "FAILED", "ABORTED", "TIMED-OUT");
  private static final String WEB_CONTENT_SCRAPER_ACTOR_ID = "aYG0l9s7dbB7j3gbS";
  private static final List<String> WEB_FETCH_FORMATS = List.of("markdown", "html", "text", "links", "raw");

  // Run IDs being waited for, by element instance key. See startOrJoinRunAndWait.
  private static final ConcurrentHashMap<Long, CompletableFuture<String>> RUNS_IN_FLIGHT = new ConcurrentHashMap<>();

  private final Supplier<ApifyClient> clientFactory;

  public ApifyFunction() {
    this(ApifyClient::new);
  }

  ApifyFunction(Supplier<ApifyClient> clientFactory) {
    this.clientFactory = clientFactory;
  }

  @Override
  public Object execute(OutboundConnectorContext context) {
    final var connectorRequest = context.bindVariables(ApifyRequest.class);
    return executeConnector(connectorRequest, context.getJobContext().getElementInstanceKey());
  }

  private ApifyResult executeConnector(final ApifyRequest connectorRequest, long elementInstanceKey) {
    String operationType = connectorRequest.operation().type();

    Authentication authentication = connectorRequest.authentication();
    ApifyRequestInput apifyRequestInput = connectorRequest.apifyRequestInput();

    LOGGER.info("Operation Type {}", operationType);
    LOGGER.info("Apify Request Input {}", apifyRequestInput);

    
    // Handle different operation types
    switch (operationType) {
      case "runActor":
        return handleRunActor(authentication, apifyRequestInput, elementInstanceKey);
      case "runTask":
        return handleRunTask(authentication, apifyRequestInput, elementInstanceKey);
      case "getDatasetItems":
        return handleGetDatasetItems(authentication, apifyRequestInput);
      case "scrapeSingleUrl":
        return handleScrapeSingleUrl(authentication, apifyRequestInput, elementInstanceKey);
      case "getKeyValueStoreRecord":
        return handleGetKeyValueStoreRecord(authentication, apifyRequestInput);
      case "webFetch":
        return handleWebFetch(authentication, apifyRequestInput);
      default:
        throw new ConnectorInputException("Unsupported operation type: " + operationType);
    }
  }

  private ApifyResult handleRunActor(
      Authentication authentication, ApifyRequestInput apifyRequestInput, long elementInstanceKey) {
    if (apifyRequestInput == null || apifyRequestInput.runActorInput() == null) {
      throw new ConnectorInputException("Error: runActorInput is null");
    }
    validateAuthentication(authentication);

    var input = apifyRequestInput.runActorInput();

    // Transform actorId to the format "username~actor-name" if it is not already in that format
    final String actorId = input.actorId().replace("/", "~");

    try (ApifyClient apifyClient = clientFactory.get()) {
      // Get actor details to validate and get build info
      ApifyClient.ResponseResult actorResponseResult = apifyClient.getActor(actorId, authentication.token());
      String actorResponse = actorResponseResult.getResponseBody();
      if (actorResponse == null || actorResponse.trim().isEmpty()) {
        throw new RuntimeException("Error: Actor not found - " + actorId);
      }

      // Get build information (either specified build or default)
      String buildResponse;
      if (input.buildTag() != null && !input.buildTag().trim().isEmpty()) {
        // Get build by tag from actor's taggedBuilds
        String buildId = extractBuildIdFromTag(actorResponse, input.buildTag());
        if (buildId == null) {
          throw new RuntimeException("Error: Build tag '" + input.buildTag() + "' not found for actor " + actorId);
        }
        buildResponse = apifyClient.getBuild(buildId, authentication.token()).getResponseBody();
      } else {
        // Get default build
        buildResponse = apifyClient.getDefaultBuild(actorId, authentication.token()).getResponseBody();
      }

      if (buildResponse == null || buildResponse.trim().isEmpty()) {
        throw new RuntimeException("Error: Build not found for actor " + actorId);
      }

      // Extract default input values from build definition
      Map<String, Object> defaultInput = extractDefaultInputFromBuild(buildResponse);
      
      // Parse user input JSON (convert JsonNode to Map)
      Map<String, Object> userInput = new HashMap<>();
      if (input.inputJson() != null && !input.inputJson().isNull()) {
        JsonNode inputJsonNode = input.inputJson();
        // If it's a string node, parse it first
        if (inputJsonNode.isTextual()) {
          try {
            inputJsonNode = objectMapper.readTree(inputJsonNode.asText());
          } catch (Exception e) {
            LOGGER.warn("Failed to parse inputJson as JSON string: {}", e.getMessage());
          }
        }
        userInput = convertJsonNodeToMap(inputJsonNode);
      }
      
      // Merge default input with user input (user input takes precedence)
      Map<String, Object> mergedInput = new HashMap<>(defaultInput);
        mergedInput.putAll(userInput);
      
      // Convert merged input back to JSON
      String mergedInputJson = mapToJson(mergedInput);
      
      // Run the actor with merged input and parameters
      var runOptions = new RunOptions(
        input.timeout(),
        input.memory(),
        input.buildTag(),
        null // Don't wait for finish initially
      );
      RunStarter startRun = () -> apifyClient.runActor(
        authentication.token(),
        actorId,
        mergedInputJson,
        runOptions
      ).getResponseBody();

      String response = Boolean.TRUE.equals(input.waitForFinish())
          ? startOrJoinRunAndWait(elementInstanceKey, apifyClient, authentication.token(), startRun)
          : startRun.start();

      return new RunActorResponse(response);
    } catch (ApifyApiException e) {
      throw raiseApiFailure(e, "runActor", "Actor", input.actorId());
    } catch (Exception e) {
      LOGGER.error("Failed to run actor: {}", e.getMessage(), e);
      throw new RuntimeException("Error: Failed to run actor - " + e.getMessage(), e);
    }
  }

  private ApifyResult handleRunTask(
      Authentication authentication, ApifyRequestInput apifyRequestInput, long elementInstanceKey) {
    LOGGER.info("Handling runTask operation");
    if (apifyRequestInput == null || apifyRequestInput.runTaskInput() == null) {
      throw new ConnectorInputException("Error: runTaskInput is null");
    }
    validateAuthentication(authentication);

    var input = apifyRequestInput.runTaskInput();

    // Transform taskId to the format "username~task-name" if it is not already in that format
    final String taskId = input.taskId().replace("/", "~");

    try (ApifyClient apifyClient = clientFactory.get()) {
      // Check if task exists
      String taskResponse = apifyClient.getTask(taskId, authentication.token()).getResponseBody();
      if (taskResponse == null || taskResponse.trim().isEmpty()) {
        throw new RuntimeException("Error: Task not found - " + taskId);
      }

      // Use input JSON if provided, otherwise use task's default input
      String inputJson = null;
      if (input.inputJson() != null && !input.inputJson().isNull()) {
        JsonNode inputJsonNode = input.inputJson();
        // If it's a string node, use it directly; otherwise serialize the node
        if (inputJsonNode.isTextual()) {
          inputJson = inputJsonNode.asText();
        } else {
          inputJson = objectMapper.writeValueAsString(inputJsonNode);
        }
      }
      
      // Run the task with parameters
      var runOptions = new RunOptions(
        input.timeout(),
        input.memory(),
        input.buildTag(),
        null // Don't wait for finish initially
      );
      final String taskInputJson = inputJson;
      RunStarter startRun = () -> apifyClient.runTask(
        authentication.token(),
        taskId,
        taskInputJson,
        runOptions
      ).getResponseBody();

      String response = Boolean.TRUE.equals(input.waitForFinish())
          ? startOrJoinRunAndWait(elementInstanceKey, apifyClient, authentication.token(), startRun)
          : startRun.start();

      return new RunTaskResponse(response);
    } catch (ApifyApiException e) {
      throw raiseApiFailure(e, "runTask", "Task", input.taskId());
    } catch (Exception e) {
      LOGGER.error("Failed to run task: {}", e.getMessage(), e);
      throw new RuntimeException("Error: Failed to run task - " + e.getMessage(), e);
    }
  }

  /**
   * Log the {@link ApifyApiException} at an appropriate level and convert it into
   * the right runtime/connector exception for the Zeebe job worker.
   *
   * <ul>
   *   <li>4xx (except 429) are user-input problems: logged at {@code WARN} (no stack
   *       trace) and surfaced as {@link ConnectorInputException} so Camunda treats
   *       them as input incidents and does not retry.</li>
   *   <li>5xx, 429, and transport failures (statusCode 0) are operator-actionable:
   *       logged at {@code ERROR} with stack trace and rethrown as a plain
   *       {@link RuntimeException} so the job can be retried.</li>
   * </ul>
   *
   * @param operationLabel short label for logs (e.g. {@code "getDatasetItems"}).
   * @param resourceLabel  user-facing label for messages (e.g. {@code "Actor"},
   *                       {@code "Task"}, {@code "Dataset"}). Only {@code "Actor"}
   *                       and {@code "Task"} trigger the "Custom Input JSON" hint.
   * @param resourceId     the resource identifier (actor id, task id, dataset id, etc.),
   *                       or {@code null} if not applicable.
   */
  private static RuntimeException raiseApiFailure(
      ApifyApiException e, String operationLabel, String resourceLabel, String resourceId) {
    String userMessage = formatApiFailureMessage(e, resourceLabel, resourceId);
    int status = e.getStatusCode();
    boolean isClientInputError = status >= 400 && status < 500 && status != 429;
    if (isClientInputError) {
      LOGGER.warn("Apify {} rejected: {}", operationLabel, e.getMessage());
      return new ConnectorInputException(userMessage, e);
    }
    LOGGER.error("Apify {} failed: {}", operationLabel, e.getMessage(), e);
    return new RuntimeException(userMessage, e);
  }

  /**
   * Build a user-facing message for a failed Apify API call. For Apify's
   * {@code invalid-input} errors on {@code Actor}/{@code Task} resources, appends
   * a hint pointing the user at the "Custom Input JSON" field and (for Actors with
   * a public slug) the input-schema page. For other resource types, returns the
   * exception's clean message unchanged.
   */
  static String formatApiFailureMessage(ApifyApiException e, String resourceLabel, String resourceId) {
    boolean isRunnable = "Actor".equals(resourceLabel) || "Task".equals(resourceLabel);
    if (e.isInvalidInput() && isRunnable) {
      StringBuilder sb = new StringBuilder();
      sb.append(resourceLabel)
          .append(" \"")
          .append(resourceId)
          .append("\" rejected the input: ")
          .append(e.getApifyErrorMessage() == null ? "invalid input" : e.getApifyErrorMessage())
          .append(". Provide the required values in the \"Custom Input JSON\" field.");
      if ("Actor".equals(resourceLabel) && resourceId != null
              && (resourceId.contains("~") || resourceId.contains("/"))) {
        sb.append(" See the Actor's input schema at https://apify.com/")
            .append(resourceId.replace("~", "/"))
            .append("/input-schema");
      }
      return sb.toString();
    }
    return e.getMessage();
  }


  private ApifyResult handleGetDatasetItems(Authentication authentication, ApifyRequestInput apifyRequestInput) {
    GetDatasetItemsInput datasetInput = apifyRequestInput.getDatasetItemsInput();
    
    if (datasetInput == null) {
      throw new ConnectorInputException("Error: getDatasetItemsInput is null");
    }
    
    validateAuthentication(authentication);
    
    try (ApifyClient apifyClient = clientFactory.get()) {
      
      String datasetItems = apifyClient.getDatasetItems(
        datasetInput.datasetId(),
        authentication.token(),
        datasetInput.offset(),
        datasetInput.limit()
      ).getResponseBody();
      
      return new GetDatasetItemsResponse(datasetItems);
      
    } catch (ApifyApiException e) {
      throw raiseApiFailure(e, "getDatasetItems", "Dataset", datasetInput.datasetId());
    } catch (Exception e) {
      LOGGER.error("Failed to get dataset items: {}", e.getMessage(), e);
      throw new RuntimeException("Error: Failed to get dataset items - " + e.getMessage(), e);
    }
  }

  private ApifyResult handleScrapeSingleUrl(
      Authentication authentication, ApifyRequestInput apifyRequestInput, long elementInstanceKey) {
    if (apifyRequestInput == null || apifyRequestInput.scrapeSingleUrlInput() == null) {
      throw new ConnectorInputException("Error: scrapeSingleUrlInput is null");
    }
    validateAuthentication(authentication);
    LOGGER.warn("The Scrape single URL operation is deprecated and will be removed in a future release. Use Web Fetch instead.");

    var input = apifyRequestInput.scrapeSingleUrlInput();
    URLValidator.validateUrl(input.url());

    try (ApifyClient apifyClient = clientFactory.get()) {
      // Build input for web content scraper actor
      Map<String, Object> actorInput = new HashMap<>();
      Map<String, Object> startUrlObj = new HashMap<>();
      startUrlObj.put("url", input.url());
      actorInput.put("startUrls", Collections.singletonList(startUrlObj));
      actorInput.put("crawlerType", input.crawlerType());
      actorInput.put("maxCrawlDepth", 0);
      actorInput.put("maxCrawlPages", 1);
      actorInput.put("maxResults", 1);
      actorInput.put("proxyConfiguration", Collections.singletonMap("useApifyProxy", true));
      actorInput.put("removeCookieWarnings", true);
      actorInput.put("saveHtml", true);
      actorInput.put("saveMarkdown", true);
      String mergedInputJson = mapToJson(actorInput);

      // Start WCC Actor
      var runOptions = new RunOptions(
        null,
        null,
        null,
        null
      );
      String finalRunResponse = startOrJoinRunAndWait(
        elementInstanceKey,
        apifyClient,
        authentication.token(),
        () -> apifyClient.runActor(
          authentication.token(),
          WEB_CONTENT_SCRAPER_ACTOR_ID,
          mergedInputJson,
          runOptions
        ).getResponseBody());
      JsonNode runNode = objectMapper.readTree(finalRunResponse);
      JsonNode dataNode = runNode.path("data");
      JsonNode defaultDatasetIdNode = dataNode.isMissingNode() ? null : dataNode.path("defaultDatasetId");
      if (defaultDatasetIdNode == null || defaultDatasetIdNode.isMissingNode() || !defaultDatasetIdNode.isTextual()) {
        throw new RuntimeException("Error: No dataset ID returned from actor run");
      }
      String datasetId = defaultDatasetIdNode.asText();
      
      // Fetch first item from dataset
      String datasetItemsJson = apifyClient.getDatasetItems(datasetId, authentication.token(), 0, 1).getResponseBody();
      JsonNode itemsNode = objectMapper.readTree(datasetItemsJson);
      if (!itemsNode.isArray() || itemsNode.isEmpty()) {
        throw new RuntimeException("Error: No items found in dataset for URL: " + input.url());
      }
      
      // Remove text field to reduce usage of tokens if AI Agent is used in the process
      ObjectNode itemNode = (ObjectNode) itemsNode.get(0);
      itemNode.remove("text");
      
      return new ScrapeSingleUrlResponse(itemNode.toString());
    } catch (ApifyApiException e) {
      throw raiseApiFailure(e, "scrapeSingleUrl", "URL", input.url());
    } catch (Exception e) {
      LOGGER.error("Failed to scrape single URL: {}", e.getMessage(), e);
      throw new RuntimeException("Error: Failed to scrape single URL - " + e.getMessage(), e);
    }
  }

  private ApifyResult handleWebFetch(Authentication authentication, ApifyRequestInput apifyRequestInput) {
    if (apifyRequestInput == null || apifyRequestInput.webFetchInput() == null) {
      throw new ConnectorInputException("Error: webFetchInput is null");
    }
    validateAuthentication(authentication);

    var input = apifyRequestInput.webFetchInput();
    JsonNode requestBody = buildWebFetchRequestBody(input);

    String responseBody;
    try (ApifyClient apifyClient = clientFactory.get()) {
      responseBody = apifyClient.webFetch(authentication.token(), requestBody.toString()).getResponseBody();
    } catch (ApifyApiException e) {
      throw raiseApiFailure(e, "webFetch", "URL", input.url());
    } catch (Exception e) {
      LOGGER.error("Failed to fetch URL with Web Fetch: {}", e.getMessage(), e);
      throw new RuntimeException("Error: Failed to fetch URL with Web Fetch - " + e.getMessage(), e);
    }
    return parseWebFetchResponse(responseBody);
  }

  /**
   * Parses a successful Web Fetch answer. A body that isn't a JSON object fails as a
   * {@link ConnectorInputException}, which Camunda doesn't retry: a retry would fetch and bill the page again.
   */
  static WebFetchResponse parseWebFetchResponse(String responseBody) {
    JsonNode envelope = null;
    try {
      envelope = objectMapper.readTree(responseBody == null ? "" : responseBody);
    } catch (JsonProcessingException e) {
      LOGGER.warn("Web Fetch returned a body that is not JSON: {}", e.getOriginalMessage());
    }
    if (envelope == null || !envelope.isObject()) {
      throw new ConnectorInputException("Web Fetch returned a response that is not a JSON object.");
    }
    return new WebFetchResponse(envelope);
  }

  /**
   * Builds the Web Fetch request body: the trimmed URL, the normalized formats (omitted when blank,
   * so Web Fetch picks one from the content type) and the custom headers as text values.
   */
  static JsonNode buildWebFetchRequestBody(WebFetchInput input) {
    String url = input.url() == null ? null : input.url().trim();
    try {
      URLValidator.validateUrl(url);
    } catch (IllegalArgumentException e) {
      throw new ConnectorInputException("Invalid URL: " + e.getMessage(), e);
    }

    ObjectNode body = objectMapper.createObjectNode();
    body.put("url", url);

    if (input.formats() != null && !input.formats().isBlank()) {
      Set<String> formats = new LinkedHashSet<>();
      for (String format : input.formats().split(",")) {
        String normalized = format.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
          continue;
        }
        if (!WEB_FETCH_FORMATS.contains(normalized)) {
          throw new ConnectorInputException(
              "Unsupported format '" + normalized + "'. Use one or more of: " + String.join(", ", WEB_FETCH_FORMATS));
        }
        formats.add(normalized);
      }
      if (!formats.isEmpty()) {
        ArrayNode formatsNode = body.putArray("formats");
        formats.forEach(formatsNode::add);
      }
    }

    ObjectNode headers = parseWebFetchHeaders(input.headers());
    if (headers != null && !headers.isEmpty()) {
      body.set("headers", headers);
    }
    return body;
  }

  // Web Fetch only accepts text header values and fails the whole fetch on anything else.
  private static ObjectNode parseWebFetchHeaders(JsonNode headers) {
    if (headers == null || headers.isNull()) {
      return null;
    }
    JsonNode parsed = headers;
    if (headers.isTextual()) {
      if (headers.asText().isBlank()) {
        return null;
      }
      try {
        parsed = objectMapper.readTree(headers.asText());
      } catch (IOException e) {
        parsed = null;
      }
    }
    if (parsed == null || !parsed.isObject()) {
      throw new ConnectorInputException(
          "Custom headers must be a JSON object, for example {\"Accept-Language\": \"fr-FR\"}.");
    }

    ObjectNode result = objectMapper.createObjectNode();
    parsed.properties().forEach(entry -> {
      JsonNode value = entry.getValue();
      if (!value.isValueNode() || value.isNull()) {
        throw new ConnectorInputException(
            "Custom header '" + entry.getKey() + "' must be text, a number or true/false.");
      }
      result.put(entry.getKey(), value.asText());
    });
    return result;
  }

  @FunctionalInterface
  private interface RunStarter {
    String start() throws IOException;
  }

  /**
   * Starts a run and waits for it, unless a run for the same element instance is already being
   * waited for in this runtime. Then it waits for that run instead of starting another one.
   *
   * <p>Zeebe re-activates a job that outlives its job timeout (the same element instance key)
   * while the first execution is still polling, so without this every timeout would start, and
   * bill, another run. The entry stays until a poll sees the run in a terminal status, so a Zeebe
   * retry after a failed status poll also joins the run instead of starting another. Only a
   * failure to start the run removes it early, so that retry starts a fresh run. An entry whose
   * poll failed and that no retry ever reaches (retries exhausted, instance cancelled) stays until
   * the runtime restarts. The registry is per JVM: runtime replicas don't share it.
   *
   * <p>The overlap depends on the connectors runtime running job handlers concurrently, which it
   * does by default: 8.9+ bundles give each job its own virtual thread
   * ({@code OutboundConnectorsAutoConfiguration}), and the 8.8 bundle sets
   * {@code camunda.client.execution-threads=10}. The plain Camunda client default of one thread
   * would never overlap a job with its own re-activation.
   */
  private String startOrJoinRunAndWait(
      long elementInstanceKey, ApifyClient apifyClient, String authToken, RunStarter startRun)
      throws IOException {
    CompletableFuture<String> ownRun = new CompletableFuture<>();
    CompletableFuture<String> runInFlight = RUNS_IN_FLIGHT.putIfAbsent(elementInstanceKey, ownRun);
    if (runInFlight != null) {
      String runId = awaitRunId(runInFlight);
      LOGGER.info("Run {} is already in progress for element instance {}, waiting for it instead of starting a new run",
          runId, elementInstanceKey);
      return pollUntilFinished(elementInstanceKey, runInFlight, apifyClient, runId, authToken);
    }

    String runId;
    try {
      runId = extractRunId(startRun.start());
      if (runId == null) {
        throw new IOException("Could not extract run ID from response");
      }
    } catch (Throwable e) {
      // A waiting re-activation fails the same way, and the Zeebe retry starts a fresh run.
      ownRun.completeExceptionally(e);
      RUNS_IN_FLIGHT.remove(elementInstanceKey, ownRun);
      throw e;
    }
    ownRun.complete(runId);
    return pollUntilFinished(elementInstanceKey, ownRun, apifyClient, runId, authToken);
  }

  /** Polls to a terminal status, then forgets the run. A failed poll keeps it for the retry. */
  private String pollUntilFinished(long elementInstanceKey, CompletableFuture<String> run,
      ApifyClient apifyClient, String runId, String authToken) throws IOException {
    String finalStatus = pollRunStatus(apifyClient, runId, authToken);
    RUNS_IN_FLIGHT.remove(elementInstanceKey, run);
    return finalStatus;
  }

  private static String awaitRunId(CompletableFuture<String> runInFlight) throws IOException {
    try {
      return runInFlight.join();
    } catch (CompletionException e) {
      if (e.getCause() instanceof IOException ioException) {
        throw ioException;
      }
      throw e;
    }
  }

  private String pollRunStatus(ApifyClient apifyClient, String runId, String authToken) throws IOException {
    while (true) {
      // Wait for finish automatically waits for 1 second or until the run is terminal
        String statusResponse = apifyClient.getRunStatus(runId, authToken, 1).getResponseBody();
        
        // Check if run is in terminal state (simplified check)
        if (isRunFinished(statusResponse)) {
          return statusResponse;
        }
    }
  }

  private String extractRunId(String response) {
    try {
      if (response == null || response.trim().isEmpty()) {
        return null;
      }
      
      JsonNode rootNode = objectMapper.readTree(response);
      
      // Look for the run ID in the data object: {"data": {"id": "runId", ...}}
      JsonNode dataNode = rootNode.get("data");
      if (dataNode != null && dataNode.has("id")) {
        return dataNode.get("id").asText();
      }
      
      // Fallback: look for any "id" field at root level
      if (rootNode.has("id")) {
        return rootNode.get("id").asText();
      }
      
      return null;
    } catch (Exception e) {
      LOGGER.warn("Failed to parse JSON response for run ID extraction: {}", e.getMessage());
      return null;
    }
  }

  private boolean isRunFinished(String statusResponse) {
    try {
      if (statusResponse == null || statusResponse.trim().isEmpty()) {
        return false;
      }
      
      JsonNode rootNode = objectMapper.readTree(statusResponse);
      JsonNode dataNode = rootNode.get("data");
      
      if (dataNode != null && dataNode.has("status")) {
        String status = dataNode.get("status").asText();
        return TERMINAL_STATUSES.contains(status);
      }
      
      return false;
    } catch (Exception e) {
      LOGGER.warn("Failed to parse JSON response for status check: {}", e.getMessage());
      return false;
    }
  }

  private String extractBuildIdFromTag(String actorResponse, String buildTag) {
    try {
      JsonNode rootNode = objectMapper.readTree(actorResponse);
      // Check if taggedBuilds is nested under "data" property
      JsonNode dataNode = rootNode.path("data");
      JsonNode taggedBuildsNode = dataNode.isMissingNode() 
          ? rootNode.path("taggedBuilds") 
          : dataNode.path("taggedBuilds");
      
      if (taggedBuildsNode.isObject()) {
        JsonNode buildTagNode = taggedBuildsNode.path(buildTag);
        if (buildTagNode.isObject() && buildTagNode.has("buildId")) {
          return buildTagNode.get("buildId").asText();
        }
      }
      
      return null;
    } catch (Exception e) {
      LOGGER.warn("Failed to parse JSON response for build ID extraction: {}", e.getMessage());
      return null;
    }
  }

  private Map<String, Object> extractDefaultInputFromBuild(String buildResponse) {
    Map<String, Object> defaultInput = new HashMap<>();
    
    try {
      JsonNode rootNode = objectMapper.readTree(buildResponse);
      JsonNode actorDefinitionNode = rootNode.path("actorDefinition");
      
      if (actorDefinitionNode.isObject()) {
        JsonNode inputNode = actorDefinitionNode.path("input");
        if (inputNode.isObject()) {
          JsonNode propertiesNode = inputNode.path("properties");
          
          if (propertiesNode.isObject()) {
            // Iterate through each property
            propertiesNode.properties().forEach(entry -> {
              String propertyName = entry.getKey();
              JsonNode propertyNode = entry.getValue();
              
              if (propertyNode.isObject() && propertyNode.has("prefill")) {
                JsonNode prefillNode = propertyNode.get("prefill");
                Object prefillValue = convertJsonNodeToObject(prefillNode);
                defaultInput.put(propertyName, prefillValue);
              }
            });
          }
        }
      }
    } catch (Exception e) {
      LOGGER.warn("Failed to parse JSON response for default input extraction: {}", e.getMessage());
    }
    
    return defaultInput;
  }
  
  private Object convertJsonNodeToObject(JsonNode node) {
    if (node.isTextual()) {
      return node.asText();
    } else if (node.isBoolean()) {
      return node.asBoolean();
    } else if (node.isInt()) {
      return node.asInt();
    } else if (node.isLong()) {
      return node.asLong();
    } else if (node.isDouble()) {
      return node.asDouble();
    } else if (node.isArray()) {
      return objectMapper.convertValue(node, Object.class);
    } else if (node.isObject()) {
      Map<String, Object> map = new HashMap<>();
      node.properties().forEach(entry -> {
        map.put(entry.getKey(), convertJsonNodeToObject(entry.getValue()));
      });
      return map;
    } else if (node.isNull()) {
      return null;
    } else {
      return node.asText();
    }
  }

  private Map<String, Object> convertJsonNodeToMap(JsonNode node) {
    if (node == null || node.isNull()) {
      return new HashMap<>();
    }
    if (!node.isObject()) {
      return new HashMap<>();
    }
    Map<String, Object> map = new HashMap<>();
    node.properties().forEach(entry -> {
      map.put(entry.getKey(), convertJsonNodeToObject(entry.getValue()));
    });
    return map;
  }

  private String mapToJson(Map<String, Object> map) {
    try {
      return objectMapper.writeValueAsString(map);
    } catch (Exception e) {
      LOGGER.warn("Failed to convert map to JSON: {}, map: {}", e.getMessage(), map);
      return "{}";
    }
  }

  private void validateAuthentication(Authentication authentication) {
    if (authentication == null || authentication.token() == null || authentication.token().isEmpty()) {
      throw new ConnectorInputException("Error: Authentication token is required");
    }
  }

  private GetKeyValueStoreRecordResponse handleGetKeyValueStoreRecord(Authentication authentication, ApifyRequestInput apifyRequestInput) {
    GetKeyValueStoreRecordInput recordInput = apifyRequestInput.getKeyValueStoreRecordInput();
    
    if (recordInput == null) {
      throw new ConnectorInputException("Error: getKeyValueStoreRecordInput is null");
    }
    
    validateAuthentication(authentication);
    
    try (ApifyClient apifyClient = clientFactory.get()) {
      
      ApifyClient.ResponseResult result = apifyClient.getKeyValueStoreRecord(
        recordInput.storeId(),
        recordInput.recordKey(),
        authentication.token()
      );
      
      return parseKeyValueStoreResponse(result);
      
    } catch (ApifyApiException e) {
      throw raiseApiFailure(e, "getKeyValueStoreRecord", "Key-value store record",
          recordInput.storeId() + "/" + recordInput.recordKey());
    } catch (Exception e) {
      LOGGER.error("Failed to get key-value store record: {}", e.getMessage(), e);
      throw new RuntimeException("Error: Failed to get key-value store record - " + e.getMessage(), e);
    }
  }

  private GetKeyValueStoreRecordResponse parseKeyValueStoreResponse(ApifyClient.ResponseResult responseResult) {
    GetKeyValueStoreRecordResponse result = new GetKeyValueStoreRecordResponse();
    
    // Use the content type from the HTTP response header
    String contentTypeFromHeader = responseResult.getContentType();
    result.setContentType(contentTypeFromHeader != null ? contentTypeFromHeader : "application/octet-stream");
    
    byte[] bodyBytes = responseResult.getResponseBodyInBytes();
    if (bodyBytes == null || bodyBytes.length == 0) {
      return result;
    }
    
    // Decision logic: Determine if content is JSON, text, or binary (e.g., image)
    // Strategy: Check for binary magic bytes first, then try JSON, then check if valid UTF-8 text
    
    // Use the content type from HTTP header to determine how to parse the response
    String contentType = contentTypeFromHeader != null ? contentTypeFromHeader.toLowerCase() : "application/octet-stream";
    
    // If content type indicates JSON, try to parse as JSON
    if (contentType.contains("application/json") || contentType.contains("text/json")) {
      try {
        String jsonString = responseResult.getResponseBody();
        JsonNode jsonNode = objectMapper.readTree(jsonString);
        result.setJsonValue(jsonNode);
        return result;
      } catch (Exception e) {
        // If JSON parsing fails, fall through to text/binary handling
        LOGGER.warn("Failed to parse as JSON despite content-type: {}", e.getMessage());
      }
    }
    
    // If content type indicates text, treat as text
    if (contentType.startsWith("text/")) {
      try {
        String textValue = responseResult.getResponseBody();
        result.setTextValue(textValue);
        return result;
      } catch (Exception e) {
        // If text conversion fails, fall through to binary
        LOGGER.warn("Failed to convert to text: {}", e.getMessage());
      }
    }
    
    // For binary content types or if parsing failed, return as binary
    result.setBase64Value(Base64.getEncoder().encodeToString(bodyBytes));
    return result;
  }
}
