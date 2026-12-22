package net.firedevops.firemud.gamedesign.service.impl;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.account.StartSessionRedeemedOperationProjectionClient;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence.OriginalOperation;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence.Request;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorRequest;

/** A selector is not authority: both source owners must revalidate the same original operation. */
public final class PendingWorldLaunchReadAuthorizer {
  private final String namespace;
  private final StartSessionRedeemedOperationProjectionClient accountOwner;
  private final CanonicalGameInstanceLaunchAssociationClient gameSessionOwner;

  public PendingWorldLaunchReadAuthorizer(
      String namespace,
      StartSessionRedeemedOperationProjectionClient accountOwner,
      CanonicalGameInstanceLaunchAssociationClient gameSessionOwner) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Canonical workload namespace required");
    }
    this.namespace = namespace;
    this.accountOwner = Objects.requireNonNull(accountOwner);
    this.gameSessionOwner = Objects.requireNonNull(gameSessionOwner);
  }

  void verify(GetLaunchDescriptorRequest request) {
    var scope = request.getWorldPendingOperation();
    if (!request.hasWorldPendingOperation() || !scope.getUnknownFields().asMap().isEmpty()) {
      throw new IllegalArgumentException("Exact pending original World operation required");
    }
    var original =
        new OriginalOperation(
            scope.getPostAuthorizationExecutionTuple().toByteArray(),
            canonicalUuid(scope.getOwnerMutationId()),
            canonicalUuid(scope.getOwnerAttemptId()),
            scope.getOwnerFence());
    var tuple =
        StartSessionPostAuthorizationExecutionTuple.decode(
            original.originalPostAuthorizationTuple());
    var selector =
        new Request(
            UUID.randomUUID(),
            namespace,
            canonicalUuid(request.getCanonicalTenantId()),
            request.getWorldSlug(),
            canonicalUuid(scope.getGameInstanceUuid()),
            request.getControlPlaneRequestId(),
            scope.getLaunchDescriptorId(),
            request.getExpectedRequestDigest(),
            request.getExpectedResultDigest(),
            scope.getReleaseAttestationEvidenceDigest(),
            original);
    var authority = tuple.preAuthorizationTuple().action().scope();
    if (!namespace.equals(authority.targetNamespace())
        || !selector.canonicalTenantId().equals(authority.tenantId())
        || !selector.controlPlaneRequestId().equals(tuple.controlPlaneRequestId())) {
      throw new IllegalArgumentException("Pending operation differs from its immutable selector");
    }
    accountOwner.read(tuple, original.ownerAttemptId(), original.ownerFence());
    gameSessionOwner.verifyPendingWorldLaunchRead(selector);
  }

  private static UUID canonicalUuid(String value) {
    UUID uuid = UUID.fromString(value);
    if (!uuid.toString().equals(value)
        || (uuid.getMostSignificantBits() == 0 && uuid.getLeastSignificantBits() == 0)) {
      throw new IllegalArgumentException("Canonical non-nil UUID required");
    }
    return uuid;
  }
}
