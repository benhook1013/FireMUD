package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.AuthenticatedAcceptance;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.Invocation;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.PodTarget;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import org.junit.jupiter.api.Test;

class AccountFixtureReadinessReceiverRouterTest {
  @Test
  void requiresBothRoutesAndDispatchesEachProtectedTarget() {
    var account = mock(AccountJwtReadinessReceiverInvocationPort.class);
    var gameSession = mock(AccountJwtReadinessReceiverInvocationPort.class);
    var router = new AccountFixtureReadinessReceiverRouter(account, gameSession);
    router.requireAvailable();
    verify(account).requireAvailable();
    verify(gameSession).requireAvailable();

    var accountRequest = invocation("account-service");
    var gameSessionRequest = invocation("game-session-service");
    var accountReceipt = mock(AuthenticatedAcceptance.class);
    var gameSessionReceipt = mock(AuthenticatedAcceptance.class);
    when(account.invoke(accountRequest)).thenReturn(accountReceipt);
    when(gameSession.invoke(gameSessionRequest)).thenReturn(gameSessionReceipt);
    assertThat(router.invoke(accountRequest)).isSameAs(accountReceipt);
    assertThat(router.invoke(gameSessionRequest)).isSameAs(gameSessionReceipt);
  }

  @Test
  void failsClosedWithAnUnavailableRoute() {
    var account = mock(AccountJwtReadinessReceiverInvocationPort.class);
    var gameSession = mock(AccountJwtReadinessReceiverInvocationPort.class);
    doThrow(new ReceiverUnavailableException()).when(gameSession).requireAvailable();
    var router = new AccountFixtureReadinessReceiverRouter(account, gameSession);
    assertThatThrownBy(router::requireAvailable).isInstanceOf(ReceiverUnavailableException.class);
  }

  @Test
  void namesTheFailedCallWithoutChangingTheFailure() {
    var account = mock(AccountJwtReadinessReceiverInvocationPort.class);
    var router =
        new AccountFixtureReadinessReceiverRouter(
            account, mock(AccountJwtReadinessReceiverInvocationPort.class));
    var request = invocation("account-service");
    var failure = new ReceiverUnavailableException();
    failure.initCause(Status.DEADLINE_EXCEEDED.asRuntimeException());
    when(account.invoke(request)).thenThrow(failure);

    assertThatThrownBy(() -> router.invoke(request)).isSameAs(failure);
    assertThat(AccountFixtureReadinessReceiverRouter.status(failure))
        .isEqualTo("DEADLINE_EXCEEDED");
    assertThat(AccountFixtureReadinessReceiverRouter.status(new ReceiverUnavailableException()))
        .isEqualTo("ReceiverUnavailableException");
  }

  private static Invocation invocation(String validator) {
    var request = mock(Invocation.class);
    var target = mock(PodTarget.class);
    when(request.target()).thenReturn(target);
    when(target.validatorId()).thenReturn(validator);
    return request;
  }
}
