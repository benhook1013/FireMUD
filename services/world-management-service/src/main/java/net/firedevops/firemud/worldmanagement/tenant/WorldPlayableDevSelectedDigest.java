package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.common.publication.PublicationDigestRequestBinding;
import net.firedevops.firemud.common.security.PublicationReadGuard;
import net.firedevops.firemud.worldmanagement.v1.GetDraftDesignDigestRequest;
import net.firedevops.firemud.worldmanagement.v1.GetDraftDesignDigestResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.TooManyRowsException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Exact selected World publication digest from actual immutable owner freeze, not local-key lookup.
 */
final class WorldPlayableDevSelectedDigest {
  private static final String NS = "playable-dev";
  private final WorldPlayableDevAuthoringManualFactory.Target target;
  private final String worldSlug;
  private final WorldAuthoredVersionIdentityRepository identities;
  private final WorldDesignPublicationFenceRepository fence;
  private final WorldSelectedDraftPublicationAuthorizationRepository authorization;

  WorldPlayableDevSelectedDigest(
      WorldPlayableDevAuthoringManualFactory.Target target,
      String worldSlug,
      WorldAuthoredVersionIdentityRepository identities,
      WorldDesignPublicationFenceRepository fence,
      WorldSelectedDraftPublicationAuthorizationRepository authorization) {
    this.target = Objects.requireNonNull(target);
    this.worldSlug = Objects.requireNonNull(worldSlug);
    this.identities = Objects.requireNonNull(identities);
    this.fence = Objects.requireNonNull(fence);
    this.authorization = Objects.requireNonNull(authorization);
  }

  /** Only the generated digest method, never a second full World management service. */
  ServerServiceDefinition bind() {
    return ServerServiceDefinition.builder(WorldManagementServiceGrpc.SERVICE_NAME)
        .addMethod(
            WorldManagementServiceGrpc.getGetDraftDesignDigestMethod(),
            ServerCalls.asyncUnaryCall(this::read))
        .build();
  }

  private void read(
      GetDraftDesignDigestRequest request, StreamObserver<GetDraftDesignDigestResponse> observer) {
    try {
      PublicationReadGuard.configured(NS)
          .requirePublicationRead(PublicationReadGuard.WORLD_MANAGEMENT_DIGEST_METHOD);
    } catch (RuntimeException denied) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    try {
      observer.onNext(readExact(request));
      observer.onCompleted();
    } catch (CannotCreateTransactionException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
    } catch (TooManyRowsException inconsistent) {
      observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      observer.onError(
          Status.fromCode(WorldPreparationStorageFailureStatus.from(storageFailure))
              .withDescription("Selected World digest storage operation failed")
              .asRuntimeException());
    } catch (RuntimeException unresolved) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Exact retained selected World digest unavailable")
              .asRuntimeException());
    }
  }

  GetDraftDesignDigestResponse readExact(GetDraftDesignDigestRequest request) {
    if (request == null
        || !request.getUnknownFields().asMap().isEmpty()
        || request.getScopeCase() != GetDraftDesignDigestRequest.ScopeCase.VERSION_ID
        || !target.tenantId().toString().equals(request.getTenantId())
        || !request.getVersionId().matches("[1-9][0-9]{0,18}")) {
      throw new IllegalArgumentException("Exact selected World digest target required");
    }
    var binding =
        PublicationDigestRequestBinding.forScope(
            PublicationDigestRequestBinding.ScopeKind.FULL_VERSION,
            request.getTenantId(),
            request.getVersionId(),
            request.getBaseVersionId(),
            request.getScriptPatchVersion(),
            request.getPublishRequestId());
    binding.validateSupplied(request.getDerivedWorkflowIdentity(), request.getRequestDigest());
    var mounted =
        identities
            .readByCanonicalTarget(
                NS, target.tenantId(), target.versionId(), target.gameDesignVersionRowId())
            .orElseThrow();
    long row = Long.parseLong(request.getVersionId());
    var identity =
        row == target.gameDesignVersionRowId()
            ? mounted
            : identities
                .readByGameDesignVersion(NS, target.tenantId(), worldSlug, row)
                .filter(next -> mounted.sourceIntakeReceipt().equals(next.sourceIntakeReceipt()))
                .orElseThrow();
    var selectedTarget =
        new WorldPlayableDevAuthoringManualFactory.Target(
            target.tenantId(), identity.canonicalVersionId(), row);
    var intake = identity.sourceIntakeReceipt();
    if (!worldSlug.equals(intake.worldSlug())
        || !"NEW_GAME_ROW".equals(intake.source().provenanceKind())) {
      throw new IllegalStateException("Exact fresh World source required");
    }
    var owner =
        new WorldDesignPublicationFenceEvidence.OwnerBinding(
            NS,
            identity.canonicalTenantId(),
            identity.canonicalVersionId(),
            identity.operationId(),
            identity.gameDesignVersionId(),
            intake.intakeRequestId(),
            intake.operationId(),
            intake.requestDigest(),
            intake.sourceOperationId(),
            intake.sourceEvidenceDigest(),
            intake.receiptDigest());
    var attempt = fence.readCurrentSelectedDigestAttempt(owner, binding).orElseThrow();
    var retained = authorization.readCommitted(attempt).orElseThrow();
    var selected = retained.input().selection();
    var checkpoint = attempt.checkpoint();
    if (!selectedTarget.matches(selected.target())
        || !target.tenantId().equals(selected.intent().canonicalTenantId())
        || !selectedTarget.versionId().equals(selected.intent().canonicalVersionId())
        || !binding.publishRequestId().equals(selected.intent().publishRequestId())
        || !Long.toString(attempt.request().versionStateEpoch())
            .equals(selected.intent().expectedVersionStateEpoch())
        || !selected.selectedCommit().commitId().toString().equals(checkpoint.appliedCommitId())
        || !selected.intent().selectedCommitId().toString().equals(checkpoint.appliedCommitId())
        || checkpoint.digestSchemaVersion() != 4
        || !attempt.equals(fence.readCurrentSelectedDigestAttempt(owner, binding).orElseThrow())) {
      throw new IllegalStateException(
          "Retained World checkpoint differs from original Account selection");
    }
    // Canonical GDS scope is returned with the owner-retained schema-4 digest. Local numeric
    // tenant/version keys never leave this participant or replace its canonical scope identity.
    return GetDraftDesignDigestResponse.newBuilder()
        .setTenantId(binding.tenantId())
        .setVersionId(binding.versionId())
        .setAppliedCommitId(checkpoint.appliedCommitId())
        .setContentDigest(checkpoint.contentDigest())
        .setDigestSchemaVersion(checkpoint.digestSchemaVersion())
        .build();
  }
}
