package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner.CurrentJoin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Account's entitlement and INITIAL barrier for the player of one still current JOIN. */
final class OrdinaryDevCurrentJoinAccountOwner {
  private static final Logger logger =
      LoggerFactory.getLogger(OrdinaryDevCurrentJoinAccountOwner.class);
  private static final long OBSERVATION_SECONDS = 15;

  private final AccountPlayerAdmissionEntitlementClient entitlements;
  private final OrdinaryFirstWalkInitialAccountBarrierObservationSource initial;

  OrdinaryDevCurrentJoinAccountOwner(
      AccountPlayerAdmissionEntitlementClient entitlements,
      OrdinaryFirstWalkInitialAccountBarrierObservationSource initial) {
    this.entitlements = Objects.requireNonNull(entitlements);
    this.initial = Objects.requireNonNull(initial);
  }

  RuntimePlayerAdmissionEntitlementEvidence requireEntitlement(
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      UUID readRequestId,
      BooleanSupplier current) {
    var scope = join.scope();
    var evidence =
        entitlements.read(
            scope, scope.original(), scope.transport(), readRequestId, login, current);
    var facts = evidence.fields();
    if (evidence.isRunOwnedFixtureSource()
        || !evidence.membershipSource().gameplayAdmissionAllowed()
        || !Boolean.TRUE.equals(facts.get("gameplayAvailable"))
        || !Boolean.TRUE.equals(facts.get("allowNewGameplayBindings"))) {
      throw new IllegalStateException("Account does not entitle this player to a new admission");
    }
    return evidence;
  }

  /**
   * Proves the player's INITIAL barrier OPEN for this realm, creating it for a player who has never
   * entered it and finishing one that an interrupted first PLAY left. Until it is recorded as
   * installed, a target that can't be read back may be sent again; after that it is only read.
   */
  void requireInitialOpen(
      CurrentJoin join,
      CanonicalGameplayLoginResult login,
      Identity registration,
      Deadline preparation) {
    var target = join.scope().publicTarget();
    initial.loadTrust();
    var observation = Deadline.after(OBSERVATION_SECONDS, TimeUnit.SECONDS).minimum(preparation);
    var owner = owner(target, registration, observation);
    var proof =
        owner.verifyOrInitialize(
            join.scope().original(),
            login,
            target.canonicalTenantId(),
            target.playableStateNamespaceId(),
            observation);
    if (!(proof instanceof CanonicalGameplayAccountInitialOpenProof.CurrentOpen)) {
      if (proof instanceof CanonicalGameplayAccountInitialOpenProof.Refused refused) {
        logger.warn("INITIAL Account barrier refused reason={}", refused.reason());
      }
      throw new IllegalStateException("The player's INITIAL Account barrier is not OPEN");
    }
  }

  /** The owner that FINAL reads again. {@link #requireInitialOpen} must have pinned its trust. */
  CanonicalGameplayAccountInitialBarrierRedisOwner owner(
      CanonicalPlayableTarget target, Identity registration, Deadline deadline) {
    return initial.owner(
        registration,
        target.canonicalTenantId(),
        target.playableStateNamespaceId(),
        deadline,
        null);
  }
}
