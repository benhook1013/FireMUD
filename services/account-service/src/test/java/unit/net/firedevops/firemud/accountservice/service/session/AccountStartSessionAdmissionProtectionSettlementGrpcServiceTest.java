package unit.net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionAdmissionProtectionRequest;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionAdmissionProtectionResponse;
import net.firedevops.firemud.accountservice.service.session.AccountStartSessionAdmissionProtectionSettlementGrpcService;
import net.firedevops.firemud.accountservice.service.session.AccountStartSessionAdmissionProtectionSettlementService;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionSettlementGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionSettlementInput;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.junit.jupiter.api.Test;

/** Boundary refusals; the ordinary launch cross-service proof covers the committed settlement. */
class AccountStartSessionAdmissionProtectionSettlementGrpcServiceTest {
  private static final String NAMESPACE = "playable-dev";
  private static final UUID PROTECTION = new UUID(0, 2);
  private final AccountStartSessionAdmissionProtectionSettlementService owner =
      mock(AccountStartSessionAdmissionProtectionSettlementService.class);
  private final AccountStartSessionAdmissionProtectionSettlementGrpcService service =
      new AccountStartSessionAdmissionProtectionSettlementGrpcService(owner, NAMESPACE);
  private final SettleOriginalStartSessionAdmissionProtectionRequest request =
      AccountStartSessionAdmissionProtectionSettlementGrpcCodec.toRequest(
          new AccountStartSessionAdmissionProtectionSettlementInput(
              NAMESPACE, new UUID(0, 1), PROTECTION, 7L));

  @Test
  void refusesOtherCallersAndInexactSelectorsBeforeTheOwner() {
    assertThat(settle(request, "world-management-service", NAMESPACE))
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(settle(request, "game-session-service", "other"))
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    for (var changed :
        new SettleOriginalStartSessionAdmissionProtectionRequest[] {
          SettleOriginalStartSessionAdmissionProtectionRequest.getDefaultInstance(),
          request.toBuilder().setTargetNamespace(0, "firemud").build(),
          request.toBuilder().setAccountProtectionFence(0, "07").build(),
          request.toBuilder().addAccountProtectionId(PROTECTION.toString()).build()
        }) {
      assertThat(settle(changed, "game-session-service", NAMESPACE))
          .isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    verifyNoInteractions(owner);
  }

  @Test
  void aMissingGameSessionTerminalKeepsTheHoldAndReturnsOnlyItsCode() {
    when(owner.settle(PROTECTION, 7L))
        .thenThrow(Status.UNAVAILABLE.withDescription("private detail").asRuntimeException());

    assertThat(settle(request, "game-session-service", NAMESPACE))
        .isEqualTo(Status.Code.UNAVAILABLE);
    verify(owner).settle(PROTECTION, 7L);
  }

  private Status.Code settle(
      SettleOriginalStartSessionAdmissionProtectionRequest wire,
      String workload,
      String namespace) {
    var failure = new AtomicReference<Throwable>();
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/" + namespace + "/sa/" + workload)
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() ->
            service.settleOriginalStartSessionAdmissionProtection(
                wire,
                new StreamObserver<>() {
                  @Override
                  public void onNext(SettleOriginalStartSessionAdmissionProtectionResponse reply) {
                    throw new AssertionError("Refused settlement returned a reply");
                  }

                  @Override
                  public void onError(Throwable error) {
                    failure.set(error);
                  }

                  @Override
                  public void onCompleted() {
                    throw new AssertionError("Refused settlement completed");
                  }
                }));
    var status = Status.fromThrowable(failure.get());
    assertThat(status.getDescription()).isNotEqualTo("private detail");
    return status.getCode();
  }
}
