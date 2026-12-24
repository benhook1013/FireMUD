package net.firedevops.firemud.entitymanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.entitymanagement.client.GameSessionCanonicalGameplayRosterOwnerReadClient;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.service.OrdinaryDevPreseededActorAssignmentOwner;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.service.impl.OrdinaryDevPreseededActorAssignmentIngress;
import org.junit.jupiter.api.Test;

class OrdinaryDevPreseededAssignmentRegistrationTest {
  @Test
  void disabledForeignOrPublicListenerIsRefusedBeforeAnyCollaboratorIsUsed() {
    for (var refused :
        List.of(
            List.of("false", "playable-dev", "127.0.0.1:19001"),
            List.of("true", "prod", "127.0.0.1:19001"),
            List.of("true", "playable-dev", "0.0.0.0:19001"))) {
      assertThatThrownBy(() ->
              OrdinaryDevPreseededAssignmentRegistration.createUnstarted(
                  Boolean.parseBoolean(refused.get(0)),
                  refused.get(1),
                  refused.get(2),
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void listenerHoldsExactlyTheAssignmentReceiptActorAndRosterMethods() {
    var characters = mock(CharacterRepository.class);
    var services =
        List.of(
            new OrdinaryDevPreseededActorAssignmentIngress(
                    mock(OrdinaryDevPreseededActorAssignmentOwner.class))
                .bindService(),
            OrdinaryDevPreseededAssignmentRegistration.actorReads(
                characters, mock(PreseededActorAssignmentReceiptService.class)),
            OrdinaryDevPreseededAssignmentRegistration.rosterReads(
                characters,
                mock(GameSessionCanonicalGameplayRosterOwnerReadClient.class),
                new SimpleMeterRegistry()));
    var policy = GrpcRequestBytePolicy.ordinaryDevEntityPreseededAssignment();
    assertThatCode(() -> policy.requireExactlyRegistered(services)).doesNotThrowAnyException();
    assertThat(policy.transportMaximumBytes()).isEqualTo(16 * 1024);
  }
}
