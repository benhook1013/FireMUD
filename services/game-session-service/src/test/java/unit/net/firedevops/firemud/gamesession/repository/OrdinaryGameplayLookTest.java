package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Deadline;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamelogic.v1.LookExit;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.OrdinaryLookClient;
import net.firedevops.firemud.gamesession.command.text.LookTextRenderer;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner.VerifiedAdmission;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OrdinaryGameplayLookTest {
  private static final UUID REGION = UUID.randomUUID();
  private static final UUID SESSION = UUID.randomUUID();
  private final VerifiedAdmission admission = mock(VerifiedAdmission.class);
  private final CanonicalGameplayBindingIdentity identity =
      mock(CanonicalGameplayBindingIdentity.class);
  private final MovementBinding binding = mock(MovementBinding.class);
  private final OrdinaryLookClient gameLogic = mock(OrdinaryLookClient.class);
  private final Deadline deadline = Deadline.after(5, TimeUnit.SECONDS);
  private final OrdinaryGameplayLook look =
      new OrdinaryGameplayLook((selected, limit) -> binding, gameLogic);
  private final CanonicalInitialPlayerLocationRequest placement =
      CanonicalInitialPlayerLocationRequest.newBuilder()
          .setSchemaVersion(1)
          .setCharacterUuid(UUID.randomUUID().toString())
          .build();

  @BeforeEach
  void sameAdmission() {
    var accountId = UUID.randomUUID();
    when(admission.accountId()).thenReturn(accountId);
    when(identity.accountId()).thenReturn(accountId);
    var tenantId = UUID.randomUUID();
    when(admission.tenantId()).thenReturn(tenantId);
    when(identity.tenantId()).thenReturn(tenantId);
    var characterId = UUID.randomUUID();
    when(admission.characterId()).thenReturn(characterId);
    when(identity.characterId()).thenReturn(characterId);
    var gameInstanceId = UUID.randomUUID();
    when(admission.gameInstanceId()).thenReturn(gameInstanceId);
    when(identity.gameInstanceId()).thenReturn(gameInstanceId);
    var playableStateNamespaceId = UUID.randomUUID();
    when(admission.playableStateNamespaceId()).thenReturn(playableStateNamespaceId);
    when(identity.playableStateNamespaceId()).thenReturn(playableStateNamespaceId);
    when(admission.regionId()).thenReturn(REGION);
    when(identity.regionId()).thenReturn(REGION);
    when(admission.sessionId()).thenReturn(SESSION);
    when(identity.sessionId()).thenReturn(SESSION.toString());
    when(binding.identity()).thenReturn(identity);
    when(binding.requirePlacementRequest()).thenReturn(placement);
  }

  @Test
  void asksWithTheRetainedPlacementAndRendersLikeEveryOtherLook() {
    var result =
        LookResult.newBuilder()
            .setRoomName("Mill Pond")
            .setLongDescription("Still water.")
            .addExits(LookExit.newBuilder().setLabel("north"))
            .build();
    when(gameLogic.look(placement, REGION, "", deadline)).thenReturn(result);

    assertThat(look.look(admission, deadline))
        .isEqualTo(new LookTextRenderer().toPlayerOutput(result));
    verify(gameLogic).look(placement, REGION, "", deadline);
  }

  @Test
  void refusesABindingOfAnyOtherAdmission() {
    when(identity.sessionId()).thenReturn(UUID.randomUUID().toString());
    refused();
    sameAdmission();
    when(identity.characterId()).thenReturn(UUID.randomUUID());
    refused();
    sameAdmission();
    when(identity.gameInstanceId()).thenReturn(UUID.randomUUID());
    refused();
    sameAdmission();
    when(identity.regionId()).thenReturn(UUID.randomUUID());
    refused();
    sameAdmission();
    when(identity.accountId()).thenReturn(UUID.randomUUID());
    refused();
    sameAdmission();
    when(identity.tenantId()).thenReturn(UUID.randomUUID());
    refused();
    sameAdmission();
    when(identity.playableStateNamespaceId()).thenReturn(UUID.randomUUID());
    refused();
    verifyNoInteractions(gameLogic);
  }

  @Test
  void passesOnAFailedRead() {
    when(gameLogic.look(any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("unavailable"));
    assertThatThrownBy(() -> look.look(admission, deadline)).hasMessage("unavailable");
  }

  private void refused() {
    assertThatThrownBy(() -> look.look(admission, deadline))
        .isInstanceOf(IllegalStateException.class);
  }
}
