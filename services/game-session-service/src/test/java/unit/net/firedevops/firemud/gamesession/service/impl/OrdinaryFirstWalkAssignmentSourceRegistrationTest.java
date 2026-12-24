package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import java.util.List;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayBindingInventoryRepository;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import org.junit.jupiter.api.Test;

class OrdinaryFirstWalkAssignmentSourceRegistrationTest {
  @Test
  void onlyDiscoveryAndThePublishedRealmReadAreRegistered() {
    var definition =
        OrdinaryFirstWalkAssignmentSourceRegistration.methods(
            mock(CanonicalGameplayBindingInventoryRepository.class),
            mock(CanonicalPlayerRouteReadService.class),
            mock(CanonicalPublishedPlayerRouteReadService.class),
            mock(CanonicalGameInstanceLaunchAssociationRepository.class),
            mock(GrpcFirstWalkInstanceSourceClient.class));
    assertThatCode(() ->
            GrpcRequestBytePolicy.ordinaryDevGameSessionAssignmentSource()
                .requireExactlyRegistered(List.of(definition)))
        .doesNotThrowAnyException();
    assertThat(definition.getMethods()).hasSize(2);
  }
}
