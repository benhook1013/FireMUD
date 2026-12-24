package net.firedevops.firemud.worldmanagement.tenant;

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.SourceReceipt;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProofCodec;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.Request;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHoldState;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidence;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider.RetryableFixtureOwnerReadException;
import net.firedevops.firemud.worldmanagement.v1.AcquireCanonicalInitialAdmissionHoldRequest;
import net.firedevops.firemud.worldmanagement.v1.AcquireCanonicalInitialAdmissionHoldResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldIdentityRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldIdentityResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldStateRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldStateResponse;
import net.firedevops.firemud.worldmanagement.v1.SettleCanonicalInitialAdmissionHoldRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleCanonicalInitialAdmissionHoldResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInitialAdmissionHoldServiceGrpc;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.TooManyRowsException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Same-namespace Game Session boundary for canonical World holds. */
public final class WorldCanonicalInitialAdmissionHoldGrpcService
    extends WorldCanonicalInitialAdmissionHoldServiceGrpc
        .WorldCanonicalInitialAdmissionHoldServiceImplBase {
  private static final int MAX_REQUEST_BYTES = 64 * 1024;
  private static final int MAX_IDENTITY_BYTES = 64 * 1024;
  private static final int MAX_LIFECYCLE_REQUEST_BYTES = 64 * 1024;

  private final WorldCanonicalInitialAdmissionHoldOwner owner;
  private final String trustedNamespace;
  private final Predicate<UUID> retainsEligibleAssociation;
  private final RunOwnedCanonicalWorldLaunchEvidenceProvider fixtureSources;
  private final boolean ordinarySettlement;

  public WorldCanonicalInitialAdmissionHoldGrpcService(
      WorldCanonicalInitialAdmissionHoldOwner owner,
      @Value("${firemud.grpc.workload-namespace:}") String trustedNamespace) {
    this(owner, trustedNamespace, ignored -> true, null, false);
  }

  public static WorldCanonicalInitialAdmissionHoldGrpcService forRunOwnedFixture(
      WorldCanonicalInitialAdmissionHoldOwner owner,
      WorldCanonicalInstanceAssociationRepository associations,
      String trustedNamespace) {
    return forRunOwnedFixture(owner, associations, trustedNamespace, null);
  }

  public static WorldCanonicalInitialAdmissionHoldGrpcService forRunOwnedFixture(
      WorldCanonicalInitialAdmissionHoldOwner owner,
      WorldCanonicalInstanceAssociationRepository associations,
      String trustedNamespace,
      RunOwnedCanonicalWorldLaunchEvidenceProvider fixtureSources) {
    Objects.requireNonNull(associations, "associations");
    return new WorldCanonicalInitialAdmissionHoldGrpcService(
        owner,
        trustedNamespace,
        id ->
            associations
                .readOwnerAssociation(id)
                .filter(WorldCanonicalInstanceAssociation::isRunOwnedFixture)
                .isPresent(),
        fixtureSources,
        false);
  }

  WorldCanonicalInitialAdmissionHoldGrpcService(
      WorldCanonicalInitialAdmissionHoldOwner owner,
      String trustedNamespace,
      RunOwnedCanonicalWorldLaunchEvidenceProvider fixtureSources) {
    this(owner, trustedNamespace, ignored -> true, Objects.requireNonNull(fixtureSources), false);
  }

  /** Selects only the immutable authored association; never promotes fixture holds. */
  public static WorldCanonicalInitialAdmissionHoldGrpcService forAuthored(
      WorldCanonicalInitialAdmissionHoldOwner owner,
      WorldCanonicalInstanceAssociationRepository associations,
      String trustedNamespace) {
    Objects.requireNonNull(associations, "associations");
    return new WorldCanonicalInitialAdmissionHoldGrpcService(
        owner,
        trustedNamespace,
        id ->
            associations
                .readOwnerAssociation(id)
                .filter(association -> !association.isRunOwnedFixture())
                .isPresent(),
        null,
        DevOperatorAction.NAMESPACE.equals(trustedNamespace));
  }

  private WorldCanonicalInitialAdmissionHoldGrpcService(
      WorldCanonicalInitialAdmissionHoldOwner owner,
      String trustedNamespace,
      Predicate<UUID> retainsEligibleAssociation,
      RunOwnedCanonicalWorldLaunchEvidenceProvider fixtureSources,
      boolean ordinarySettlement) {
    this.retainsEligibleAssociation = retainsEligibleAssociation;
    this.owner = Objects.requireNonNull(owner, "owner");
    if (!GrpcPeerIdentity.isValidNamespace(trustedNamespace)) {
      throw new IllegalArgumentException("World workload namespace is invalid");
    }
    this.trustedNamespace = trustedNamespace;
    this.fixtureSources = fixtureSources;
    this.ordinarySettlement = ordinarySettlement;
  }

  @Override
  public void acquireCanonicalInitialAdmissionHold(
      AcquireCanonicalInitialAdmissionHoldRequest request,
      StreamObserver<AcquireCanonicalInitialAdmissionHoldResponse> responseObserver) {
    if (!requireAuthenticatedGameSessionPeer(responseObserver)) return;
    if (!requireIndependentOwnerOperation(responseObserver)) return;

    Request holdRequest;
    WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest;
    SourceReceipt fixture;
    try {
      fixture = requireConfiguredFixturePeer();
      requireNoUnknownFields(request, "AcquireCanonicalInitialAdmissionHoldRequest");
      holdRequest = decodeHoldRequest(request.getCanonicalHoldRequestBytes());
      lifecycleRequest = decodeLifecycleRequest(request.getCanonicalLifecycleReadRequestBytes());
      requireTrustedNamespace(holdRequest.targetNamespace());
      requireSameTarget(holdRequest, lifecycleRequest);
      requireFixtureTarget(fixture, holdRequest, lifecycleRequest);
    } catch (StatusRuntimeException rejected) {
      responseObserver.onError(rejected);
      return;
    } catch (IllegalArgumentException malformed) {
      fail(responseObserver, Status.INVALID_ARGUMENT, "Canonical World hold request is malformed");
      return;
    } catch (NamespaceMismatchException unauthorized) {
      fail(responseObserver, Status.PERMISSION_DENIED, "World hold namespace is not authorized");
      return;
    }

    try {
      requireEligibleAssociation(holdRequest);
      HoldIdentity identity;
      if (fixture != null && owner.readIdentity(holdRequest).isPresent()) {
        // The exact authenticated fixture receipt and retained request select replay only.
        // The owner still rechecks the lifecycle association and hold under its write lock.
        identity = owner.replayAcquire(holdRequest, lifecycleRequest);
      } else {
        if (fixture != null) {
          requireFreshFixtureAllocation(fixture, holdRequest);
        }
        identity = owner.acquire(holdRequest, lifecycleRequest);
      }
      responseObserver.onNext(
          AcquireCanonicalInitialAdmissionHoldResponse.newBuilder()
              .setHoldIdentityBytes(ByteString.copyFrom(identity.canonicalBytes()))
              .build());
      responseObserver.onCompleted();
    } catch (StatusRuntimeException rejected) {
      responseObserver.onError(rejected);
    } catch (WorldCanonicalInitialAdmissionHoldRepository.HoldConflictException conflict) {
      fail(
          responseObserver,
          Status.ALREADY_EXISTS,
          "A canonical World hold already owns this realm");
    } catch (WorldRuntimeInstallationRegistry.RegistryUnavailableException refused) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Current first-walk registration is unavailable");
    } catch (WorldCanonicalInitialAdmissionHoldRepository.InvalidHoldEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World hold evidence is inconsistent");
    } catch (
        WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World association is inconsistent");
    } catch (
        WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World lifecycle evidence is inconsistent");
    } catch (CannotCreateTransactionException | DataAccessResourceFailureException unavailable) {
      fail(responseObserver, Status.UNAVAILABLE, "Canonical World hold storage is unavailable");
    } catch (TooManyRowsException inconsistent) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World hold evidence is inconsistent");
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      fail(
          responseObserver,
          WorldPreparationStorageFailureStatus.from(storageFailure),
          "Canonical World hold storage operation failed");
    } catch (RuntimeException failure) {
      fail(responseObserver, Status.INTERNAL, "Canonical World hold acquisition failed", failure);
    }
  }

  @Override
  public void readCanonicalInitialAdmissionHoldIdentity(
      ReadCanonicalInitialAdmissionHoldIdentityRequest request,
      StreamObserver<ReadCanonicalInitialAdmissionHoldIdentityResponse> responseObserver) {
    if (!requireAuthenticatedGameSessionPeer(responseObserver)) return;
    if (!requireIndependentOwnerOperation(responseObserver)) return;

    Request holdRequest;
    UUID readRequestId;
    try {
      SourceReceipt fixture = requireConfiguredFixturePeer();
      requireNoUnknownFields(request, "ReadCanonicalInitialAdmissionHoldIdentityRequest");
      readRequestId = parseReadRequestId(request.getReadRequestId());
      holdRequest = decodeHoldRequest(request.getCanonicalHoldRequestBytes());
      requireTrustedNamespace(holdRequest.targetNamespace());
      requireFixtureTarget(fixture, holdRequest, null);
      requireFixtureReadCorrelation(fixture, readRequestId);
    } catch (StatusRuntimeException rejected) {
      responseObserver.onError(rejected);
      return;
    } catch (IllegalArgumentException malformed) {
      fail(
          responseObserver,
          Status.INVALID_ARGUMENT,
          "Canonical World hold identity request is malformed");
      return;
    } catch (NamespaceMismatchException unauthorized) {
      fail(responseObserver, Status.PERMISSION_DENIED, "World hold namespace is not authorized");
      return;
    }

    try {
      requireEligibleAssociation(holdRequest);
      HoldIdentity identity = owner.readIdentity(holdRequest).orElse(null);
      if (identity == null) {
        fail(
            responseObserver,
            Status.NOT_FOUND,
            "No exact canonical World hold identity is retained");
        return;
      }
      responseObserver.onNext(
          ReadCanonicalInitialAdmissionHoldIdentityResponse.newBuilder()
              .setReadRequestId(readRequestId.toString())
              .setHoldIdentityBytes(ByteString.copyFrom(identity.canonicalBytes()))
              .build());
      responseObserver.onCompleted();
    } catch (WorldCanonicalInitialAdmissionHoldRepository.InvalidHoldEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World hold identity is inconsistent");
    } catch (
        WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World association is inconsistent");
    } catch (
        WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World lifecycle evidence is inconsistent");
    } catch (CannotCreateTransactionException | DataAccessResourceFailureException unavailable) {
      fail(responseObserver, Status.UNAVAILABLE, "Canonical World hold storage is unavailable");
    } catch (TooManyRowsException inconsistent) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World hold identity is inconsistent");
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      fail(
          responseObserver,
          WorldPreparationStorageFailureStatus.from(storageFailure),
          "Canonical World hold storage operation failed");
    } catch (RuntimeException failure) {
      fail(responseObserver, Status.INTERNAL, "Canonical World hold identity read failed", failure);
    }
  }

  @Override
  public void readCanonicalInitialAdmissionHoldState(
      ReadCanonicalInitialAdmissionHoldStateRequest request,
      StreamObserver<ReadCanonicalInitialAdmissionHoldStateResponse> responseObserver) {
    if (!requireAuthenticatedGameSessionPeer(responseObserver)) return;
    if (!requireIndependentOwnerOperation(responseObserver)) return;

    HoldIdentity identity;
    WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest;
    UUID readRequestId;
    try {
      SourceReceipt fixture = requireConfiguredFixturePeer();
      requireNoUnknownFields(request, "ReadCanonicalInitialAdmissionHoldStateRequest");
      readRequestId = parseReadRequestId(request.getReadRequestId());
      identity = decodeHoldIdentity(request.getHoldIdentityBytes());
      lifecycleRequest = decodeLifecycleRequest(request.getCanonicalLifecycleReadRequestBytes());
      requireTrustedNamespace(identity.request().targetNamespace());
      requireSameTarget(identity.request(), lifecycleRequest);
      if (!readRequestId.equals(lifecycleRequest.readRequestId())) {
        throw new IllegalArgumentException(
            "Lifecycle read request must use the hold-state correlation UUID");
      }
      requireFixtureTarget(fixture, identity.request(), lifecycleRequest);
      requireFixtureReadCorrelation(fixture, readRequestId);
    } catch (StatusRuntimeException rejected) {
      responseObserver.onError(rejected);
      return;
    } catch (IllegalArgumentException malformed) {
      fail(
          responseObserver,
          Status.INVALID_ARGUMENT,
          "Canonical World hold state request is malformed");
      return;
    } catch (NamespaceMismatchException unauthorized) {
      fail(responseObserver, Status.PERMISSION_DENIED, "World hold namespace is not authorized");
      return;
    }

    try {
      requireEligibleAssociation(identity.request());
      WorldCanonicalInitialAdmissionHoldState state =
          owner.readState(identity, lifecycleRequest).orElse(null);
      if (state == null) {
        fail(responseObserver, Status.NOT_FOUND, "No exact canonical World hold state is retained");
        return;
      }
      responseObserver.onNext(
          ReadCanonicalInitialAdmissionHoldStateResponse.newBuilder()
              .setReadRequestId(readRequestId.toString())
              .setHoldStateBytes(ByteString.copyFrom(state.canonicalBytes()))
              .build());
      responseObserver.onCompleted();
    } catch (WorldCanonicalInitialAdmissionHoldRepository.InvalidHoldEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World hold state is inconsistent");
    } catch (
        WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World association is inconsistent");
    } catch (
        WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World lifecycle evidence is inconsistent");
    } catch (CannotCreateTransactionException | DataAccessResourceFailureException unavailable) {
      fail(responseObserver, Status.UNAVAILABLE, "Canonical World hold storage is unavailable");
    } catch (TooManyRowsException inconsistent) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World hold state is inconsistent");
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      fail(
          responseObserver,
          WorldPreparationStorageFailureStatus.from(storageFailure),
          "Canonical World hold storage operation failed");
    } catch (RuntimeException failure) {
      fail(responseObserver, Status.INTERNAL, "Canonical World hold state read failed", failure);
    }
  }

  /**
   * Settles one authored ordinary-dev hold from World's own read of the Game Session terminal. The
   * caller names only the hold; a pending or unreadable terminal leaves it pending.
   */
  @Override
  public void settleCanonicalInitialAdmissionHold(
      SettleCanonicalInitialAdmissionHoldRequest request,
      StreamObserver<SettleCanonicalInitialAdmissionHoldResponse> responseObserver) {
    if (!requireAuthenticatedGameSessionPeer(responseObserver)) return;
    if (!requireIndependentOwnerOperation(responseObserver)) return;
    if (!ordinarySettlement) {
      fail(responseObserver, Status.PERMISSION_DENIED, "World hold settlement is not available");
      return;
    }

    HoldIdentity identity;
    UUID settlementRequestId;
    try {
      requireNoUnknownFields(request, "SettleCanonicalInitialAdmissionHoldRequest");
      settlementRequestId = parseReadRequestId(request.getSettlementRequestId());
      identity = decodeHoldIdentity(request.getHoldIdentityBytes());
      requireTrustedNamespace(identity.request().targetNamespace());
    } catch (IllegalArgumentException malformed) {
      fail(
          responseObserver,
          Status.INVALID_ARGUMENT,
          "Canonical World hold settlement request is malformed");
      return;
    } catch (NamespaceMismatchException unauthorized) {
      fail(responseObserver, Status.PERMISSION_DENIED, "World hold namespace is not authorized");
      return;
    }

    GameSessionCanonicalInitialAdmissionOwnerProof proof;
    try {
      requireEligibleAssociation(identity.request());
      if (!owner.readIdentity(identity.request()).filter(identity::equals).isPresent()) {
        fail(
            responseObserver,
            Status.NOT_FOUND,
            "No exact canonical World hold identity is retained");
        return;
      }
      proof = owner.settleFromAuthenticatedOwnerRead(identity);
    } catch (StatusRuntimeException unavailable) {
      fail(responseObserver, Status.UNAVAILABLE, "Game Session admission terminal is unavailable");
      return;
    } catch (WorldCanonicalInitialAdmissionHoldRepository.InvalidHoldEvidenceException
        | WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException
        | WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException
        | TooManyRowsException invalid) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Canonical World hold settlement evidence is inconsistent");
      return;
    } catch (CannotCreateTransactionException | DataAccessResourceFailureException unavailable) {
      fail(responseObserver, Status.UNAVAILABLE, "Canonical World hold storage is unavailable");
      return;
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      fail(
          responseObserver,
          WorldPreparationStorageFailureStatus.from(storageFailure),
          "Canonical World hold storage operation failed");
      return;
    } catch (RuntimeException failure) {
      fail(responseObserver, Status.INTERNAL, "Canonical World hold settlement failed", failure);
      return;
    }
    if (proof.outcome() == GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.PENDING) {
      fail(
          responseObserver,
          Status.FAILED_PRECONDITION,
          "Game Session initial admission is still pending");
      return;
    }
    responseObserver.onNext(
        SettleCanonicalInitialAdmissionHoldResponse.newBuilder()
            .setSettlementRequestId(settlementRequestId.toString())
            .setOwnerProofBytes(
                ByteString.copyFrom(
                    GameSessionCanonicalInitialAdmissionOwnerProofCodec.canonicalBytes(proof)))
            .build());
    responseObserver.onCompleted();
  }

  private void requireEligibleAssociation(Request request) {
    // Classification comes from the immutable World-owned association, not
    // the caller. The owner still validates all binding and lifecycle evidence.
    if (!retainsEligibleAssociation.test(request.canonicalGameInstanceId())) {
      throw new WorldCanonicalInstanceAssociationRepository.InvalidAssociationEvidenceException(
          "An eligible canonical World association is not retained");
    }
  }

  private boolean requireAuthenticatedGameSessionPeer(StreamObserver<?> responseObserver) {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    if (peer == null) {
      fail(
          responseObserver,
          Status.UNAUTHENTICATED,
          "An authenticated workload identity is required");
      return false;
    }
    if (peer.isService("game-session-service")
        && peer.isInNamespace(trustedNamespace)
        && !SessionContext.hasAuthenticatedCallerContext()) {
      return true;
    }
    fail(
        responseObserver,
        Status.PERMISSION_DENIED,
        "Only the verified same-namespace Game Session workload without end-user context is"
            + " allowed");
    return false;
  }

  private SourceReceipt requireConfiguredFixturePeer() {
    if (fixtureSources == null) {
      return null;
    }
    GrpcPeerCertificateEvidence certificate = GrpcPeerCertificateEvidence.current();
    if (certificate == null) {
      throw fixedFixturePeerRequired();
    }

    SourceReceipt receipt;
    try {
      receipt = fixtureSources.requireConfiguredFixtureReceipt();
    } catch (IllegalArgumentException unavailable) {
      throw Status.UNAVAILABLE
          .withDescription("Run-owned World fixture receipt is unavailable")
          .asRuntimeException();
    }
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    if (!peer.uri().equals(receipt.gameSessionUriSan())
        || !certificate.leafSha256().equals(receipt.gameSessionLeafSha256())) {
      throw fixedFixturePeerRequired();
    }
    return receipt;
  }

  private static StatusRuntimeException fixedFixturePeerRequired() {
    return Status.PERMISSION_DENIED
        .withDescription("World fixture holds require the exact configured Game Session peer")
        .asRuntimeException();
  }

  private static void requireFixtureTarget(
      SourceReceipt receipt,
      Request request,
      WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest) {
    if (receipt == null) {
      return;
    }
    var source = receipt.sourceEvidence();
    if (!request.targetNamespace().equals(source.targetNamespace())
        || !request.canonicalTenantId().equals(source.canonicalTenantId())
        || !request.worldSlug().equals(source.worldSlug())
        || !request
            .canonicalVersionId()
            .toString()
            .equals(receipt.launchReadEvidence().publishedReleaseBundle().getCanonicalVersionId())
        || !request
            .initialAdmissionRequestId()
            .equals("run-owned-fixture-" + receipt.fixtureOperationId())
        || request.initialAdmissionOrigin() != InitialAdmissionOrigin.NO_PRIOR_POINTER
        || (lifecycleRequest != null
            && !lifecycleRequest
                .expectedReleaseAttestationDigest()
                .equals(receipt.fixturePolicySeal().evidenceDigest()))) {
      throw Status.PERMISSION_DENIED
          .withDescription("World hold differs from the configured fixture receipt")
          .asRuntimeException();
    }
  }

  private static void requireFixtureReadCorrelation(SourceReceipt receipt, UUID readRequestId) {
    if (receipt != null && readRequestId.toString().equals(receipt.fixtureOperationId())) {
      throw new IllegalArgumentException("Fixture operation is not a fresh hold read correlation");
    }
  }

  private void requireFreshFixtureAllocation(SourceReceipt receipt, Request request) {
    RunOwnedCanonicalWorldLaunchEvidence evidence;
    try {
      evidence = fixtureSources.requireAuthenticatedEvidence();
    } catch (RetryableFixtureOwnerReadException unavailable) {
      throw Status.fromCode(unavailable.code())
          .withDescription("World fixture owner read temporarily unavailable")
          .asRuntimeException();
    } catch (StatusRuntimeException | IllegalArgumentException unavailable) {
      throw Status.UNAVAILABLE
          .withDescription("Authenticated World fixture allocation is unavailable")
          .asRuntimeException();
    }
    var allocation = evidence.gameSessionAssociation();
    if (!receipt.fixturePolicySeal().equals(evidence.sourceReceipt().fixturePolicySeal())
        || !request.canonicalGameInstanceId().equals(allocation.gameInstanceUuid())
        || !request.realmId().equals(allocation.canonicalRealmId())
        || !request.playableStateNamespaceId().equals(allocation.playableStateNamespaceId())
        || !request.playableStateScope().equals(evidence.capability().stateScope())
        || request.expectedCatalogRevision() != allocation.catalogRevision()) {
      throw Status.FAILED_PRECONDITION
          .withDescription("World hold differs from the authenticated fixture allocation")
          .asRuntimeException();
    }
  }

  private static boolean requireIndependentOwnerOperation(StreamObserver<?> responseObserver) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        && !TransactionSynchronizationManager.isSynchronizationActive()) {
      return true;
    }
    fail(
        responseObserver,
        Status.FAILED_PRECONDITION,
        "Canonical World hold operations require an independent owner transaction");
    return false;
  }

  private void requireTrustedNamespace(String targetNamespace) {
    if (!trustedNamespace.equals(targetNamespace)) {
      throw new NamespaceMismatchException();
    }
  }

  private static Request decodeHoldRequest(ByteString bytes) {
    if (bytes.isEmpty() || bytes.size() > MAX_REQUEST_BYTES) {
      throw new IllegalArgumentException("Canonical hold request bytes are absent or too large");
    }
    return Request.fromStored(bytes.toByteArray());
  }

  private static HoldIdentity decodeHoldIdentity(ByteString bytes) {
    if (bytes.isEmpty() || bytes.size() > MAX_IDENTITY_BYTES) {
      throw new IllegalArgumentException("Canonical hold identity bytes are absent or too large");
    }
    return HoldIdentity.fromStored(bytes.toByteArray());
  }

  private static WorldCanonicalInstanceLifecycleEvidence.Request decodeLifecycleRequest(
      ByteString bytes) {
    if (bytes.isEmpty() || bytes.size() > MAX_LIFECYCLE_REQUEST_BYTES) {
      throw new IllegalArgumentException(
          "Canonical lifecycle request bytes are absent or too large");
    }
    return WorldCanonicalInstanceLifecycleEvidence.Request.fromStored(bytes.toByteArray());
  }

  private static UUID parseReadRequestId(String value) {
    try {
      UUID parsed = UUID.fromString(value);
      if (new UUID(0L, 0L).equals(parsed) || !parsed.toString().equals(value)) {
        throw new IllegalArgumentException("Read request ID must be a canonical non-nil UUID");
      }
      return parsed;
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException(
          "Read request ID must be a canonical non-nil UUID", invalid);
    }
  }

  private static void requireSameTarget(
      Request holdRequest, WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest) {
    if (!holdRequest.targetNamespace().equals(lifecycleRequest.targetNamespace())
        || !holdRequest.canonicalTenantId().equals(lifecycleRequest.canonicalTenantId())
        || !holdRequest.worldSlug().equals(lifecycleRequest.worldSlug())
        || !holdRequest.canonicalGameInstanceId().equals(lifecycleRequest.canonicalGameInstanceId())
        || !holdRequest
            .playableStateNamespaceId()
            .equals(lifecycleRequest.playableStateNamespaceId())
        || !holdRequest.playableStateScope().equals(lifecycleRequest.playableStateScope())
        || !holdRequest.canonicalVersionId().equals(lifecycleRequest.canonicalVersionId())) {
      throw new IllegalArgumentException(
          "Lifecycle request differs from the complete canonical World hold target");
    }
  }

  private static void requireNoUnknownFields(Message message, String label) {
    if (!message.getUnknownFields().asMap().isEmpty()) {
      throw new IllegalArgumentException(label + " contains unsupported fields");
    }
  }

  private static void fail(StreamObserver<?> responseObserver, Status status, String description) {
    responseObserver.onError(status.withDescription(description).asRuntimeException());
  }

  private static void fail(
      StreamObserver<?> responseObserver, Status status, String description, Throwable cause) {
    responseObserver.onError(
        status.withDescription(description).withCause(cause).asRuntimeException());
  }

  private static void fail(
      StreamObserver<?> responseObserver, Status.Code code, String description) {
    fail(responseObserver, Status.fromCode(code), description);
  }

  private static final class NamespaceMismatchException extends RuntimeException {}
}
