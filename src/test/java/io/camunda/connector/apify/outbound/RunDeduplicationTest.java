package io.camunda.connector.apify.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.connector.api.outbound.JobContext;
import io.camunda.connector.api.outbound.OutboundConnectorContext;
import io.camunda.connector.apify.common.ApifyClient;
import io.camunda.connector.apify.common.dto.Authentication;
import io.camunda.connector.apify.outbound.dto.ApifyRequestInput;
import io.camunda.connector.apify.outbound.dto.Operation;
import io.camunda.connector.apify.outbound.dto.RunActorInput;
import io.camunda.connector.apify.outbound.dto.RunTaskInput;
import io.camunda.connector.apify.outbound.dto.ScrapeSingleUrlInput;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Zeebe re-activates a job that outlives its timeout, for the same element instance, while the
 * first execution is still polling. The re-activation must poll the run already in flight instead
 * of starting (and billing) another one.
 */
class RunDeduplicationTest {

  private static final String RUN_ID = "run-1";
  private static final String RUNNING =
      "{\"data\":{\"id\":\"" + RUN_ID + "\",\"status\":\"RUNNING\"}}";
  private static final String SUCCEEDED =
      "{\"data\":{\"id\":\"" + RUN_ID + "\",\"status\":\"SUCCEEDED\",\"defaultDatasetId\":\"ds-1\"}}";
  private static final long TIMEOUT_SECONDS = 10;

  private final ExecutorService executor = Executors.newFixedThreadPool(2);
  private final AtomicInteger runsStarted = new AtomicInteger();
  private ApifyClient client;

  @BeforeEach
  void stubClient() throws Exception {
    client = mock(ApifyClient.class);
    when(client.getActor(anyString(), anyString())).thenReturn(result("{\"data\":{\"id\":\"actor\"}}"));
    when(client.getDefaultBuild(anyString(), anyString())).thenReturn(result("{\"data\":{}}"));
    when(client.getTask(anyString(), anyString())).thenReturn(result("{\"data\":{\"id\":\"task\"}}"));
    when(client.getDatasetItems(eq("ds-1"), anyString(), any(), any()))
        .thenReturn(result("[{\"url\":\"https://example.com\",\"text\":\"t\"}]"));
    when(client.runActor(anyString(), anyString(), any(), any())).thenAnswer(inv -> {
      runsStarted.incrementAndGet();
      return result(RUNNING);
    });
    when(client.runTask(anyString(), anyString(), any(), any())).thenAnswer(inv -> {
      runsStarted.incrementAndGet();
      return result(RUNNING);
    });
  }

  @AfterEach
  void shutdown() {
    executor.shutdownNow();
  }

  @Test
  void reactivatedRunActorJobJoinsTheRunInFlight() throws Exception {
    assertReactivationStartsOneRun(runActorRequest(true), 101L);
  }

  @Test
  void reactivatedRunTaskJobJoinsTheRunInFlight() throws Exception {
    assertReactivationStartsOneRun(runTaskRequest(), 102L);
  }

  @Test
  void reactivatedScrapeSingleUrlJobJoinsTheRunInFlight() throws Exception {
    assertReactivationStartsOneRun(scrapeSingleUrlRequest(), 103L);
  }

  @Test
  void retryAfterTheRunFinishedStartsANewRun() throws Exception {
    when(client.getRunStatus(eq(RUN_ID), anyString(), any())).thenReturn(result(SUCCEEDED));
    ApifyFunction function = new ApifyFunction(() -> client);
    OutboundConnectorContext context = context(runActorRequest(true), 104L);

    function.execute(context);
    function.execute(context);

    assertThat(runsStarted).hasValue(2);
  }

  @Test
  void retryAfterStatusPollFailureJoinsTheRunAlreadyStarted() throws Exception {
    when(client.getRunStatus(eq(RUN_ID), anyString(), any()))
        .thenThrow(new IOException("status failed"))
        .thenReturn(result(SUCCEEDED));
    ApifyFunction function = new ApifyFunction(() -> client);
    OutboundConnectorContext context = context(runActorRequest(true), 106L);

    assertThatThrownBy(() -> function.execute(context)).isInstanceOf(RuntimeException.class);
    function.execute(context);

    assertThat(runsStarted).hasValue(1);
  }

  @Test
  void joinedRunIsForgottenOnceItFinishes() throws Exception {
    when(client.getRunStatus(eq(RUN_ID), anyString(), any()))
        .thenThrow(new IOException("status failed"))
        .thenReturn(result(SUCCEEDED));
    ApifyFunction function = new ApifyFunction(() -> client);
    OutboundConnectorContext context = context(runActorRequest(true), 107L);

    assertThatThrownBy(() -> function.execute(context)).isInstanceOf(RuntimeException.class);
    function.execute(context);
    function.execute(context);

    assertThat(runsStarted).hasValue(2);
  }

  @Test
  void retryAfterAFailedStartStartsANewRun() throws Exception {
    // doAnswer, because when(client.runActor(...)) would call the stub from stubClient and count it.
    doAnswer(inv -> {
      if (runsStarted.incrementAndGet() == 1) {
        throw new IOException("start failed");
      }
      return result(RUNNING);
    }).when(client).runActor(anyString(), anyString(), any(), any());
    when(client.getRunStatus(eq(RUN_ID), anyString(), any())).thenReturn(result(SUCCEEDED));
    ApifyFunction function = new ApifyFunction(() -> client);
    OutboundConnectorContext context = context(runActorRequest(true), 108L);

    assertThatThrownBy(() -> function.execute(context)).isInstanceOf(RuntimeException.class);
    function.execute(context);

    assertThat(runsStarted).as("start attempts").hasValue(2);
  }

  @Test
  void runWithoutWaitingIsNotShared() throws Exception {
    ApifyFunction function = new ApifyFunction(() -> client);
    OutboundConnectorContext context = context(runActorRequest(false), 105L);

    function.execute(context);
    function.execute(context);

    assertThat(runsStarted).hasValue(2);
  }

  private void assertReactivationStartsOneRun(ApifyRequest request, long elementInstanceKey)
      throws Exception {
    CountDownLatch bothPolling = new CountDownLatch(2);
    CountDownLatch runFinished = new CountDownLatch(1);
    when(client.getRunStatus(eq(RUN_ID), anyString(), any())).thenAnswer(inv -> {
      bothPolling.countDown();
      runFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
      return result(SUCCEEDED);
    });
    ApifyFunction function = new ApifyFunction(() -> client);
    OutboundConnectorContext context = context(request, elementInstanceKey);

    Future<Object> first = executor.submit(() -> function.execute(context));
    Future<Object> reactivated = executor.submit(() -> function.execute(context));
    boolean bothReachedPolling = bothPolling.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    runFinished.countDown();
    first.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    reactivated.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

    assertThat(bothReachedPolling).as("both executions reach polling").isTrue();
    assertThat(runsStarted).as("Actor runs started").hasValue(1);
  }

  private static ApifyRequest runActorRequest(boolean waitForFinish) {
    return request("runActor", new ApifyRequestInput(
        new RunActorInput("apify/hello-world", null, null, null, null, waitForFinish),
        null, null, null, null, null));
  }

  private static ApifyRequest runTaskRequest() {
    return request("runTask", new ApifyRequestInput(
        null, new RunTaskInput("user/task", null, null, null, null, true),
        null, null, null, null));
  }

  private static ApifyRequest scrapeSingleUrlRequest() {
    return request("scrapeSingleUrl", new ApifyRequestInput(
        null, null, null, new ScrapeSingleUrlInput("https://example.com", "cheerio"), null, null));
  }

  private static ApifyRequest request(String operation, ApifyRequestInput input) {
    return new ApifyRequest(
        new Authentication("apify_api_test"), new Operation(operation), input);
  }

  private static OutboundConnectorContext context(ApifyRequest request, long elementInstanceKey) {
    OutboundConnectorContext context = mock(OutboundConnectorContext.class);
    JobContext jobContext = mock(JobContext.class);
    when(jobContext.getElementInstanceKey()).thenReturn(elementInstanceKey);
    when(context.getJobContext()).thenReturn(jobContext);
    when(context.bindVariables(ApifyRequest.class)).thenReturn(request);
    return context;
  }

  private static ApifyClient.ResponseResult result(String body) throws Exception {
    Constructor<ApifyClient.ResponseResult> constructor = ApifyClient.ResponseResult.class
        .getDeclaredConstructor(int.class, String.class, byte[].class, String.class);
    constructor.setAccessible(true);
    return constructor.newInstance(
        200, body, body.getBytes(StandardCharsets.UTF_8), "application/json");
  }
}
