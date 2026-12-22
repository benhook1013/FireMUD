package net.firedevops.firemud.worldmanagement.service.impl;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationService;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceLifecycleReadRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldPreparationStorageFailureStatus;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.RunOwnedFixtureLookWorldServiceGrpc;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.TooManyRowsException;
import org.springframework.transaction.CannotCreateTransactionException;

/** Reads actual World-owned topology and prose for the active run-owned fixture. */
public final class RunOwnedFixtureLookWorldGrpcService
    extends RunOwnedFixtureLookWorldServiceGrpc.RunOwnedFixtureLookWorldServiceImplBase {
  private final WorldCanonicalInstanceLifecycleReadRepository lifecycle;
  private final RoomService rooms;
  private final String namespace;
  private final CanonicalInitialPlayerLocationService placements;
  private final String gameLogicLeaf;

  public RunOwnedFixtureLookWorldGrpcService(
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      RoomService rooms,
      String namespace) {
    this(lifecycle, rooms, namespace, null, null);
  }

  private RunOwnedFixtureLookWorldGrpcService(
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      RoomService rooms,
      String namespace,
      CanonicalInitialPlayerLocationService placements,
      String gameLogicLeaf) {
    this.lifecycle = Objects.requireNonNull(lifecycle);
    this.rooms = Objects.requireNonNull(rooms);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("A World workload namespace is required");
    }
    this.namespace = namespace;
    this.placements = placements;
    this.gameLogicLeaf = gameLogicLeaf;
  }

  public static RunOwnedFixtureLookWorldGrpcService installed(
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      RoomService rooms,
      String namespace,
      CanonicalInitialPlayerLocationService placements,
      String gameLogicLeaf) {
    if (!"dev".equals(namespace) || !gameLogicLeaf.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("Installed World LOOK requires the exact dev peer");
    }
    return new RunOwnedFixtureLookWorldGrpcService(
        lifecycle, rooms, namespace, Objects.requireNonNull(placements), gameLogicLeaf);
  }

  @Override
  public void readRunOwnedFixtureLookRoom(
      ReadRunOwnedFixtureLookRoomRequest wire,
      StreamObserver<ReadRunOwnedFixtureLookRoomResponse> observer) {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    if (peer == null) {
      observer.onError(Status.UNAUTHENTICATED.asRuntimeException());
      return;
    }
    if (!peer.isService("game-logic-service")
        || !peer.isInNamespace(namespace)
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    var certificate = GrpcPeerCertificateEvidence.current();
    if (gameLogicLeaf != null
        && (certificate == null || !gameLogicLeaf.equals(certificate.leafSha256()))) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }

    WorldCanonicalInstanceLifecycleEvidence.Request request;
    try {
      if (!wire.hasLifecycle()
          || wire.hasActorPlacement() != (placements != null)
          || !wire.getUnknownFields().asMap().isEmpty()
          || !wire.getExpectedRoomInstanceKey().matches("R-[1-9][0-9]{0,18}")
          || wire.getPreferredLocale().length() > 128) {
        throw new IllegalArgumentException("An exact fixture room selector is required");
      }
      request = WorldCanonicalInstanceLifecycleGrpcCodec.fromRequest(wire.getLifecycle());
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    if (!namespace.equals(request.targetNamespace())) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }

    ReadRunOwnedFixtureLookRoomResponse response;
    try {
      var view =
          placements == null
              ? lifecycle.readRunOwnedFixtureStartRoomView(
                  request, wire.getExpectedRoomInstanceKey(), wire.getPreferredLocale(), rooms)
              : placements.readInstalledFixtureLookRoom(
                  request,
                  wire.getActorPlacement(),
                  wire.getExpectedRoomInstanceKey(),
                  wire.getPreferredLocale(),
                  lifecycle,
                  rooms);
      if (view.isEmpty()) {
        observer.onError(Status.NOT_FOUND.asRuntimeException());
        return;
      }
      var starter = view.orElseThrow();
      String tenant = request.canonicalTenantId().toString();
      String game = request.canonicalGameInstanceId().toString();
      String room = wire.getExpectedRoomInstanceKey();
      response =
          ReadRunOwnedFixtureLookRoomResponse.newBuilder()
              .setLifecycle(
                  WorldCanonicalInstanceLifecycleGrpcCodec.toFixtureResponse(
                      request, starter.lifecycle()))
              .setSnapshot(
                  WorldManagementGrpcService.projectRoomSnapshot(
                      starter.snapshot(), tenant, game, tenant + ":" + game + ":" + room))
              .build();
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    } catch (StatusRuntimeException sourceFailure) {
      observer.onError(Status.fromCode(sourceFailure.getStatus().getCode()).asRuntimeException());
      return;
    } catch (WorldCanonicalInstanceLifecycleReadRepository.InvalidLifecycleEvidenceException
        | TooManyRowsException invalidEvidence) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("The run-owned fixture LOOK room evidence is inconsistent")
              .asRuntimeException());
      return;
    } catch (CannotCreateTransactionException unavailable) {
      observer.onError(
          Status.UNAVAILABLE
              .withDescription("Run-owned fixture LOOK storage is temporarily unavailable")
              .asRuntimeException());
      return;
    } catch (DataAccessException | org.springframework.dao.DataAccessException storageFailure) {
      observer.onError(
          Status.fromCode(WorldPreparationStorageFailureStatus.from(storageFailure))
              .withDescription("Run-owned fixture LOOK storage operation failed")
              .asRuntimeException());
      return;
    } catch (RuntimeException failure) {
      observer.onError(
          Status.INTERNAL
              .withDescription("Run-owned fixture LOOK room read failed")
              .asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }
}
