package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import net.firedevops.firemud.account.v1.DevOperatorCustodyServiceGrpc;
import net.firedevops.firemud.account.v1.FirstWalkLaunchAuthorizationServiceGrpc;
import net.firedevops.firemud.common.authoring.DevOperatorAction.Kind;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.junit.jupiter.api.Test;

class AccountDevOperatorCustodyGrpcServiceTest {
  @Test
  void closedMethodRolesBeforeParsingAndNoGenericServiceAccess() {
    assertThat(
            AccountDevOperatorCustodyGrpcService.WorkloadGuard.kind(
                DevOperatorCustodyServiceGrpc.getSettleDraftMethod().getFullMethodName()))
        .isEqualTo(Kind.CREATE_DRAFT);
    assertThat(
            AccountDevOperatorCustodyGrpcService.WorkloadGuard.kind(
                DevOperatorCustodyServiceGrpc.getCurrentPreseededMethod().getFullMethodName()))
        .isEqualTo(Kind.ASSIGN_PRESEEDED);
    assertThat(AccountDevOperatorCustodyGrpcService.WorkloadGuard.kind("other/Method")).isNull();
    for (var method : FirstWalkLaunchAuthorizationServiceGrpc.getServiceDescriptor().getMethods()) {
      assertThat(
              AccountDevOperatorCustodyGrpcService.WorkloadGuard.kind(method.getFullMethodName()))
          .isEqualTo(Kind.LAUNCH_FIRST_WALK);
    }
    assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.CREATE_DRAFT)).isFalse();
    assertThat(AccountDevOperatorCustodyGrpcService.allowedAssignmentRead()).isFalse();
    withPeer(
        "playable-dev",
        "game-design-service",
        () -> {
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.CREATE_DRAFT)).isTrue();
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.LAUNCH_FIRST_WALK))
              .isFalse();
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.ASSIGN_PRESEEDED)).isFalse();
        });
    withPeer(
        "playable-dev",
        "entity-management-service",
        () -> {
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.CREATE_DRAFT)).isFalse();
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.ASSIGN_PRESEEDED)).isTrue();
          assertThat(AccountDevOperatorCustodyGrpcService.allowedAssignmentRead()).isFalse();
        });
    withPeer(
        "playable-dev",
        "game-session-service",
        () -> {
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.CREATE_DRAFT)).isFalse();
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.ASSIGN_PRESEEDED)).isFalse();
          assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.LAUNCH_FIRST_WALK)).isTrue();
          assertThat(AccountDevOperatorCustodyGrpcService.allowedAssignmentRead()).isTrue();
        });
    withPeer(
        "dev",
        "game-session-service",
        () -> assertThat(AccountDevOperatorCustodyGrpcService.allowedAssignmentRead()).isFalse());
    withPeer(
        "dev",
        "game-design-service",
        () ->
            assertThat(AccountDevOperatorCustodyGrpcService.allowed(Kind.CREATE_DRAFT)).isFalse());
  }

  @Test
  void privateCustodyFactoryRefusesWildcardBeforeOwnerConstruction() {
    assertThatThrownBy(() ->
            AccountDevOperatorManualFactory.create(
                true,
                "playable-dev",
                "0.0.0.0:6565",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                1000L,
                null,
                null,
                null,
                null,
                null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static void withPeer(String namespace, String service, Runnable test) {
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/" + namespace + "/sa/" + service)
            .orElseThrow();
    Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer).run(test);
  }
}
