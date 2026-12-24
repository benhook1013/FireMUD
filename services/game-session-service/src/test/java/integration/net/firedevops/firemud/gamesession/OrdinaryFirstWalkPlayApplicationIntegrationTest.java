package net.firedevops.firemud.gamesession;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.BindableService;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayCommandOwner;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupSweep;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * The same real application with LOGIN, PLAY and MOVE switched on. Only Account's public keys are
 * controlled: Game Session reads them while it starts, and no Account runs here.
 */
@TestPropertySource(
    properties = {
      "firemud.game-session.ordinary-first-walk-admission.enabled=true",
      "firemud.game-session.authenticated-gameplay.enabled=true",
      "firemud.game-session.admitted-teardown.enabled=true",
      "firemud.game-session.account-public-jwks.enabled=true",
      "firemud.game-session.account-public-jwks.maximum-cache-age-millis=60000",
      "firemud.canonical-gameplay-roster-owner-read.enabled=true",
      "firemud.canonical-game-instance-launch-association-owner-read.enabled=true",
      "firemud.first-walk.coordination-binding-id="
          + "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "firemud.services.account-service=account-service.playable-dev.svc.cluster.local:6565",
      "firemud.services.game-logic-service=game-logic-service.playable-dev.svc.cluster.local:6565"
    })
class OrdinaryFirstWalkPlayApplicationIntegrationTest
    extends OrdinaryFirstWalkApplicationIntegrationTest {
  @MockitoBean private AccountPublicJwksCache accountKeys;
  @Autowired private ApplicationContext context;

  @Test
  void composesOneOwnerForEachStepAndAccountsThreeReads() {
    for (var owner :
        new Class<?>[] {
          InitialGameplayLoginOwner.class,
          InitialGameplayLoginCleanupSweep.class,
          DirectTextAuthenticatedLobbyOwner.class,
          OrdinaryGameplayAdmissionOwner.class,
          OrdinaryGameplayCommandOwner.class,
          AdmittedGameplayTeardown.class
        }) {
      assertThat(context.getBeanNamesForType(owner)).as(owner.getSimpleName()).hasSize(1);
    }
    var services =
        context.getBeansOfType(BindableService.class).values().stream()
            .map(service -> service.bindService().getServiceDescriptor().getName())
            .toList();
    for (var read :
        new String[] {
          "CanonicalGameplayAdmissionDecisionReadService",
          "OriginalNewCapacityExecutionReadService",
          "OriginalNewFinalAdmissionReadService"
        }) {
      assertThat(services).filteredOn(name -> name.endsWith(read)).as(read).hasSize(1);
    }
  }
}
