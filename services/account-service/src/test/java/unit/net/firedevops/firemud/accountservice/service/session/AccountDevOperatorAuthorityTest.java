package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class AccountDevOperatorAuthorityTest {
  @Test
  void disabledAndOtherNamespacesFailBeforeAnyDependencyIsUsed() {
    var dsl = mock(DSLContext.class);
    var actors = mock(AccountControlUiActorService.class);
    var fences = mock(DraftAuthorizationFenceRepository.class);
    var readback = mock(AccountDevOperatorAuthority.TargetReadback.class);
    var manager = mock(PlatformTransactionManager.class);
    assertThatThrownBy(() ->
            new AccountDevOperatorAuthority(
                false,
                "playable-dev",
                dsl,
                actors,
                fences,
                readback,
                manager,
                Clock.systemUTC(),
                30000))
        .isInstanceOf(IllegalStateException.class);
    for (String namespace : List.of("prod", "production", "dev")) {
      assertThatThrownBy(() ->
              new AccountDevOperatorAuthority(
                  true,
                  namespace,
                  dsl,
                  actors,
                  fences,
                  readback,
                  manager,
                  Clock.systemUTC(),
                  30000))
          .isInstanceOf(IllegalStateException.class);
    }
    verifyNoInteractions(dsl, actors, fences, readback, manager);
  }

  @Test
  void noTargetPeerCannotReadCurrentOrSettle() {
    var dsl = mock(DSLContext.class);
    var actors = mock(AccountControlUiActorService.class);
    var fences = mock(DraftAuthorizationFenceRepository.class);
    var readback = mock(AccountDevOperatorAuthority.TargetReadback.class);
    var manager = mock(PlatformTransactionManager.class);
    var owner =
        new AccountDevOperatorAuthority(
            true, "playable-dev", dsl, actors, fences, readback, manager, Clock.systemUTC(), 30000);
    var action =
        new DevOperatorAction(
            DevOperatorAction.Kind.CREATE_DRAFT,
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            null,
            null,
            "sha256:" + "a".repeat(64),
            "sha256:" + "b".repeat(64));
    assertThatThrownBy(() ->
            owner.readCustody(action.kind(), action.targetOperationId(), action.requestDigest()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> owner.requireCurrent(action, null))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> owner.settle(action)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> owner.readPreseededOperation(action.operatorOperationId()))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(owner::firstWalkBirth).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> owner.findFirstWalkAssignment(action.operatorOperationId()))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(dsl, actors, fences, readback, manager);
  }
}
