package net.firedevops.firemud.entitymanagement.items;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.List;
import net.firedevops.firemud.common.command.RegionCommandExamples;
import net.firedevops.firemud.entitymanagement.v1.ReadRegionHealthRequest;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;

class RegionHealthRpcTest {
  @Test
  void malformedPlayerIdentifiersAreInvalidArgumentsBeforeReading() {
    var owner = RegionCommandExamples.TURN.getOwner();
    var player = RegionCommandExamples.NORTH.getPlayer();

    var db = mock(DSLContext.class);
    for (var malformed :
        List.of(
            player.toBuilder().setPlayableStateNamespaceId("not-a-uuid").build(),
            player.toBuilder().setCharacterId("not-a-uuid").build(),
            player.toBuilder().setAccountId("not-a-uuid").build(),
            player.toBuilder().setRealmId("not-a-uuid").build())) {
      var request =
          ReadRegionHealthRequest.newBuilder().setOwner(owner).setPlayer(malformed).build();
      assertThatThrownBy(() -> RegionHealthRpc.read(db, request))
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
    }
    verifyNoInteractions(db);
  }
}
