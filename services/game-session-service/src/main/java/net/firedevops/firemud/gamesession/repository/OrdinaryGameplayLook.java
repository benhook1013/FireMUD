package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.io.IOException;
import java.util.Objects;
import java.util.function.BiFunction;
import net.firedevops.firemud.gamesession.client.OrdinaryLookClient;
import net.firedevops.firemud.gamesession.command.text.LookTextRenderer;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner.VerifiedAdmission;

/**
 * LOOK for one admitted ordinary player. The character, instance and placement come only from the
 * retained admission, never from the client.
 */
final class OrdinaryGameplayLook implements OrdinaryGameplayCommandOwner.Look, AutoCloseable {
  private final BiFunction<VerifiedAdmission, Deadline, MovementBinding> bindings;
  private final OrdinaryLookClient gameLogic;
  private final LookTextRenderer renderer = new LookTextRenderer();

  OrdinaryGameplayLook(
      BiFunction<VerifiedAdmission, Deadline, MovementBinding> bindings,
      OrdinaryLookClient gameLogic) {
    this.bindings = Objects.requireNonNull(bindings, "bindings");
    this.gameLogic = Objects.requireNonNull(gameLogic, "gameLogic");
  }

  void init() throws IOException {
    gameLogic.init();
  }

  @Override
  public PlayerOutput look(VerifiedAdmission admission, Deadline deadline) {
    var binding = bindings.apply(admission, deadline);
    var identity = binding.identity();
    if (!admission.accountId().equals(identity.accountId())
        || !admission.tenantId().equals(identity.tenantId())
        || !admission.characterId().equals(identity.characterId())
        || !admission.gameInstanceId().equals(identity.gameInstanceId())
        || !admission.playableStateNamespaceId().equals(identity.playableStateNamespaceId())
        || !admission.regionId().equals(identity.regionId())
        || !admission.sessionId().toString().equals(identity.sessionId())) {
      throw new IllegalStateException("LOOK admission differs from its retained binding");
    }
    return renderer.toPlayerOutput(
        gameLogic.look(binding.requirePlacementRequest(), identity.regionId(), "", deadline));
  }

  @Override
  public void close() throws IOException {
    gameLogic.close();
  }
}
