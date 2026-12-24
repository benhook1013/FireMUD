package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.List;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterReferenceOwner;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import org.junit.jupiter.api.Test;

class OrdinaryDevGameSessionRosterReadRegistrationTest {
  @Test
  void onlyTheThreeEntityReadsAreRegistered() {
    var definition =
        OrdinaryDevGameSessionRosterReadRegistration.methods(
            mock(CanonicalPublishedPlayerRouteReadService.class),
            mock(CanonicalGameplayRosterReferenceOwner.class));
    var policy = GrpcRequestBytePolicy.ordinaryDevGameSessionPreseededRosterReads();
    assertThatCode(() -> policy.requireExactlyRegistered(List.of(definition)))
        .doesNotThrowAnyException();
    assertThat(definition.getMethods()).hasSize(3);
    assertThat(policy.transportMaximumBytes()).isEqualTo(4096);
  }

  @Test
  void disabledForeignOrPublicListenerIsRefused() {
    for (var refused :
        List.of(
            List.of("false", "playable-dev", "127.0.0.1:19002"),
            List.of("true", "dev", "127.0.0.1:19002"),
            List.of("true", "playable-dev", "0.0.0.0:19002"))) {
      assertThatThrownBy(() ->
              OrdinaryDevGameSessionRosterReadRegistration.createUnstarted(
                  Boolean.parseBoolean(refused.get(0)),
                  refused.get(1),
                  refused.get(2),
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
}
