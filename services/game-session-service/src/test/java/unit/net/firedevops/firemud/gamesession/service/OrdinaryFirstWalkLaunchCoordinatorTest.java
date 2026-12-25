package net.firedevops.firemud.gamesession.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.gamesession.client.FirstWalkLaunchAuthorizationClient.Authorization;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptClaim;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptSnapshot;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerBootstrap.Open;
import net.firedevops.firemud.gamesession.service.GameSessionStartSessionOperatorAuthorizationCoordinator.AuthorizationResult;
import net.firedevops.firemud.gamesession.service.GameSessionStartSessionOperatorAuthorizationCoordinator.Progress;
import net.firedevops.firemud.gamesession.service.OrdinaryFirstWalkLaunchCoordinator.Launched;
import net.firedevops.firemud.gamesession.service.OrdinaryFirstWalkLaunchCoordinator.Steps;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class OrdinaryFirstWalkLaunchCoordinatorTest {
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private final OrdinaryFirstWalkLaunchRequest request = request();
  private final UUID operation = request.operatorOperationId();
  private final OrdinaryFirstWalkLaunchResult receipt = receipt(request.digest());
  private final Open issuer = new Open(null, DIGEST, "1");
  private final AttemptClaim claim =
      new AttemptClaim(
          "playable-dev",
          request.controlPlaneRequestId(),
          new UUID(0, 21),
          new UUID(0, 22),
          new UUID(0, 23),
          1L);
  private final Authorization authorization =
      new Authorization(
          request, mock(StartSessionPostAuthorizationExecutionTuple.class), "A".repeat(43));
  private final Steps steps = mock(Steps.class);
  private final OrdinaryFirstWalkLaunchCoordinator coordinator =
      new OrdinaryFirstWalkLaunchCoordinator(steps);

  @Test
  void firstCallAuthorizesRedeemsLaunchesSettlesAndOpensInThatOrder() {
    redeemed(Progress.ACCOUNT_PROJECTION_ATTACHED);
    when(steps.launch(claim, request)).thenReturn(receipt);
    when(steps.settle(operation)).thenReturn(receipt.digest());
    when(steps.openIssuer(request, receipt)).thenReturn(issuer);

    var launched = coordinator.launch(operation);

    assertThat(launched.receipt()).isEqualTo(receipt);
    assertThat(launched.issuer()).isEqualTo(issuer);
    var order = inOrder(steps);
    order.verify(steps).retained(operation);
    order.verify(steps).authorize(operation);
    order.verify(steps).redeem(authorization);
    order.verify(steps).launch(claim, request);
    order.verify(steps).settle(operation);
    order.verify(steps).openIssuer(request, receipt);
    order.verifyNoMoreInteractions();
  }

  @Test
  void repeatedCallContinuesTheRetainedLaunchWithoutANewAuthorization() {
    when(steps.retained(operation)).thenReturn(request);
    when(steps.continueRetained(request)).thenReturn(receipt);
    when(steps.settle(operation)).thenReturn(receipt.digest());
    when(steps.openIssuer(request, receipt)).thenReturn(issuer);

    var launched = new Launched(receipt, issuer);
    assertThat(coordinator.launch(operation)).isEqualTo(launched);
    assertThat(coordinator.launch(operation)).isEqualTo(launched);

    verify(steps, never()).authorize(any());
    verify(steps, never()).redeem(any());
    verify(steps, never()).launch(any(), any());
  }

  @Test
  void aRetryInTheSameProcessKeepsTheOriginalClaimUntilTheLaunchFinishes() {
    redeemed(Progress.ACCOUNT_PROJECTION_ATTACHED);
    when(steps.launch(claim, request))
        .thenThrow(new IllegalStateException("template read failed"))
        .thenReturn(receipt);
    when(steps.settle(operation)).thenReturn(receipt.digest());
    when(steps.openIssuer(request, receipt)).thenReturn(issuer);
    var launched = new Launched(receipt, issuer);
    assertThatThrownBy(() -> coordinator.launch(operation)).hasMessage("template read failed");

    // Another operation that runs in between must not take the original claim away.
    var other = new UUID(0, 99);
    when(steps.retained(other)).thenReturn(request);
    when(steps.continueRetained(request)).thenReturn(receipt);
    assertThatThrownBy(() -> coordinator.launch(other)).hasMessageContaining("another operation");

    when(steps.retained(operation)).thenReturn(request);
    assertThat(coordinator.launch(operation)).isEqualTo(launched);
    verify(steps, times(2)).launch(claim, request);
    verify(steps, times(1)).redeem(any());
    verify(steps, times(1)).continueRetained(any());

    assertThat(coordinator.launch(operation)).isEqualTo(launched);
    verify(steps, times(2)).continueRetained(request);
  }

  @Test
  void ambiguousOrAlreadyReservedAttemptNeverLaunches() {
    for (var progress :
        new Progress[] {Progress.ACCOUNT_OUTCOME_AMBIGUOUS, Progress.EXACT_REPLAY}) {
      redeemed(progress);
      assertThatThrownBy(() -> coordinator.launch(operation))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(progress.name());
    }
    verify(steps, never()).launch(any(), any());
    verify(steps, never()).settle(any());
  }

  @Test
  void anotherReceiptOrSettlementNeverOpensTheIssuer() {
    when(steps.retained(operation)).thenReturn(request);
    when(steps.continueRetained(request)).thenReturn(receipt(DIGEST));
    assertThatThrownBy(() -> coordinator.launch(operation))
        .hasMessageContaining("another operation");
    verify(steps, never()).settle(any());

    when(steps.continueRetained(request)).thenReturn(receipt);
    when(steps.settle(operation)).thenReturn(DIGEST);
    assertThatThrownBy(() -> coordinator.launch(operation)).hasMessageContaining("another receipt");
    verify(steps, never()).openIssuer(any(), any());
  }

  @Test
  void refusesAnAmbientTransactionAndASecondConcurrentCall() throws Exception {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> coordinator.launch(operation))
          .isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    verifyNoInteractions(steps);

    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(steps.retained(operation))
        .thenAnswer(ignored -> {
          entered.countDown();
          assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
          throw new IllegalStateException("first call stopped");
        });
    try (var executor = Executors.newSingleThreadExecutor()) {
      var first = executor.submit(() -> coordinator.launch(operation));
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> coordinator.launch(operation)).hasMessageContaining("still running");
      release.countDown();
      assertThatThrownBy(first::get).hasMessageContaining("first call stopped");
    }
  }

  private void redeemed(Progress progress) {
    var snapshot = mock(AttemptSnapshot.class);
    when(snapshot.accountRedemptionProjection())
        .thenReturn(progress == Progress.ACCOUNT_PROJECTION_ATTACHED ? new byte[] {1} : null);
    var result =
        new AuthorizationResult(
            snapshot,
            progress == Progress.EXACT_REPLAY ? Optional.empty() : Optional.of(claim),
            progress);
    when(steps.authorize(operation)).thenReturn(authorization);
    when(steps.redeem(authorization)).thenReturn(result);
  }

  private OrdinaryFirstWalkLaunchResult receipt(String requestDigest) {
    return new OrdinaryFirstWalkLaunchResult(
        operation,
        request.controlPlaneRequestId(),
        requestDigest,
        DIGEST,
        new UUID(0, 31),
        new UUID(0, 32),
        1L,
        DIGEST,
        new UUID(0, 33),
        DIGEST,
        new UUID(0, 34),
        DIGEST);
  }

  private static OrdinaryFirstWalkLaunchRequest request() {
    return new OrdinaryFirstWalkLaunchRequest(
        new UUID(0, 1),
        new UUID(0, 2),
        new UUID(0, 3),
        new UUID(0, 4),
        91L,
        new UUID(0, 5),
        new UUID(0, 6),
        new UUID(0, 7),
        DIGEST,
        "first-world",
        "first-walk",
        "publish-workflow",
        DIGEST);
  }
}
