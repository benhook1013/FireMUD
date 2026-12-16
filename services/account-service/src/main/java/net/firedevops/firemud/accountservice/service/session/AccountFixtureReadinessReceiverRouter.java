package net.firedevops.firemud.accountservice.service.session;

import java.util.Objects;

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
    return switch (invocation.target().validatorId()) {
      case "account-service" -> account.invoke(invocation);
      case "game-session-service" -> gameSession.invoke(invocation);
      default -> throw new ReceiverUnavailableException();
    };
  }
}
