package io.camunda.connector.apify.common;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ApifyClientWebhookTest {

  private record RecordedRequest(
      String method, String path, String authorization, String platform, String contentType, String body) {}

  private static final String UPDATE_BODY = "{\"headersTemplate\":\"{\\\"Authorization\\\":\\\"Bearer s\\\"}\"}";

  private HttpServer server;
  private final AtomicReference<RecordedRequest> lastRequest = new AtomicReference<>();

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      var headers = exchange.getRequestHeaders();
      lastRequest.set(new RecordedRequest(
          exchange.getRequestMethod(),
          exchange.getRequestURI().getPath(),
          headers.getFirst("Authorization"),
          headers.getFirst("x-apify-integration-platform"),
          headers.getFirst("Content-Type"),
          new String(exchange.getRequestBody().readAllBytes(), UTF_8)));
      byte[] bytes = "{\"data\":{\"id\":\"wh-1\"}}".getBytes(UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  @Test
  void updateWebhookPutsOnlyTheGivenFields() throws IOException {
    String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";

    try (var client = new ApifyClient(baseUrl, baseUrl)) {
      var result = client.updateWebhook("test-token", "wh-1", UPDATE_BODY);
      assertThat(result.getStatusCode()).isEqualTo(200);
    }

    var request = lastRequest.get();
    assertThat(request.method()).isEqualTo("PUT");
    assertThat(request.path()).isEqualTo("/v2/webhooks/wh-1");
    assertThat(request.authorization()).isEqualTo("Bearer test-token");
    assertThat(request.platform()).isEqualTo("camunda");
    assertThat(request.contentType()).startsWith("application/json");
    assertThat(request.body()).isEqualTo(UPDATE_BODY);
  }
}
