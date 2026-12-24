package net.firedevops.firemud.gamelogic.service.impl;

import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.entity.PreseededActorAssignmentReceiptShape;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureActorReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc.RunOwnedFixtureLookEntityServiceBlockingStub;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookResponse;
import net.firedevops.firemud.gamelogic.v1.RunOwnedFixtureLookServiceGrpc;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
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
      var actor = installedGameSessionLeaf == null ? null : request.getActorPlacement();
      var actorBefore = actor == null ? null : readActorReceipt(actor, selector);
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
      if (actor != null && !actorBefore.equals(readActorReceipt(actor, selector))) {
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

  private ReadPreseededActorAssignmentReceiptResponse readActorReceipt(
      CanonicalInitialPlayerLocationRequest actor,
      WorldCanonicalInstanceLifecycleEvidence.Request selector) {
    if (actor.getSchemaVersion() != 3
        || actor.getSerializedSize() > 16 * 1024
        || !actor.getUnknownFields().asMap().isEmpty()
        || !actor.hasExpectedTarget()
        || !actor.getExpectedTarget().hasFixturePolicySeal()
        || actor.hasPlayerCreatedOrigin()
        || !actor.getTerminalProofDigest().matches("sha256:[0-9a-f]{64}")) {
      throw new IllegalArgumentException("An exact fixture actor placement is required");
    }
    var target = actor.getExpectedTarget();
    if (!selector.canonicalTenantId().toString().equals(target.getCanonicalTenantUuid())
        || !selector.canonicalGameInstanceId().toString().equals(target.getGameInstanceId())
        || !selector.canonicalVersionId().toString().equals(target.getCanonicalVersionUuid())
        || !selector
            .playableStateNamespaceId()
            .toString()
            .equals(target.getPlayableStateNamespaceUuid())
        || !selector.worldSlug().equals(target.getWorldSlug())
        || !selector
            .playableStateScope()
            .equals(target.getPlayableStateScope().name().replace("PLAYABLE_STATE_SCOPE_", ""))
        || !selector
            .expectedReleaseAttestationDigest()
            .equals(target.getFixturePolicySeal().getEvidenceDigest())) {
      throw new IllegalArgumentException("Fixture actor placement differs from World selector");
    }
    var request =
        ReadPreseededActorAssignmentReceiptRequest.newBuilder()
            .setSchemaVersion(2)
            .setPlacementOperationUuid(actor.getPlacementOperationUuid())
            .setAssignmentUuid(actor.getAssignmentUuid())
            .setCanonicalAccountUuid(actor.getCanonicalAccountUuid())
            .setCharacterUuid(actor.getCharacterUuid())
            .setIntentDigest(actor.getAssignmentIntentDigest())
            .setExpectedTarget(actor.getExpectedTarget())
            .build();
    var wire =
        entity
            .withDeadlineAfter(2, TimeUnit.SECONDS)
            .readRunOwnedFixtureActorReceipt(
                ReadRunOwnedFixtureActorReceiptRequest.newBuilder()
                    .setCanonicalReceiptSelector(request.toByteString())
                    .build());
    final ReadPreseededActorAssignmentReceiptResponse response;
    try {
      if (wire == null
          || wire.getSerializedSize() > 16 * 1024
          || !wire.getUnknownFields().asMap().isEmpty()) {
        throw Status.FAILED_PRECONDITION.asRuntimeException();
      }
      response = ReadPreseededActorAssignmentReceiptResponse.parseFrom(wire.getCanonicalReceipt());
      if (!response.toByteString().equals(wire.getCanonicalReceipt())) {
        throw Status.FAILED_PRECONDITION.asRuntimeException();
      }
    } catch (InvalidProtocolBufferException invalid) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    if (!PreseededActorAssignmentReceiptShape.matches(request, response)
        || !actor
            .getTerminalProofDigest()
            .equals(response.getFixtureGameSessionOwnerProofDigest())) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    return response;
  }
}
