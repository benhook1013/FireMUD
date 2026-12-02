package net.firedevops.firemud.accountservice.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.stripe.exception.ApiConnectionException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class StripeFirstInvoiceHttpClientTest {
  @Test
  void cancelsASlowlyStreamingStripeBodyWithoutAnotherRequest() throws Exception {
    var latestBodyByteNanos = new AtomicLong();
    try (var server = new ServerSocket();
        var serverExecutor = Executors.newSingleThreadExecutor();
        var transport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()) {
      server.bind(new InetSocketAddress("127.0.0.1", 0));
      server.setSoTimeout(5_000);
      var peerClosed =
          serverExecutor.submit(() -> {
            try (var peer = server.accept()) {
              peer.setSoTimeout(5_000);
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
              long fixtureDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
              try {
                byte[] chunk = "1\r\n \r\n".getBytes(StandardCharsets.US_ASCII);
                while (System.nanoTime() < fixtureDeadline) {
                  outbound.write(chunk);
                  outbound.flush();
                  Thread.sleep(20);
                }
                return false;
              } catch (java.io.IOException resetAfterBodyChunk) {
                return true;
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
              }
            }
          });
      var client = new StripeFirstInvoiceHttpClient(Duration.ofSeconds(1), Duration.ofSeconds(2));
      var observedTransport = mock(HttpClient.class);
      when(observedTransport.sendAsync(
              any(HttpRequest.class),
              org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
          .thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            HttpResponse.BodyHandler<String> handler = invocation.getArgument(1);
            return transport.sendAsync(
                request,
                response -> observeBodyBytes(handler.apply(response), latestBodyByteNanos));
          });
      ReflectionTestUtils.setField(client, "transport", observedTransport);
      var stripe =
          com.stripe.StripeClient.builder()
              .setApiKey("sk_test_controlled")
              .setApiBase("http://127.0.0.1:" + server.getLocalPort())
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
      long latestBodyByte = latestBodyByteNanos.get();
      assertThat(latestBodyByte).as("the client received the initial body bytes").isPositive();
      assertThat(peerClosed.get(5, TimeUnit.SECONDS))
          .as("the real client closed the peer connection after receiving body bytes")
          .isTrue();
      verify(observedTransport)
          .sendAsync(
              any(HttpRequest.class),
              org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }
  }

  @Test
  void responseDeadlineExpiresDespiteControlledLateBodyDelivery() throws Exception {
    var exchangeStartedNanos = new AtomicLong();
    var latestBodyByteNanos = new AtomicLong();
    var lateBodyDelivered = new CountDownLatch(1);
    var bodyCompletionDue = new CompletableFuture<Long>();
    try (var bodyExecutor = Executors.newSingleThreadScheduledExecutor()) {
      var client = new StripeFirstInvoiceHttpClient(Duration.ofSeconds(1), Duration.ofSeconds(4));
      var observedTransport = mock(HttpClient.class);
      when(observedTransport.sendAsync(
              any(HttpRequest.class),
              org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
          .thenAnswer(invocation -> {
            HttpResponse.BodyHandler<String> handler = invocation.getArgument(1);
            var info = mock(HttpResponse.ResponseInfo.class);
            when(info.statusCode()).thenReturn(200);
            when(info.headers())
                .thenReturn(
                    HttpHeaders.of(
                        Map.of("Content-Type", List.of("application/json")),
                        (name, value) -> true));
            var subscriber = observeBodyBytes(handler.apply(info), latestBodyByteNanos);
            var canceled = new AtomicBoolean();
            Flow.Subscription subscription =
                new Flow.Subscription() {
                  @Override
                  public void request(long count) {}

                  @Override
                  public void cancel() {
                    canceled.set(true);
                  }
                };
            subscriber.onSubscribe(subscription);
            var exchange = new CompletableFuture<HttpResponse<String>>();
            exchange.whenComplete((response, failure) -> {
              if (exchange.isCancelled()) subscription.cancel();
            });
            subscriber
                .getBody()
                .whenComplete((body, failure) -> {
                  if (failure != null) {
                    exchange.completeExceptionally(failure);
                  } else {
                    @SuppressWarnings("unchecked")
                    HttpResponse<String> response = mock(HttpResponse.class);
                    when(response.statusCode()).thenReturn(200);
                    when(response.headers()).thenReturn(info.headers());
                    when(response.body()).thenReturn(body);
                    exchange.complete(response);
                  }
                });
            exchangeStartedNanos.set(System.nanoTime());
            subscriber.onNext(List.of(ByteBuffer.wrap("{".getBytes(StandardCharsets.UTF_8))));
            bodyExecutor.schedule(
                () -> {
                  if (canceled.get()) return;
                  subscriber.onNext(List.of(ByteBuffer.wrap(" ".getBytes(StandardCharsets.UTF_8))));
                  lateBodyDelivered.countDown();
                },
                2,
                TimeUnit.SECONDS);
            bodyExecutor.schedule(
                () -> {
                  bodyCompletionDue.complete(System.nanoTime());
                  if (canceled.get()) return;
                  subscriber.onNext(
                      List.of(
                          ByteBuffer.wrap(
                              "\"object\":\"invoice\",\"id\":\"in_exact\"}"
                                  .getBytes(StandardCharsets.UTF_8))));
                  subscriber.onComplete();
                },
                5,
                TimeUnit.SECONDS);
            return exchange;
          });
      ReflectionTestUtils.setField(client, "transport", observedTransport);
      var stripe =
          com.stripe.StripeClient.builder()
              .setApiKey("sk_test_controlled")
              .setApiBase("http://stripe.invalid")
              .setMaxNetworkRetries(0)
              .setHttpClient(client)
              .build();

      assertTimeoutPreemptively(
          Duration.ofSeconds(7),
          () ->
              assertThatThrownBy(() -> stripe.invoices().retrieve("in_exact"))
                  .isInstanceOf(ApiConnectionException.class)
                  .hasMessageContaining("First-invoice provider response deadline expired")
                  .hasCauseInstanceOf(TimeoutException.class));
      assertThat(lateBodyDelivered.await(1, TimeUnit.SECONDS))
          .as("a controlled body callback arrived late in the still-open exchange")
          .isTrue();
      long lateBodyByte = latestBodyByteNanos.get();
      assertThat(lateBodyByte - exchangeStartedNanos.get())
          .as("the controlled late callback occurred before the four-second deadline")
          .isBetween(TimeUnit.SECONDS.toNanos(1), TimeUnit.MILLISECONDS.toNanos(3500));
      long completionDue = bodyCompletionDue.get(2, TimeUnit.SECONDS);
      assertThat(completionDue - exchangeStartedNanos.get())
          .as("the body would have completed after the original deadline")
          .isGreaterThan(TimeUnit.SECONDS.toNanos(4));
      assertThat(completionDue - lateBodyByte)
          .as("the body would have completed before a timeout restarted by the late byte")
          .isLessThan(TimeUnit.SECONDS.toNanos(4));
      verify(observedTransport)
          .sendAsync(
              any(HttpRequest.class),
              org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }
  }

  private static <T> HttpResponse.BodySubscriber<T> observeBodyBytes(
      HttpResponse.BodySubscriber<T> delegate, AtomicLong latestBodyByteNanos) {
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
        if (receivedBytes) latestBodyByteNanos.set(System.nanoTime());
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
