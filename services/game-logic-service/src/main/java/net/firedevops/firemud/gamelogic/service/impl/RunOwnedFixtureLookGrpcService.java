package net.firedevops.firemud.gamelogic.service.impl;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc.RunOwnedFixtureLookEntityServiceBlockingStub;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookResponse;
import net.firedevops.firemud.gamelogic.v1.RunOwnedFixtureLookServiceGrpc;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.RunOwnedFixtureLookWorldServiceGrpc.RunOwnedFixtureLookWorldServiceBlockingStub;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.grpc.server.service.GrpcService;

/** Game Logic owns the combined World and Entity view for an admitted fixture player. */
@GrpcService
@ConditionalOnExpression(
    "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:false}"
        + " and (${firemud.pre-v1.gate-waivers.enabled:false}"
        + " or ${FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK:false})")
public final class RunOwnedFixtureLookGrpcService
    extends RunOwnedFixtureLookServiceGrpc.RunOwnedFixtureLookServiceImplBase {
  private final RunOwnedFixtureLookWorldServiceBlockingStub world;
  private final RunOwnedFixtureLookEntityServiceBlockingStub entity;
  private final LookAggregationService look;
  private final String namespace;
  private final String installedGameSessionLeaf;

  public RunOwnedFixtureLookGrpcService(
      RunOwnedFixtureLookWorldServiceBlockingStub world,
      RunOwnedFixtureLookEntityServiceBlockingStub entity,
      LookAggregationService look,
      Environment environment,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK:false}") boolean installed,
      @Value("${FIREMUD_SMOKE_GAME_SESSION_LEAF_SHA256:}") String gameSessionLeaf) {
    boolean waivers = PreV1GateWaivers.from(environment).enabled();
    if (!GrpcPeerIdentity.isValidNamespace(namespace) || installed == waivers) {
      throw new IllegalArgumentException("An enabled run-owned LOOK scope is required");
    }
    if (installed
        && (!environment.acceptsProfiles(Profiles.of("installed-play-kind"))
            || !"dev".equals(namespace)
            || !gameSessionLeaf.matches("[0-9a-f]{64}"))) {
      throw new IllegalArgumentException("Installed Game Logic LOOK requires the exact dev peer");
    }
    this.world = world;
    this.entity = entity;
    this.look = look;
    this.namespace = namespace;
    this.installedGameSessionLeaf = installed ? gameSessionLeaf : null;
  }

  @Override
  public void resolveRunOwnedFixtureLook(
      ResolveRunOwnedFixtureLookRequest wire,
      StreamObserver<ResolveRunOwnedFixtureLookResponse> observer) {
    var refusal =
        GrpcWorkloadOnlyGuard.refusal(
            GrpcPeerIdentity.current(), "game-session-service", namespace);
    if (refusal.isPresent()) {
      observer.onError(refusal.get().asRuntimeException());
      return;
    }
    var certificate = GrpcPeerCertificateEvidence.current();
    if (installedGameSessionLeaf != null
        && (certificate == null || !installedGameSessionLeaf.equals(certificate.leafSha256()))) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    LookResult view;
    try {
      if (!wire.hasRoom() || !wire.getUnknownFields().asMap().isEmpty()) {
        throw new IllegalArgumentException("The exact fixture room request is required");
      }
      var request = wire.getRoom();
      var selector = WorldCanonicalInstanceLifecycleGrpcCodec.fromRequest(request.getLifecycle());
      if (!request.getUnknownFields().asMap().isEmpty()
          || request.hasActorPlacement() != (installedGameSessionLeaf != null)
          || !namespace.equals(selector.targetNamespace())) {
        throw new IllegalArgumentException("The exact fixture World selector is required");
      }
      var first = world.withDeadlineAfter(2, TimeUnit.SECONDS).readRunOwnedFixtureLookRoom(request);
      var active =
          WorldCanonicalInstanceLifecycleGrpcCodec.fromFixtureResponse(
              selector, first.getLifecycle());
      var snapshot = first.getSnapshot();
      var room =
          RoomInstanceRef.newBuilder()
              .setTenantId(selector.canonicalTenantId().toString())
              .setGameInstanceId(selector.canonicalGameInstanceId().toString())
              .setRoomInstanceId(request.getExpectedRoomInstanceKey())
              .build();
      if (!"ACTIVE".equals(active.lifecycleStatus())
          || !first.hasSnapshot()
          || !room.getTenantId().equals(snapshot.getTenantId())
          || !room.getGameInstanceId().equals(snapshot.getGameInstanceId())
          || !room.getRoomInstanceId().equals(snapshot.getRoomInstanceId())) {
        throw Status.FAILED_PRECONDITION.asRuntimeException();
      }
      var ground =
          entity
              .withDeadlineAfter(2, TimeUnit.SECONDS)
              .readRunOwnedFixtureGround(
                  ReadRunOwnedFixtureGroundRequest.newBuilder()
                      .setRoom(room)
                      .setWorldFixtureLifecycle(first.getLifecycle().getCanonicalResponseBytes())
                      .build());
      if (!ground.getEmptyGroundVerified() || !room.equals(ground.getRoom())) {
        throw Status.FAILED_PRECONDITION.asRuntimeException();
      }
      if (!first.equals(
          world.withDeadlineAfter(2, TimeUnit.SECONDS).readRunOwnedFixtureLookRoom(request))) {
        throw Status.FAILED_PRECONDITION.asRuntimeException();
      }
      view =
          look.project(
              snapshot,
              ListRoomEntitiesResponse.newBuilder()
                  .setEntitySnapshotId(ground.getEntitySnapshotId())
                  .build());
    } catch (StatusRuntimeException sourceFailure) {
      observer.onError(Status.fromCode(sourceFailure.getStatus().getCode()).asRuntimeException());
      return;
    } catch (IllegalArgumentException invalid) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(ResolveRunOwnedFixtureLookResponse.newBuilder().setLook(view).build());
    observer.onCompleted();
  }
}
