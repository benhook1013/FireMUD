package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class CanonicalGameplayOriginalNewFinalAdmissionRedisOwnerTest {

  @Test
  void transferReceiptClosePreservesPrimaryOperationFailure() {
    var operationFailure = new IllegalStateException("controlled SQL claim failure");
    var closeFailure = new IllegalStateException("controlled local close failure");

    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.closeTransferReceiptConnection(
        () -> {
          throw closeFailure;
        },
        operationFailure);

    assertThat(operationFailure.getSuppressed()).containsExactly(closeFailure);
  }

  @Test
  void transferReceiptClosePropagatesFailureAfterSuccessfulOperation() {
    var closeFailure = new IllegalStateException("controlled local close failure");

    assertThat(
            assertThrows(
                IllegalStateException.class,
                () ->
                    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner
                        .closeTransferReceiptConnection(
                            () -> {
                              throw closeFailure;
                            },
                            null)))
        .isSameAs(closeFailure);
  }

  @Test
  void closeReadbackRetainsReturnedBytesAfterSuccessfulClose() {
    byte[] readback = {1, 2, 3};
    var closes = new java.util.concurrent.atomic.AtomicInteger();

    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.closeReadbackOrWipe(
        () -> {
          closes.incrementAndGet();
          assertThat(readback).containsExactly(1, 2, 3);
        },
        readback);

    assertThat(closes).hasValue(1);
    assertThat(readback).containsExactly(1, 2, 3);
  }

  @Test
  void closeReadbackWipesUnreturnedBytesWithoutSwallowingCloseFailure() {
    byte[] readback = {1, 2, 3};
    var closeFailure = new IllegalStateException("controlled local close failure");

    assertThat(
            assertThrows(
                IllegalStateException.class,
                () ->
                    CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.closeReadbackOrWipe(
                        () -> {
                          throw closeFailure;
                        },
                        readback)))
        .isSameAs(closeFailure);

    assertThat(readback).containsExactly(0, 0, 0);
  }
}
