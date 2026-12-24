package net.firedevops.firemud.accountservice.service.session;

import io.grpc.StatusRuntimeException;
import java.util.Objects;
import org.slf4j.LoggerFactory;

/** Dispatches one protected fixture plan only when both authenticated receiver routes are bound. */
final class AccountFixtureReadinessReceiverRouter
    extends AccountJwtReadinessReceiverInvocationPort {
  private final AccountJwtReadinessReceiverInvocationPort account;
  private final AccountJwtReadinessReceiverInvocationPort gameSession;

  AccountFixtureReadinessReceiverRouter(
      AccountJwtReadinessReceiverInvocationPort account,
      AccountJwtReadinessReceiverInvocationPort gameSession) {
    this.account = Objects.requireNonNull(account);
    this.gameSession = Objects.requireNonNull(gameSession);
    if (account == gameSession) {
      throw new IllegalArgumentException("Distinct authenticated fixture receivers are required");
    }
  }

  @Override
  public void requireAvailable() {
    account.requireAvailable();
    gameSession.requireAvailable();
  }

  @Override
  public AuthenticatedAcceptance invoke(Invocation invocation) {
    var receiver =
        switch (invocation.target().validatorId()) {
          case "account-service" -> account;
          case "game-session-service" -> gameSession;
          default -> throw new ReceiverUnavailableException();
        };
    long started = System.nanoTime();
    try {
      return receiver.invoke(invocation);
    } catch (RuntimeException failure) {
      // The caller quarantines the plan without the cause, so name the failed probe here.
      LoggerFactory.getLogger(AccountFixtureReadinessReceiverRouter.class)
          .warn(
              "Installed readiness probe failed validator={} status={} elapsed_ms={}",
              invocation.target().validatorId(),
              status(failure),
              (System.nanoTime() - started) / 1_000_000);
      throw failure;
    }
  }

  static String status(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof StatusRuntimeException status) {
        return status.getStatus().getCode().name();
      }
    }
    return failure.getClass().getSimpleName();
  }
}
