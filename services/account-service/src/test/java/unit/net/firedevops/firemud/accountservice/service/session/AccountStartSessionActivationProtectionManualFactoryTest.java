package unit.net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.function.Consumer;
import net.firedevops.firemud.account.v1.AcquireOriginalStartSessionActivationProtectionRequest;
import net.firedevops.firemud.account.v1.AcquireOriginalStartSessionActivationProtectionResponse;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionActivationProtectionRequest;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionActivationProtectionResponse;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionActivationProtectionRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldOriginalAttemptEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldParticipationRepository;
import net.firedevops.firemud.accountservice.service.session.AccountStartSessionActivationProtectionManualFactory;
import net.firedevops.firemud.accountservice.service.session.AccountStartSessionOperatorAuthorizationService;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.GrpcOriginalStartSessionCurrentAttemptClient;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.world.GrpcWorldOriginalStartSessionActivationTerminalReadClient;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/** Exercises construction and pre-owner refusal, not an installed transport or terminal proof. */
class AccountStartSessionActivationProtectionManualFactoryTest {
  private static final String NAMESPACE = "world-runtime";
  private final AccountStartSessionOperatorAuthorizationService issuer = mock();
  private final AccountStartSessionWorldParticipationRepository participation = mock();
  private final AccountStartSessionWorldOriginalAttemptEvidenceRepository attempts = mock();
  private final AccountStartSessionActivationProtectionRepository protections = mock();
  private final CanonicalGameInstanceLaunchAssociationClient launches = mock();
  private final GrpcOriginalStartSessionCurrentAttemptClient currentAttempts = mock();
  private final GrpcWorldOriginalStartSessionActivationTerminalReadClient terminals = mock();
  private final PlatformTransactionManager transactions = mock();

  @Test
  void requiresBothAuthenticatedOwnerReadersAndACanonicalNamespace() {
    assertThatThrownBy(() -> create(null, currentAttempts, terminals, NAMESPACE))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> create(launches, null, terminals, NAMESPACE))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> create(launches, currentAttempts, null, NAMESPACE))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> create(launches, currentAttempts, terminals, "other.namespace"))
        .isInstanceOf(IllegalArgumentException.class);
    requireNoOwnerCalls();
  }

  @Test
  void bothReceiversRejectAbsentAndWrongPeerBeforeAnyOwnerAccess() {
    var pair = create(launches, currentAttempts, terminals, NAMESPACE);
    assertBothDenied(pair, Status.Code.UNAUTHENTICATED);
    var wrongPeer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/world-runtime/sa/game-session-service")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, wrongPeer)
        .run(() -> assertBothDenied(pair, Status.Code.PERMISSION_DENIED));
    var wrongNamespace =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/other-runtime/sa/world-management-service")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, wrongNamespace)
        .run(() -> assertBothDenied(pair, Status.Code.PERMISSION_DENIED));
    requireNoOwnerCalls();
  }

  private AccountStartSessionActivationProtectionManualFactory.Receivers create(
      CanonicalGameInstanceLaunchAssociationClient launchClient,
      GrpcOriginalStartSessionCurrentAttemptClient currentAttemptClient,
      GrpcWorldOriginalStartSessionActivationTerminalReadClient terminalClient,
      String namespace) {
    return AccountStartSessionActivationProtectionManualFactory.createUnregisteredReceivers(
        issuer,
        participation,
        attempts,
        protections,
        launchClient,
        currentAttemptClient,
        terminalClient,
        transactions,
        namespace);
  }

  private static void assertBothDenied(
      AccountStartSessionActivationProtectionManualFactory.Receivers pair, Status.Code expected) {
    assertDenied(
        (StreamObserver<AcquireOriginalStartSessionActivationProtectionResponse> observer) ->
            pair.acquisition()
                .acquireOriginalStartSessionActivationProtection(
                    AcquireOriginalStartSessionActivationProtectionRequest.getDefaultInstance(),
                    observer),
        expected);
    assertDenied(
        (StreamObserver<SettleOriginalStartSessionActivationProtectionResponse> observer) ->
            pair.settlement()
                .settleOriginalStartSessionActivationProtection(
                    SettleOriginalStartSessionActivationProtectionRequest.getDefaultInstance(),
                    observer),
        expected);
  }

  private static <T> void assertDenied(Consumer<StreamObserver<T>> invoke, Status.Code expected) {
    java.util.concurrent.atomic.AtomicReference<Throwable> failure =
        new java.util.concurrent.atomic.AtomicReference<>();
    invoke.accept(
        new StreamObserver<T>() {
          @Override
          public void onNext(T value) {
            throw new AssertionError("Unexpected successful activation protection reply");
          }

          @Override
          public void onError(Throwable error) {
            failure.set(error);
          }

          @Override
          public void onCompleted() {
            throw new AssertionError("Unexpected successful activation protection completion");
          }
        });
    assertThat(failure.get()).isNotNull();
    assertThat(Status.fromThrowable(failure.get()).getCode()).isEqualTo(expected);
  }

  private void requireNoOwnerCalls() {
    verifyNoInteractions(
        issuer,
        participation,
        attempts,
        protections,
        launches,
        currentAttempts,
        terminals,
        transactions);
  }
}
