package net.firedevops.firemud.worldmanagement.tenant;

import com.google.protobuf.ByteString;
import java.util.UUID;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence.OriginalOperation;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest;
import net.firedevops.firemud.gamedesign.v1.WorldPendingLaunchReadScope;

/** Adds the original owner selector; Game Design independently verifies all its fields. */
final class WorldPendingLaunchReadRequest {
  private WorldPendingLaunchReadRequest() {}

  static GetLaunchDescriptorRequest bind(
      GetLaunchDescriptorRequest request,
      UUID instance,
      String descriptorId,
      String releaseDigest,
      OriginalOperation original) {
    if (original == null) return request; // Existing unscoped call remains denied by Game Design.
    return request.toBuilder()
        .setWorldPendingOperation(
            WorldPendingLaunchReadScope.newBuilder()
                .setGameInstanceUuid(instance.toString())
                .setLaunchDescriptorId(descriptorId)
                .setReleaseAttestationEvidenceDigest(releaseDigest)
                .setPostAuthorizationExecutionTuple(
                    ByteString.copyFrom(original.originalPostAuthorizationTuple()))
                .setOwnerMutationId(original.ownerMutationId().toString())
                .setOwnerAttemptId(original.ownerAttemptId().toString())
                .setOwnerFence(original.ownerFence()))
        .build();
  }
}
