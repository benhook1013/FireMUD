package net.firedevops.firemud.gamesession.region;

import java.util.Comparator;
import java.util.List;
import java.util.function.ToLongFunction;

/** Orders already eligible retries; the existing due order breaks equal-timestamp ties. */
final class IsolatedRetryOrder {
  private IsolatedRetryOrder() {}

  static <T> List<T> oldestFirst(List<T> dueOrder, ToLongFunction<T> retryAt, long now) {
    return dueOrder.stream()
        .sorted(Comparator.comparingLong(item -> retryAt.applyAsLong(item) - now))
        .toList();
  }
}
