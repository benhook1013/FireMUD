package net.firedevops.firemud.accountservice.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stripe.exception.ApiConnectionException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

class StripeFirstInvoiceHttpClientTest {
  @Test
  void cancelsASlowlyStreamingStripeBodyWithoutAnotherRequest() throws Exception {
    var stopPeer = new AtomicBoolean();
    var initialBodyBytesDelivered = new CompletableFuture<Void>();
    var loopbackSetupTimeout = Duration.ofSeconds(8);
    var bodyTimeout = Duration.ofSeconds(2);
    try (var server = new ServerSocket();
        var serverExecutor = Executors.newSingleThreadExecutor();
        var transport =
            HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(loopbackSetupTimeout)
                .build()) {
      server.bind(new InetSocketAddress("127.0.0.1", 0));
      server.setSoTimeout(Math.toIntExact(loopbackSetupTimeout.toMillis()));
      var observedTransport = mock(HttpClient.class);
      when(observedTransport.sendAsync(
              any(HttpRequest.class),
              org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
          .thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            HttpResponse.BodyHandler<String> handler = invocation.getArgument(1);
            // Start the client's body wait only after the real peer has sent body bytes.
            var loopbackRequest =
                HttpRequest.newBuilder(request, (name, value) -> true)
                    .timeout(loopbackSetupTimeout)
                    .build();
            var exchange =
                transport.sendAsync(
                    loopbackRequest,
                    response ->
                        observeBodyBytes(handler.apply(response), initialBodyBytesDelivered));
            exchange.whenComplete((response, failure) -> {
              if (failure != null) initialBodyBytesDelivered.completeExceptionally(failure);
            });
            try {
              initialBodyBytesDelivered.get(loopbackSetupTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (ExecutionException earlyFailure) {
              // Let the production client classify the already-failed exchange.
            }
            return exchange;
          });
      var client = withTransport(bodyTimeout, observedTransport);
      var stripe =
          com.stripe.StripeClient.builder()
              .setApiKey("sk_test_controlled")
              .setApiBase("http://127.0.0.1:" + server.getLocalPort())
              .setMaxNetworkRetries(0)
              .setHttpClient(client)
              .build();
      var peerClosed =
          serverExecutor.submit(() -> {
            try (var peer = server.accept()) {
              peer.setSoTimeout(Math.toIntExact(loopbackSetupTimeout.toMillis()));
              var inbound =
                  new BufferedReader(
                      new InputStreamReader(peer.getInputStream(), StandardCharsets.US_ASCII));
              assertThat(inbound.readLine()).startsWith("GET /v1/invoices/in_exact HTTP/");
              String header;
              do {
                header = inbound.readLine();
                assertThat(header)
                    .as("request headers terminate before the body fixture")
                    .isNotNull();
              } while (!header.isEmpty());
              var outbound = peer.getOutputStream();
              outbound.write(
                  ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                          + "Transfer-Encoding: chunked\r\n\r\n"
                          + "8\r\n{\"held\":\r\n")
                      .getBytes(StandardCharsets.US_ASCII));
              outbound.flush();
              // Keep making progress with valid JSON whitespace chunks. The provider deadline,
              // rather than an idle socket, must end this otherwise-live response body.
              peer.setSoTimeout(20);
              byte[] chunk = "1\r\n \r\n".getBytes(StandardCharsets.US_ASCII);
              boolean canStream = true;
              while (!stopPeer.get()) {
                try {
                  assertThat(inbound.read())
                      .as("the client sent no more request data after its headers")
                      .isEqualTo(-1);
                  return true;
                } catch (SocketTimeoutException stillOpen) {
                  if (canStream) {
                    try {
                      outbound.write(chunk);
                      outbound.flush();
                    } catch (SocketException writeStopped) {
                      // Continue reading so the proof observes EOF or a peer reset directly.
                      canStream = false;
                    }
                  }
                } catch (SocketException peerReset) {
                  return true;
                }
              }
              return false;
            }
          });
      try {
        assertTimeoutPreemptively(
            loopbackSetupTimeout.plus(bodyTimeout).plusSeconds(2),
            () -> assertBodyDeadline(stripe));
        assertThat(peerClosed.get(5, TimeUnit.SECONDS))
            .as("the real client closed the peer connection after receiving body bytes")
            .isTrue();
        server.setSoTimeout(250);
        assertThatThrownBy(
                () -> {
                  try (var unexpected = server.accept()) {
                    throw new AssertionError(
                        "Unexpected second connection from " + unexpected.getRemoteSocketAddress());
                  }
                })
            .as("no second connection reached the server after the first closed")
            .isInstanceOf(SocketTimeoutException.class);
        verify(observedTransport)
            .sendAsync(
                any(HttpRequest.class),
                org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
      } finally {
        stopPeer.set(true);
      }
    }
  }

  private static void assertBodyDeadline(com.stripe.StripeClient stripe) {
    assertThatThrownBy(() -> stripe.invoices().retrieve("in_exact"))
        .isInstanceOf(ApiConnectionException.class)
        .hasMessageContaining("First-invoice provider response deadline expired")
        .hasCauseInstanceOf(TimeoutException.class);
  }

  @Test
  void responseDeadlineExpiresDespiteControlledLateBodyDelivery() throws Exception {
    var responseTimeout = Duration.ofSeconds(4);
    var transport = mock(HttpClient.class);
    var exchange = spy(new CompletableFuture<HttpResponse<String>>());
    var responseBody = new AtomicReference<HttpResponse.BodySubscriber<String>>();
    var lateResponseAccepted = new CompletableFuture<Boolean>();
    when(transport.sendAsync(
            any(HttpRequest.class),
            org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
        .thenAnswer(invocation -> {
          HttpResponse.BodyHandler<String> handler = invocation.getArgument(1);
          var subscriber = handler.apply(mock(HttpResponse.ResponseInfo.class));
          responseBody.set(subscriber);
          subscriber
              .getBody()
              .thenAccept(body -> {
                HttpResponse<String> response = mock();
                when(response.body()).thenReturn(body);
                lateResponseAccepted.complete(exchange.complete(response));
              });
          subscriber.onSubscribe(mock(Flow.Subscription.class));
          subscriber.onNext(List.of(ByteBuffer.wrap("{".getBytes(StandardCharsets.UTF_8))));
          return exchange;
        });

    // Deliver more bytes within the single bounded wait, then expire it before the body completes.
    doAnswer(
            invocation -> {
              assertThat(invocation.<Long>getArgument(0)).isBetween(1L, responseTimeout.toNanos());
              assertThat(invocation.<TimeUnit>getArgument(1)).isEqualTo(TimeUnit.NANOSECONDS);
              responseBody
                  .get()
                  .onNext(List.of(ByteBuffer.wrap(" ".getBytes(StandardCharsets.UTF_8))));
              assertThat(exchange.isDone()).isFalse();
              throw new TimeoutException();
            })
        .when(exchange)
        .get(anyLong(), any(TimeUnit.class));

    var client = withTransport(responseTimeout, transport);
    var stripe =
        com.stripe.StripeClient.builder()
            .setApiKey("sk_test_controlled")
            .setApiBase("http://stripe.invalid")
            .setMaxNetworkRetries(0)
            .setHttpClient(client)
            .build();

    assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () ->
            assertThatThrownBy(() -> stripe.invoices().retrieve("in_exact"))
                .isInstanceOf(ApiConnectionException.class)
                .hasMessageContaining("First-invoice provider response deadline expired")
                .hasCauseInstanceOf(TimeoutException.class));
    verify(exchange).get(anyLong(), any(TimeUnit.class));
    verify(exchange).cancel(true);
    assertThat(exchange.isCancelled()).isTrue();

    var subscriber = responseBody.get();
    subscriber.onNext(
        List.of(
            ByteBuffer.wrap(
                "\"object\":\"invoice\",\"id\":\"in_exact\"}".getBytes(StandardCharsets.UTF_8))));
    subscriber.onComplete();
    assertThat(subscriber.getBody().toCompletableFuture())
        .isCompletedWithValue("{ \"object\":\"invoice\",\"id\":\"in_exact\"}");
    assertThat(lateResponseAccepted).isCompletedWithValue(false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void timelyProviderResponseUsesOnlyTheBudgetRemainingAfterDispatch(boolean scopedObservation)
      throws Exception {
    var responseTimeout = Duration.ofSeconds(5);
    var callerBudget = Duration.ofSeconds(2);
    var effectiveBudget = scopedObservation ? callerBudget : responseTimeout;
    var dispatchElapsed = Duration.ofSeconds(1);
    var time = new AtomicLong();
    var transport = mock(HttpClient.class);
    HttpResponse<String> response = mock();
    when(response.statusCode()).thenReturn(200);
    when(response.headers())
        .thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (key, value) -> true));
    when(response.body()).thenReturn("{\"object\":\"invoice\",\"id\":\"in_exact\"}");
    var exchange = spy(CompletableFuture.completedFuture(response));
    when(transport.sendAsync(
            any(HttpRequest.class),
            org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
        .thenAnswer(invocation -> {
          HttpRequest request = invocation.getArgument(0);
          assertThat(request.timeout().orElseThrow()).isEqualTo(effectiveBudget);
          time.addAndGet(dispatchElapsed.toNanos());
          return exchange;
        });
    var client = new StripeFirstInvoiceHttpClient(transport, responseTimeout, time::get);
    var stripe =
        com.stripe.StripeClient.builder()
            .setApiKey("sk_test_controlled")
            .setApiBase("http://stripe.invalid")
            .setMaxNetworkRetries(0)
            .setHttpClient(client)
            .build();

    var result =
        scopedObservation
            ? client.withinObservationDeadline(
                time.get() + callerBudget.toNanos(),
                () -> assertDoesNotThrow(() -> stripe.invoices().retrieve("in_exact")))
            : stripe.invoices().retrieve("in_exact");
    assertThat(result.getId()).isEqualTo("in_exact");
    verify(exchange).get(effectiveBudget.minus(dispatchElapsed).toNanos(), TimeUnit.NANOSECONDS);
  }

  @Test
  void returnsACompleteInvoiceFromOneLoopbackRequest() throws Exception {
    var responseTimeout = Duration.ofSeconds(8);
    try (var server = new ServerSocket();
        var serverExecutor = Executors.newSingleThreadExecutor();
        var transport =
            HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(responseTimeout)
                .build()) {
      server.bind(new InetSocketAddress("127.0.0.1", 0));
      server.setSoTimeout(Math.toIntExact(responseTimeout.toMillis()));
      var receivedRequest =
          serverExecutor.submit(() -> {
            try (var peer = server.accept()) {
              peer.setSoTimeout(Math.toIntExact(responseTimeout.toMillis()));
              var inbound =
                  new BufferedReader(
                      new InputStreamReader(peer.getInputStream(), StandardCharsets.US_ASCII));
              String request = inbound.readLine();
              String header;
              do {
                header = inbound.readLine();
                assertThat(header).isNotNull();
              } while (!header.isEmpty());
              byte[] invoice =
                  "{\"object\":\"invoice\",\"id\":\"in_exact\"}".getBytes(StandardCharsets.UTF_8);
              var outbound = peer.getOutputStream();
              outbound.write(
                  ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n"
                          + "Content-Length: "
                          + invoice.length
                          + "\r\n\r\n")
                      .getBytes(StandardCharsets.US_ASCII));
              outbound.write(invoice);
              outbound.flush();
              return request;
            }
          });
      var stripe =
          com.stripe.StripeClient.builder()
              .setApiKey("loopback-fixture")
              .setApiBase("http://127.0.0.1:" + server.getLocalPort())
              .setMaxNetworkRetries(0)
              .setHttpClient(withTransport(responseTimeout, transport))
              .build();
      assertThat(stripe.invoices().retrieve("in_exact").getId()).isEqualTo("in_exact");
      assertThat(receivedRequest.get(responseTimeout.toMillis(), TimeUnit.MILLISECONDS))
          .startsWith("GET /v1/invoices/in_exact HTTP/");
      server.setSoTimeout(100);
      assertThatThrownBy(
              () -> {
                try (var unexpected = server.accept()) {
                  throw new AssertionError("Unexpected second loopback request");
                }
              })
          .isInstanceOf(SocketTimeoutException.class);
    }
  }

  private static StripeFirstInvoiceHttpClient withTransport(
      Duration responseTimeout, HttpClient replacement) {
    var client = new StripeFirstInvoiceHttpClient(Duration.ofSeconds(1), responseTimeout);
    var original = (HttpClient) ReflectionTestUtils.getField(client, "transport");
    java.util.Objects.requireNonNull(original, "owned JDK transport").close();
    ReflectionTestUtils.setField(client, "transport", replacement);
    return client;
  }

  private static <T> HttpResponse.BodySubscriber<T> observeBodyBytes(
      HttpResponse.BodySubscriber<T> delegate, CompletableFuture<Void> initialBodyBytesDelivered) {
    return new HttpResponse.BodySubscriber<>() {
      @Override
      public CompletionStage<T> getBody() {
        return delegate.getBody();
      }

      @Override
      public void onSubscribe(Flow.Subscription subscription) {
        delegate.onSubscribe(subscription);
      }

      @Override
      public void onNext(List<ByteBuffer> chunks) {
        boolean receivedBytes = chunks.stream().anyMatch(ByteBuffer::hasRemaining);
        delegate.onNext(chunks);
        if (receivedBytes) initialBodyBytesDelivered.complete(null);
      }

      @Override
      public void onError(Throwable failure) {
        delegate.onError(failure);
      }

      @Override
      public void onComplete() {
        delegate.onComplete();
      }
    };
  }
}
