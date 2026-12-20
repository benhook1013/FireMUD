package net.firedevops.firemud.gamesession.service.impl;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence.CurrentGameInstanceStatus;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository.OriginalStartSessionAssociation;
import net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc;
import net.firedevops.firemud.gamesession.v1.GetCanonicalGameInstanceLaunchAssociationRequest;
import net.firedevops.firemud.gamesession.v1.GetCanonicalGameInstanceLaunchAssociationResponse;
import net.firedevops.firemud.gamesession.v1.VerifyPendingWorldLaunchReadResponse;
import org.jooq.exception.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Directly constructible, deliberately unregistered reader for the original Human STARTING owner.
 *
 * <p>The repository performs the exact pending-attempt, immutable-pin, and current-STARTING read.
 * World retains its complete association selector. The exact same-namespace Account workload must
 * additionally bind the complete original tuple and actual mutation, attempt and fence; an Account
 * peer identity alone cannot select an owner row. Neither path accepts end-user context. This
 * observation returns no mutation, continuation, activation, or admission authority.
 */
public final class CanonicalGameInstanceLaunchAssociationReadGrpcService
    extends GameSessionControlPlaneServiceGrpc.GameSessionControlPlaneServiceImplBase {
  private static final String WORLD_MANAGEMENT_SERVICE = "world-management-service";

  private final CanonicalGameInstanceLaunchAssociationRepository repository;
  private final String workloadNamespace;

  public CanonicalGameInstanceLaunchAssociationReadGrpcService(
      CanonicalGameInstanceLaunchAssociationRepository repository, String workloadNamespace) {
    this.repository = Objects.requireNonNull(repository, "repository");
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException("Canonical Game Session workload namespace required");
    }
    this.workloadNamespace = workloadNamespace;
  }

  @Override
  public void getCanonicalGameInstanceLaunchAssociation(
      GetCanonicalGameInstanceLaunchAssociationRequest request,
      StreamObserver<GetCanonicalGameInstanceLaunchAssociationResponse> observer) {
    Objects.requireNonNull(observer, "observer");
    boolean worldCaller = hasExactWorldWorkloadPeer();
    boolean accountCaller = hasExactAccountWorkloadPeer();
    if (!worldCaller && !accountCaller) {
      GrpcPeerIdentity peer = GrpcPeerIdentity.current();
      Status status =
          peer == null
              ? Status.UNAUTHENTICATED.withDescription(
                  "Verified World Management or Account workload required")
              : Status.PERMISSION_DENIED.withDescription(
                  "Exact same-namespace World Management or Account workload required");
      observer.onError(status.asRuntimeException());
      return;
    }

    final CanonicalGameInstanceLaunchAssociationReadEvidence.Request decoded;
    try {
      if (request == null) {
        throw new IllegalArgumentException("Complete launch association selector required");
      }
      decoded = CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromRequest(request);
    } catch (IllegalArgumentException malformed) {
      observer.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Complete canonical launch-association selector required")
              .asRuntimeException());
      return;
    }

    if ((accountCaller && decoded.originalOperation() == null)
        || (worldCaller && decoded.originalOperation() != null)) {
      observer.onError(
          Status.PERMISSION_DENIED
              .withDescription("Exact caller-specific original operation selector required")
              .asRuntimeException());
      return;
    }

    if (!workloadNamespace.equals(decoded.targetNamespace())) {
      observer.onError(
          Status.PERMISSION_DENIED
              .withDescription("Launch-association namespace differs from configured owner")
              .asRuntimeException());
      return;
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Independent Game Session launch snapshot required")
              .asRuntimeException());
      return;
    }

    final GetCanonicalGameInstanceLaunchAssociationResponse response;
    try {
      Optional<OriginalStartSessionAssociation> retained =
          repository.readOriginalStartSessionAssociation(decoded);
      if (retained == null || retained.isEmpty()) {
        observer.onError(
            Status.FAILED_PRECONDITION
                .withDescription("Exact original StartSession launch association is unavailable")
                .asRuntimeException());
        return;
      }

      OriginalStartSessionAssociation original = retained.orElseThrow();
      var association = original.association();
      requireExactOriginalSelection(decoded, original);
      if (association.currentGameInstanceStatus()
          != net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation
              .CurrentGameInstanceStatus.STARTING) {
        throw new IllegalStateException("Original launch association is not currently STARTING");
      }

      var result =
          new CanonicalGameInstanceLaunchAssociationReadEvidence.Result(
              decoded,
              association.playableStateNamespaceId(),
              association.playableStateScope(),
              association.publicProduction(),
              CurrentGameInstanceStatus.valueOf(association.currentGameInstanceStatus().name()),
              association.currentRowVersion(),
              original.ownerAttemptId(),
              original.ownerFence(),
              original.canonicalRealmId(),
              original.catalogRevision(),
              association.launchBindingEvidence());
      response = CanonicalGameInstanceLaunchAssociationReadGrpcCodec.toResponse(result);
    } catch (DataAccessException
        | TransientDataAccessException
        | DataAccessResourceFailureException storageFailure) {
      observer.onError(ownerStorageFailure(storageFailure).asRuntimeException());
      return;
    } catch (RuntimeException incompleteOrConflicting) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Complete exact original StartSession owner evidence is unavailable")
              .asRuntimeException());
      return;
    }

    observer.onNext(response);
    observer.onCompleted();
  }

  /** Verifies one original current STARTING attempt without returning its data to Game Design. */
  @Override
  public void verifyPendingWorldLaunchRead(
      GetCanonicalGameInstanceLaunchAssociationRequest request,
      StreamObserver<VerifyPendingWorldLaunchReadResponse> observer) {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    if (peer == null
        || !("spiffe://firemud/ns/" + workloadNamespace + "/sa/game-design-service")
            .equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    final CanonicalGameInstanceLaunchAssociationReadEvidence.Request selector;
    try {
      selector = CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromRequest(request);
      if (!workloadNamespace.equals(selector.targetNamespace())
          || selector.originalOperation() == null) {
        throw new IllegalArgumentException("Exact pending original operation required");
      }
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    try {
      var original = repository.readOriginalStartSessionAssociation(selector).orElseThrow();
      requireExactOriginalSelection(selector, original);
      if (!"STARTING".equals(original.association().currentGameInstanceStatus().name())) {
        throw new IllegalStateException("Original launch must be STARTING");
      }
    } catch (DataAccessException
        | TransientDataAccessException
        | DataAccessResourceFailureException storageFailure) {
      observer.onError(ownerStorageFailure(storageFailure).asRuntimeException());
      return;
    } catch (RuntimeException conflicting) {
      observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
      return;
    }
    observer.onNext(
        VerifyPendingWorldLaunchReadResponse.newBuilder()
            .setReadRequestId(selector.readRequestId().toString())
            .build());
    observer.onCompleted();
  }

  private static Status classifyStorageFailure(RuntimeException failure) {
    // An explicit driver state takes precedence over a broader persistence wrapper.
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
      if (cause instanceof SQLException sqlFailure) {
        String state = sqlFailure.getSQLState();
        if (state != null && !state.isBlank() && !"00000".equals(state)) {
          return switch (state) {
            case "08001", "08003", "08006", "57P01", "57P02", "57P03" -> Status.UNAVAILABLE;
            default -> Status.INTERNAL;
          };
        }
      }
    }
    return failure instanceof TransientDataAccessException ? Status.UNAVAILABLE : Status.INTERNAL;
  }

  private static Status ownerStorageFailure(RuntimeException failure) {
    Status status = classifyStorageFailure(failure);
    return status.withDescription(
        status == Status.UNAVAILABLE
            ? "Game Session launch owner storage unavailable"
            : "Game Session launch owner storage read failed");
  }

  private boolean hasExactWorldWorkloadPeer() {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    return peer != null
        && WORLD_MANAGEMENT_SERVICE.equals(peer.service())
        && workloadNamespace.equals(peer.namespace())
        && ("spiffe://firemud/ns/" + workloadNamespace + "/sa/" + WORLD_MANAGEMENT_SERVICE)
            .equals(peer.uri())
        && !SessionContext.hasAuthenticatedCallerContext();
  }

  private boolean hasExactAccountWorkloadPeer() {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    return peer != null
        && "account-service".equals(peer.service())
        && workloadNamespace.equals(peer.namespace())
        && ("spiffe://firemud/ns/" + workloadNamespace + "/sa/account-service").equals(peer.uri())
        && !SessionContext.hasAuthenticatedCallerContext();
  }

  private static void requireExactOriginalSelection(
      CanonicalGameInstanceLaunchAssociationReadEvidence.Request selector,
      OriginalStartSessionAssociation original) {
    var association = original.association();
    var binding = association.launchBindingEvidence();
    var descriptor = binding.descriptor();
    var attestation = binding.releaseAttestation();
    var tuple = original.postAuthorizationExecutionTuple();
    var scope = tuple.preAuthorizationTuple().action().scope();
    var target = tuple.preAuthorizationTuple().action().target();

    var operation = selector.originalOperation();
    if (operation != null
        && (!java.util.Arrays.equals(
                operation.originalPostAuthorizationTuple(), tuple.canonicalBytes())
            || !operation.ownerAttemptId().equals(original.ownerAttemptId())
            || operation.ownerFence() != original.ownerFence())) {
      throw new IllegalStateException(
          "Account original operation differs from its actual owner association");
    }
    if (!selector.targetNamespace().equals(association.targetNamespace())
        || !selector.canonicalTenantId().equals(association.canonicalTenantId())
        || !selector.worldSlug().equals(association.worldSlug())
        || !selector.gameInstanceUuid().equals(association.gameInstanceUuid())
        || !selector.controlPlaneRequestId().equals(association.controlPlaneRequestId())
        || !selector.launchDescriptorId().equals(association.launchDescriptorId())
        || !selector.expectedDescriptorRequestDigest().equals(descriptor.requestDigest())
        || !selector.expectedDescriptorResultDigest().equals(descriptor.resultDigest())
        || !selector.expectedReleaseAttestationEvidenceDigest().equals(attestation.evidenceDigest())
        || !selector.controlPlaneRequestId().equals(tuple.controlPlaneRequestId())
        || !selector
            .controlPlaneRequestId()
            .equals(tuple.preAuthorizationTuple().controlPlaneRequestId())
        || !selector.targetNamespace().equals(scope.targetNamespace())
        || !selector.canonicalTenantId().equals(scope.tenantId())
        || target.gameTemplateId() != descriptor.gameTemplateId()) {
      throw new IllegalStateException(
          "Original StartSession tuple or launch association differs from its exact selector");
    }
  }
}
