package net.firedevops.firemud.accountservice.client;

import com.stripe.exception.ApiConnectionException;
import com.stripe.net.HttpHeaders;
import com.stripe.net.StripeRequest;
import com.stripe.net.StripeResponse;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** The held first-invoice composition uses one bounded transport for its small JSON replies. */
public final class StripeFirstInvoiceHttpClient extends com.stripe.net.HttpClient {
  private static final long MAX_RESPONSE_BYTES = 1_048_576;

  private final HttpClient transport;
  private final Duration responseTimeout;
  private final ThreadLocal<Long> observationDeadline = new ThreadLocal<>();

  public StripeFirstInvoiceHttpClient(Duration connectTimeout, Duration responseTimeout) {
    if (responseTimeout == null || responseTimeout.isNegative() || responseTimeout.isZero()) {
      throw new IllegalArgumentException("A positive provider response timeout is required");
    }
    this.responseTimeout = responseTimeout;
    transport = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
  }

  // Stripe invokes this HTTP adapter synchronously on the retrieval thread.
  <T> T withinObservationDeadline(long deadlineNanos, Supplier<T> operation) {
    Long previous = observationDeadline.get();
    long now = System.nanoTime();
    if (previous != null && previous - now < deadlineNanos - now) deadlineNanos = previous;
    observationDeadline.set(deadlineNanos);
    try {
      return operation.get();
    } finally {
      if (previous == null) observationDeadline.remove();
      else observationDeadline.set(previous);
    }
  }

  @Override
  public StripeResponse request(StripeRequest request) throws ApiConnectionException {
    Long deadline = observationDeadline.get();
    if (deadline != null) {
      long now = System.nanoTime();
      deadline = now + Math.min(deadline - now, responseTimeout.toNanos());
    }
    HttpRequest.Builder outbound;
    try {
      outbound = HttpRequest.newBuilder(request.url().toURI());
    } catch (URISyntaxException invalid) {
      throw new ApiConnectionException("Invalid first-invoice provider endpoint", invalid);
    }
    request
        .headers()
        .map()
        .forEach((name, values) -> values.forEach(value -> outbound.header(name, value)));
    if (request.content() != null) {
      outbound.setHeader("Content-Type", request.content().contentType());
    }
    var body =
        request.content() == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(request.content().byteArrayContent());
    long dispatchRemaining;
    try {
      dispatchRemaining = remainingNanos(deadline);
    } catch (TimeoutException timeout) {
      throw deadlineExpired(timeout);
    }
    var exchange =
        transport.sendAsync(
            outbound
                .method(request.method().name(), body)
                .timeout(Duration.ofNanos(dispatchRemaining))
                .build(),
            HttpResponse.BodyHandlers.limiting(
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), MAX_RESPONSE_BYTES));
    try {
      var received = exchange.get(remainingNanos(deadline), TimeUnit.NANOSECONDS);
      if (deadline != null) remainingNanos(deadline);
      return new StripeResponse(
          received.statusCode(), HttpHeaders.of(received.headers().map()), received.body());
    } catch (TimeoutException timeout) {
      exchange.cancel(true);
      throw deadlineExpired(timeout);
    } catch (InterruptedException interrupted) {
      exchange.cancel(true);
      Thread.currentThread().interrupt();
      throw new ApiConnectionException("First-invoice provider request interrupted", interrupted);
    } catch (ExecutionException failed) {
      throw new ApiConnectionException(
          "First-invoice provider transport failed", failed.getCause());
    }
  }

  private long remainingNanos(Long deadline) throws TimeoutException {
    long remaining = deadline == null ? responseTimeout.toNanos() : deadline - System.nanoTime();
    if (remaining <= 0) throw new TimeoutException();
    return remaining;
  }

  private static ApiConnectionException deadlineExpired(TimeoutException failure) {
    return new ApiConnectionException("First-invoice provider response deadline expired", failure);
  }
}
