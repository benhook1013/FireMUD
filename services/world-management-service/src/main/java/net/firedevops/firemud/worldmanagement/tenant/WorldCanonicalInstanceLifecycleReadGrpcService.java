package net.firedevops.firemud.worldmanagement.tenant;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.worldmanagement.v1.FixtureStartRegion;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureStartRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureStartRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldCanonicalInstanceLifecycleRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadWorldCanonicalInstanceLifecycleResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstanceLifecycleReadServiceGrpc;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.TooManyRowsException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Exact authenticated lifecycle read; explicitly gated, never default-enabled. */
public final class WorldCanonicalInstanceLifecycleReadGrpcService
    extends WorldCanonicalInstanceLifecycleReadServiceGrpc
        .WorldCanonicalInstanceLifecycleReadServiceImplBase {
  private final WorldCanonicalInstanceLifecycleReadRepository repository;
  private final String trustedNamespace;

  private enum Mode {
    ALL,
    FIXTURE_ONLY,
    AUTHORED_ONLY
  }

  private final Mode mode;

  public WorldCanonicalInstanceLifecycleReadGrpcService(
      WorldCanonicalInstanceLifecycleReadRepository repository,
      @Value("${firemud.grpc.workload-namespace:}") String trustedNamespace) {
    this(repository, trustedNamespace, Mode.ALL);
  }

  public static WorldCanonicalInstanceLifecycleReadGrpcService fixtureOnly(
      WorldCanonicalInstanceLifecycleReadRepository repository, String trustedNamespace) {
    return new WorldCanonicalInstanceLifecycleReadGrpcService(
        repository, trustedNamespace, Mode.FIXTURE_ONLY);
  }

  /** Explicit authored-only boundary: no fixture lifecycle or fixture room authority. */
  public static WorldCanonicalInstanceLifecycleReadGrpcService authoredOnly(
      WorldCanonicalInstanceLifecycleReadRepository repository, String trustedNamespace) {
    return new WorldCanonicalInstanceLifecycleReadGrpcService(
        repository, trustedNamespace, Mode.AUTHORED_ONLY);
  }

  private WorldCanonicalInstanceLifecycleReadGrpcService(
      WorldCanonicalInstanceLifecycleReadRepository repository,
      String trustedNamespace,
      Mode mode) {
    this.mode = mode;
    this.repository = Objects.requireNonNull(repository, "repository");
    if (!GrpcPeerIdentity.isValidNamespace(trustedNamespace)) {
      throw new IllegalArgumentException("World workload namespace is invalid");
    }
    this.trustedNamespace = trustedNamespace;
  }

  @Override
  public void readWorldCanonicalInstanceLifecycle(
      ReadWorldCanonicalInstanceLifecycleRequest request,
      StreamObserver<ReadWorldCanonicalInstanceLifecycleResponse> responseObserver) {
    if (!requireAuthenticatedGameSessionPeer(responseObserver)) return;
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      responseObserver.onError(
          Status.FAILED_PRECONDITION
              .withDescription(
                  "Canonical World lifecycle read requires an independent owner operation")
              .asRuntimeException());
      return;
    }

    WorldCanonicalInstanceLifecycleEvidence.Request readRequest;
    try {
      readRequest = WorldCanonicalInstanceLifecycleGrpcCodec.fromRequest(request);
    } catch (IllegalArgumentException invalid) {
      responseObserver.onError(
          Status.INVALID_ARGUMENT
              .withDescription("A complete canonical World lifecycle read request is required")
              .asRuntimeException());
      return;
    }
    if (!trustedNamespace.equals(readRequest.targetNamespace())) {
      responseObserver.onError(
          Status.PERMISSION_DENIED
              .withDescription("World lifecycle namespace must match the authenticated peer")
              .asRuntimeException());
      return;
    }

    WorldCanonicalInstanceLifecycleEvidence evidence;
    try {
      var variant =
          switch (mode) {
            case FIXTURE_ONLY ->
                repository
                    .readRunOwnedFixture(readRequest)
                    .map(
                        WorldCanonicalInstanceLifecycleReadRepository.LifecycleVariant.Fixture::new)
                    .orElse(null);
            case AUTHORED_ONLY ->
                repository
                    .read(readRequest)
                    .map(
                        WorldCanonicalInstanceLifecycleReadRepository.LifecycleVariant.Authored
                            ::new)
                    .orElse(null);
            case ALL -> repository.readLifecycleVariant(readRequest).orElse(null);
          };
      if (variant
          instanceof
          WorldCanonicalInstanceLifecycleReadRepository.LifecycleVariant.Fixture fixture) {
        responseObserver.onNext(
            WorldCanonicalInstanceLifecycleGrpcCodec.toFixtureResponse(
                readRequest, fixture.evidence()));
        responseObserver.onCompleted();
        return;
      }
      evidence =
          variant
                  instanceof
                  WorldCanonicalInstanceLifecycleReadRepository.LifecycleVariant.Authored authored
              ? authored.evidence()
              : null;
    } catch (
        WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException
            inconsistent) {
      responseObserver.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Canonical World lifecycle source evidence is inconsistent")
              .asRuntimeException());
      return;
    } catch (CannotCreateTransactionException unavailable) {
      responseObserver.onError(
          Status.UNAVAILABLE
              .withDescription("Canonical World lifecycle storage is temporarily unavailable")
              .asRuntimeException());
      return;
    } catch (TooManyRowsException inconsistent) {
      responseObserver.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Canonical World lifecycle source evidence is inconsistent")
              .asRuntimeException());
      return;
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      responseObserver.onError(
          Status.fromCode(WorldPreparationStorageFailureStatus.from(storageFailure))
              .withDescription("Canonical World lifecycle storage operation failed")
              .asRuntimeException());
      return;
    } catch (RuntimeException failure) {
      responseObserver.onError(
          Status.INTERNAL
              .withDescription("Canonical World lifecycle read failed")
              .asRuntimeException());
      return;
    }
    if (evidence == null) {
      responseObserver.onError(
          Status.NOT_FOUND
              .withDescription("No exact materialized canonical World instance matches the request")
              .asRuntimeException());
      return;
    }

    ReadWorldCanonicalInstanceLifecycleResponse response;
    try {
      response = WorldCanonicalInstanceLifecycleGrpcCodec.toResponse(readRequest, evidence);
    } catch (IllegalArgumentException | IllegalStateException invalidEvidence) {
      responseObserver.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Canonical World lifecycle response evidence is inconsistent")
              .asRuntimeException());
      return;
    }
    responseObserver.onNext(response);
    responseObserver.onCompleted();
  }

  @Override
  public void readRunOwnedFixtureStartRoom(
      ReadRunOwnedFixtureStartRoomRequest request,
      StreamObserver<ReadRunOwnedFixtureStartRoomResponse> observer) {
    if (!requireAuthenticatedGameSessionPeer(observer)) return;
    if (mode == Mode.AUTHORED_ONLY) {
      observer.onError(Status.UNIMPLEMENTED.asRuntimeException());
      return;
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
      return;
    }
    WorldCanonicalInstanceLifecycleEvidence.Request selector;
    try {
      if (request == null
          || !request.hasLifecycle()
          || (request.hasExpectedRegionLifecycleEpoch()
              && request.getExpectedRegionLifecycleEpoch() <= 0)
          || !request.getUnknownFields().asMap().isEmpty()) {
        throw new IllegalArgumentException("A complete fixture lifecycle selector is required");
      }
      selector = WorldCanonicalInstanceLifecycleGrpcCodec.fromRequest(request.getLifecycle());
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    if (!trustedNamespace.equals(selector.targetNamespace())) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    final ReadRunOwnedFixtureStartRoomResponse response;
    try {
      response =
          request.hasExpectedRegionLifecycleEpoch()
              ? fixtureStartRegionResponse(selector, request.getExpectedRegionLifecycleEpoch())
              : fixtureStartRoomResponse(selector);
      if (response == null) {
        observer.onError(Status.NOT_FOUND.asRuntimeException());
        return;
      }
    } catch (
        WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException
            invalidEvidence) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("The run-owned fixture start room evidence is inconsistent")
              .asRuntimeException());
      return;
    } catch (CannotCreateTransactionException unavailable) {
      observer.onError(
          Status.UNAVAILABLE
              .withDescription("Run-owned fixture start-room storage is temporarily unavailable")
              .asRuntimeException());
      return;
    } catch (TooManyRowsException inconsistent) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("The run-owned fixture start room evidence is inconsistent")
              .asRuntimeException());
      return;
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      observer.onError(
          Status.fromCode(WorldPreparationStorageFailureStatus.from(storageFailure))
              .withDescription("Run-owned fixture start-room storage operation failed")
              .asRuntimeException());
      return;
    } catch (RuntimeException failure) {
      observer.onError(
          Status.INTERNAL
              .withDescription("Run-owned fixture start-room read failed")
              .asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  private ReadRunOwnedFixtureStartRoomResponse fixtureStartRoomResponse(
      WorldCanonicalInstanceLifecycleEvidence.Request selector) {
    return repository
        .readRunOwnedFixtureStartRoom(selector)
        .map(room ->
            ReadRunOwnedFixtureStartRoomResponse.newBuilder()
                .setLifecycle(
                    WorldCanonicalInstanceLifecycleGrpcCodec.toFixtureResponse(
                        selector, room.lifecycle()))
                .setRoomInstanceKey(room.roomKey())
                .build())
        .orElse(null);
  }

  private ReadRunOwnedFixtureStartRoomResponse fixtureStartRegionResponse(
      WorldCanonicalInstanceLifecycleEvidence.Request selector, long expectedEpoch) {
    return repository
        .readFixturePlacementTopology(selector, expectedEpoch)
        .map(topology ->
            ReadRunOwnedFixtureStartRoomResponse.newBuilder()
                .setLifecycle(
                    WorldCanonicalInstanceLifecycleGrpcCodec.toFixtureResponse(
                        selector, topology.lifecycle()))
                .setRoomInstanceKey("R-" + topology.runtimeRoomInstanceId())
                .setRegion(
                    FixtureStartRegion.newBuilder()
                        .setPrivateWorldInstanceKey(topology.worldInstanceId())
                        .setRoomTemplateUuid(topology.roomTemplateId().toString())
                        .setCanonicalRegionInstanceUuid(topology.canonicalRegionId().toString())
                        .setOperationalRegionUuid(topology.operationalRegionId().toString()))
                .build())
        .orElse(null);
  }

  private boolean requireAuthenticatedGameSessionPeer(StreamObserver<?> responseObserver) {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    if (peer == null) {
      responseObserver.onError(
          Status.UNAUTHENTICATED
              .withDescription("An authenticated workload identity is required")
              .asRuntimeException());
      return false;
    }
    if (peer.isService("game-session-service")
        && peer.isInNamespace(trustedNamespace)
        && !SessionContext.hasAuthenticatedCallerContext()) {
      return true;
    }
    responseObserver.onError(
        Status.PERMISSION_DENIED
            .withDescription(
                "Only the verified same-namespace Game Session workload without end-user context is allowed")
            .asRuntimeException());
    return false;
  }
}
