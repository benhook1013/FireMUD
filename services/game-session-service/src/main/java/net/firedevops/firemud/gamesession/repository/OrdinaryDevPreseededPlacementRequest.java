package net.firedevops.firemud.gamesession.repository;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient.RuntimeActorReference;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;

/** World's placement request for one assigned character. World alone selects the start room. */
final class OrdinaryDevPreseededPlacementRequest {
  private OrdinaryDevPreseededPlacementRequest() {}

  /**
   * The operation id depends only on the immutable assignment, so every PLAY of this character
   * repeats the same placement and reads the same retained result.
   */
  static CanonicalInitialPlayerLocationRequest build(
      CanonicalPlayableTarget target, RuntimeActorReference actor) {
    UUID operation =
        UUID.nameUUIDFromBytes(
            ("firemud:ordinary-dev-placement/v1:" + actor.assignmentUuid())
                .getBytes(StandardCharsets.US_ASCII));
    var request =
        CanonicalInitialPlayerLocationRequest.newBuilder()
            .setSchemaVersion(1)
            .setPlacementOperationUuid(operation.toString())
            .setExpectedTarget(actor.target())
            .setCanonicalAccountUuid(actor.canonicalAccountUuid().toString())
            .setCharacterUuid(actor.characterUuid().toString())
            .setAssignmentUuid(actor.assignmentUuid().toString())
            .setAssignmentIntentDigest(actor.intentDigest())
            .setInitialAdmissionHoldUuid(target.holdId().toString())
            .setInitialAdmissionHoldFence(target.holdFence().toString())
            .setInitialAdmissionRequestId(target.initialAdmissionRequestId())
            .setInitialAdmissionRequestDigest(target.initialAdmissionRequestDigest())
            .setActiveLifecycleEpoch(target.activeWorldEpoch())
            .setTerminalProofDigest(target.ownerProofDigest())
            .setCommittedPointerVersion(target.pointerVersion())
            .setAuditEventId(target.auditEventId())
            .build();
    if (!actor.matchesWorldRequest(request)) {
      throw new IllegalStateException("World placement differs from the assigned character");
    }
    return request;
  }
}
