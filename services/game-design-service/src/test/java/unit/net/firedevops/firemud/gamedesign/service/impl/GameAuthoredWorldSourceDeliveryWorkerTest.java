package net.firedevops.firemud.gamedesign.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository.InvalidDeliveryClaimException;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository.PendingDelivery;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class GameAuthoredWorldSourceDeliveryWorkerTest {
  private static final String NAMESPACE = "authored-world-worker-test";

  @Test
  void boundedNamespacePagesAdvancePastAmbiguousClaimThenCycleForExactRetry() {
    GameAuthoredWorldSourceDeliveryRepository repository =
        mock(GameAuthoredWorldSourceDeliveryRepository.class);
    GameAuthoredWorldSourceDeliveryService deliveryService =
        mock(GameAuthoredWorldSourceDeliveryService.class);
    PendingDelivery first = claim(1);
    PendingDelivery second = claim(2);
    when(repository.readPending(NAMESPACE, null, 1)).thenReturn(List.of(first), List.of(first));
    when(repository.readPending(NAMESPACE, first.intakeRequestId(), 1)).thenReturn(List.of(second));
    when(repository.readPending(NAMESPACE, second.intakeRequestId(), 1)).thenReturn(List.of());
    doThrow(new IllegalStateException("ambiguous remote response"))
        .when(deliveryService)
        .deliver(first.sourceOperationId());

    GameAuthoredWorldSourceDeliveryWorker worker =
        new GameAuthoredWorldSourceDeliveryWorker(repository, deliveryService, 1, NAMESPACE);

    assertThat(worker.runPass()).isOne();
    assertThat(worker.runPass()).isOne();
    assertThat(worker.runPass()).isZero();
    assertThat(worker.runPass()).isOne();

    InOrder pageOrder = inOrder(repository);
    pageOrder.verify(repository).readPending(NAMESPACE, null, 1);
    pageOrder.verify(repository).readPending(NAMESPACE, first.intakeRequestId(), 1);
    pageOrder.verify(repository).readPending(NAMESPACE, second.intakeRequestId(), 1);
    pageOrder.verify(repository).readPending(NAMESPACE, null, 1);
    InOrder dispatchOrder = inOrder(deliveryService);
    dispatchOrder.verify(deliveryService).deliver(first.sourceOperationId());
    dispatchOrder.verify(deliveryService).deliver(second.sourceOperationId());
    dispatchOrder.verify(deliveryService).deliver(first.sourceOperationId());
  }

  @Test
  void invalidPollingBoundsFailBeforeTheWorkerCanStart() {
    assertThatThrownBy(() ->
            new GameAuthoredWorldSourceDeliveryWorker(
                mock(GameAuthoredWorldSourceDeliveryRepository.class),
                mock(GameAuthoredWorldSourceDeliveryService.class),
                GameAuthoredWorldSourceDeliveryRepository.MAX_PENDING_BATCH_SIZE + 1,
                NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("batch size");
  }

  @Test
  void rejectsAnAmbientTransactionBeforeSelectingOrDispatchingClaims() {
    GameAuthoredWorldSourceDeliveryRepository repository =
        mock(GameAuthoredWorldSourceDeliveryRepository.class);
    GameAuthoredWorldSourceDeliveryService deliveryService =
        mock(GameAuthoredWorldSourceDeliveryService.class);
    var worker =
        new GameAuthoredWorldSourceDeliveryWorker(repository, deliveryService, 1, NAMESPACE);

    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(worker::runPass)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("no ambient transaction");
      verifyNoInteractions(repository, deliveryService);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void overlappingPassDoesNotClaimOrDispatchTheSamePageAgain() throws Exception {
    GameAuthoredWorldSourceDeliveryRepository repository =
        mock(GameAuthoredWorldSourceDeliveryRepository.class);
    GameAuthoredWorldSourceDeliveryService deliveryService =
        mock(GameAuthoredWorldSourceDeliveryService.class);
    PendingDelivery claim = claim(3);
    CountDownLatch pageReadStarted = new CountDownLatch(1);
    CountDownLatch releasePageRead = new CountDownLatch(1);
    when(repository.readPending(NAMESPACE, null, 1))
        .thenAnswer(invocation -> {
          pageReadStarted.countDown();
          if (!releasePageRead.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("test did not release the pending page read");
          }
          return List.of(claim);
        });
    GameAuthoredWorldSourceDeliveryWorker worker =
        new GameAuthoredWorldSourceDeliveryWorker(repository, deliveryService, 1, NAMESPACE);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<Integer> firstPass = executor.submit(worker::runPass);
    try {
      assertThat(pageReadStarted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(worker.runPass()).isZero();
      releasePageRead.countDown();
      assertThat(firstPass.get(5, TimeUnit.SECONDS)).isOne();
      verify(repository).readPending(NAMESPACE, null, 1);
    } finally {
      releasePageRead.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void oneInvalidClaimDoesNotHoldBackTheOthersInItsPage() {
    GameAuthoredWorldSourceDeliveryRepository repository =
        mock(GameAuthoredWorldSourceDeliveryRepository.class);
    GameAuthoredWorldSourceDeliveryService deliveryService =
        mock(GameAuthoredWorldSourceDeliveryService.class);
    PendingDelivery first = claim(1);
    PendingDelivery invalid = claim(2);
    PendingDelivery last = claim(3);
    when(repository.readPending(NAMESPACE, null, 3)).thenReturn(List.of(first, invalid, last));
    doThrow(new InvalidDeliveryClaimException("source no longer matches"))
        .when(deliveryService)
        .deliver(invalid.sourceOperationId());
    GameAuthoredWorldSourceDeliveryWorker worker =
        new GameAuthoredWorldSourceDeliveryWorker(repository, deliveryService, 3, NAMESPACE);

    assertThat(worker.runPass()).isEqualTo(3);
    assertThat(worker.runPass()).isZero();

    verify(deliveryService).deliver(first.sourceOperationId());
    verify(deliveryService).deliver(last.sourceOperationId());
    verify(repository).readPending(NAMESPACE, last.intakeRequestId(), 3);
  }

  private static PendingDelivery claim(int suffix) {
    String tail = String.format("%012d", suffix);
    return new PendingDelivery(
        uuid("44444444-4444-4444-8444-" + tail), uuid("11111111-1111-4111-8111-" + tail));
  }

  private static UUID uuid(String value) {
    return UUID.fromString(value);
  }
}
