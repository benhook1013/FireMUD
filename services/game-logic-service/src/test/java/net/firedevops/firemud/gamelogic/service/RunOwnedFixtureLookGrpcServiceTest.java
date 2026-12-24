package net.firedevops.firemud.gamelogic.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.EntityManagementServiceGrpc.EntityManagementServiceBlockingStub;
import net.firedevops.firemud.entitymanagement.v1.ListRoomEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentReceiptStatus;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureActorReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureActorReceiptResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRunOwnedFixtureGroundResponse;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc.RunOwnedFixtureLookEntityServiceBlockingStub;
import net.firedevops.firemud.gamelogic.service.impl.RunOwnedFixtureLookGrpcService;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookResponse;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.RoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.RunOwnedFixtureLookWorldServiceGrpc.RunOwnedFixtureLookWorldServiceBlockingStub;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc.WorldManagementServiceBlockingStub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.env.MockEnvironment;

/** Controlled orchestration only; no installed fixture or workload transport qualification. */
class RunOwnedFixtureLookGrpcServiceTest {
  private final RunOwnedFixtureLookWorldServiceBlockingStub world =
      mock(RunOwnedFixtureLookWorldServiceBlockingStub.class);
  private final RunOwnedFixtureLookEntityServiceBlockingStub entity =
      mock(RunOwnedFixtureLookEntityServiceBlockingStub.class);
  private final LookAggregationService look = mock(LookAggregationService.class);
  private final RunOwnedFixtureLookGrpcService service =
      new RunOwnedFixtureLookGrpcService(
          world,
          entity,
          look,
          new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "true"),
          "test",
          false,
          "");

  private static final String INSTALLED_LEAF =
      "b30e506dbd729220ca4db38e0584303854c5999d35b931488cdb4f9ed8814f6a";

  private enum Outcome {
    SUCCESS,
    POPULATED_GROUND,
    CHANGED_WORLD,
    INSTALLED_SUCCESS,
    INSTALLED_MISMATCH,
    INSTALLED_CHANGED_RECEIPT,
    INSTALLED_QUARANTINED,
    INSTALLED_MISSING_CERTIFICATE,
    INSTALLED_WRONG_CERTIFICATE,
    INSTALLED_MISSING_PLACEMENT
  }

  @ParameterizedTest
  @EnumSource(Outcome.class)
  void requiresExactWorldEntityWorldObservationBeforeProjection(Outcome outcome) throws Exception {
    boolean installed = outcome.name().startsWith("INSTALLED_");
    String namespace = installed ? "dev" : "test";
    var selector =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            1,
            UUID.fromString("41000000-0000-4000-8000-000000000002"),
            namespace,
            UUID.fromString("41000000-0000-4000-8000-000000000005"),
            "demo",
            UUID.fromString("41000000-0000-4000-8000-000000000001"),
            UUID.fromString("41000000-0000-4000-8000-000000000003"),
            "SHARED",
            true,
            "fixture-world-operation",
            UUID.fromString("41000000-0000-4000-8000-000000000004"),
            digest('1'),
            digest('2'),
            digest('3'));
    var evidence =
        new WorldRunOwnedFixtureLifecycleEvidence(
            selector, selector.expectedReleaseAttestationDigest(), digest('4'), "ACTIVE", 1, 2);
    var room =
        RoomInstanceRef.newBuilder()
            .setTenantId(selector.canonicalTenantId().toString())
            .setGameInstanceId(selector.canonicalGameInstanceId().toString())
            .setRoomInstanceId("R-1")
            .build();
    var requestBuilder =
        ReadRunOwnedFixtureLookRoomRequest.newBuilder()
            .setLifecycle(WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(selector))
            .setExpectedRoomInstanceKey(room.getRoomInstanceId())
            .setPreferredLocale("en");
    var calls = new ArrayList<String>();
    RunOwnedFixtureLookGrpcService receiver = service;
    Context context =
        Context.ROOT.withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            new GrpcPeerIdentity(
                "spiffe://firemud/ns/" + namespace + "/sa/game-session-service",
                namespace,
                "game-session-service"));
    if (installed) {
      if (outcome != Outcome.INSTALLED_MISSING_CERTIFICATE) {
        var certificate = mock(X509Certificate.class);
        when(certificate.getEncoded())
            .thenReturn(
                (outcome == Outcome.INSTALLED_WRONG_CERTIFICATE ? "other-leaf" : "fixture-leaf")
                    .getBytes(StandardCharsets.UTF_8));
        var peer = GrpcPeerCertificateEvidence.fromCertificate(certificate).orElseThrow();
        context = context.withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, peer);
      }
      var environment = new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "false");
      environment.setActiveProfiles("installed-play-kind");
      receiver =
          new RunOwnedFixtureLookGrpcService(
              world, entity, look, environment, namespace, true, INSTALLED_LEAF);
      var target =
          PreseededActorAssignmentExpectedTarget.newBuilder()
              .setCanonicalTenantUuid(room.getTenantId())
              .setGameInstanceId(room.getGameInstanceId())
              .setCanonicalVersionUuid(selector.canonicalVersionId().toString())
              .setPlayableStateNamespaceUuid(selector.playableStateNamespaceId().toString())
              .setWorldSlug(selector.worldSlug())
              .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
              .setFixturePolicySeal(
                  net.firedevops.firemud.entitymanagement.v1
                      .PreseededActorAssignmentFixturePolicySeal.newBuilder()
                      .setOperationUuid(selector.readRequestId().toString())
                      .setEvidenceDigest(digest('3')))
              .build();
      var actor =
          CanonicalInitialPlayerLocationRequest.newBuilder()
              .setSchemaVersion(3)
              .setPlacementOperationUuid("41000000-0000-4000-8000-000000000006")
              .setAssignmentUuid("41000000-0000-4000-8000-000000000007")
              .setCanonicalAccountUuid("41000000-0000-4000-8000-000000000008")
              .setCharacterUuid("41000000-0000-4000-8000-000000000009")
              .setAssignmentIntentDigest("a".repeat(64))
              .setTerminalProofDigest(digest('7'))
              .setExpectedTarget(target)
              .build();
      if (outcome != Outcome.INSTALLED_MISSING_PLACEMENT) {
        requestBuilder.setActorPlacement(actor);
      }
      if (outcome == Outcome.INSTALLED_MISSING_CERTIFICATE
          || outcome == Outcome.INSTALLED_WRONG_CERTIFICATE
          || outcome == Outcome.INSTALLED_MISSING_PLACEMENT) {
        var guardedReceiver = receiver;
        var rejected = new Result();
        var rejectedRequest =
            ResolveRunOwnedFixtureLookRequest.newBuilder().setRoom(requestBuilder).build();
        context.run(() -> guardedReceiver.resolveRunOwnedFixtureLook(rejectedRequest, rejected));
        assertThat(rejected.failure)
            .isEqualTo(
                outcome == Outcome.INSTALLED_MISSING_PLACEMENT
                    ? Status.Code.INVALID_ARGUMENT
                    : Status.Code.PERMISSION_DENIED);
        assertThat(rejected.response).isNull();
        assertThat(rejected.completed).isFalse();
        verifyNoInteractions(world, entity, look);
        return;
      }
      var receiptRequest =
          ReadPreseededActorAssignmentReceiptRequest.newBuilder()
              .setSchemaVersion(2)
              .setPlacementOperationUuid(actor.getPlacementOperationUuid())
              .setAssignmentUuid(actor.getAssignmentUuid())
              .setCanonicalAccountUuid(actor.getCanonicalAccountUuid())
              .setCharacterUuid(actor.getCharacterUuid())
              .setIntentDigest(actor.getAssignmentIntentDigest())
              .setExpectedTarget(target)
              .build();
      var receipt =
          ReadPreseededActorAssignmentReceiptResponse.newBuilder()
              .setSchemaVersion(2)
              .setPlacementOperationUuid(receiptRequest.getPlacementOperationUuid())
              .setAssignmentUuid(receiptRequest.getAssignmentUuid())
              .setCanonicalAccountUuid(receiptRequest.getCanonicalAccountUuid())
              .setCharacterUuid(receiptRequest.getCharacterUuid())
              .setIntentDigest(receiptRequest.getIntentDigest())
              .setExpectedTarget(target)
              .setStatus(
                  PreseededActorAssignmentReceiptStatus
                      .PRESEEDED_ACTOR_ASSIGNMENT_RECEIPT_STATUS_ASSIGNED)
              .setCorePayload(
                  PreseededActorAssignmentCorePayload.newBuilder()
                      .setActorKind(
                          CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                      .setDisplayName("Actor"))
              .setFixtureGameSessionOwnerProofDigest(actor.getTerminalProofDigest())
              .build();
      when(entity.readRunOwnedFixtureActorReceipt(
              ReadRunOwnedFixtureActorReceiptRequest.newBuilder()
                  .setCanonicalReceiptSelector(receiptRequest.toByteString())
                  .build()))
          .thenAnswer(ignored -> {
            boolean before = calls.isEmpty();
            calls.add("receipt");
            if (outcome == Outcome.INSTALLED_MISMATCH) {
              return actorWire(
                  receipt.toBuilder().setFixtureGameSessionOwnerProofDigest(digest('8')).build());
            }
            if (!before && outcome == Outcome.INSTALLED_QUARANTINED) {
              throw Status.FAILED_PRECONDITION.asRuntimeException();
            }
            if (!before && outcome == Outcome.INSTALLED_CHANGED_RECEIPT) {
              return actorWire(
                  receipt.toBuilder()
                      .setCorePayload(
                          receipt.getCorePayload().toBuilder().setDisplayName("Changed"))
                      .build());
            }
            return actorWire(receipt);
          });
    }
    var request = requestBuilder.build();
    String readFence =
        room.getTenantId() + ":" + room.getGameInstanceId() + ":" + room.getRoomInstanceId();
    var snapshot =
        RoomSnapshot.newBuilder()
            .setTenantId(room.getTenantId())
            .setGameInstanceId(room.getGameInstanceId())
            .setRoomInstanceId(room.getRoomInstanceId())
            .setRoomName("Fixture room")
            .setWorldSnapshotId(readFence)
            .build();
    var first =
        ReadRunOwnedFixtureLookRoomResponse.newBuilder()
            .setLifecycle(
                WorldCanonicalInstanceLifecycleGrpcCodec.toFixtureResponse(selector, evidence))
            .setSnapshot(snapshot)
            .build();
    var second =
        outcome == Outcome.CHANGED_WORLD
            ? first.toBuilder()
                .setSnapshot(snapshot.toBuilder().setRoomName("Changed room"))
                .build()
            : first;
    var groundRequest =
        ReadRunOwnedFixtureGroundRequest.newBuilder()
            .setRoom(room)
            .setWorldFixtureLifecycle(first.getLifecycle().getCanonicalResponseBytes())
            .build();
    var ground =
        ReadRunOwnedFixtureGroundResponse.newBuilder()
            .setRoom(room)
            .setEmptyGroundVerified(outcome != Outcome.POPULATED_GROUND)
            .setEntitySnapshotId(readFence)
            .build();
    when(world.withDeadlineAfter(2, TimeUnit.SECONDS)).thenReturn(world);
    when(entity.withDeadlineAfter(2, TimeUnit.SECONDS)).thenReturn(entity);
    when(world.readRunOwnedFixtureLookRoom(request))
        .thenAnswer(ignored -> {
          calls.add("world");
          return calls.stream().filter("world"::equals).count() == 1 ? first : second;
        });
    when(entity.readRunOwnedFixtureGround(groundRequest))
        .thenAnswer(ignored -> {
          calls.add("entity");
          return ground;
        });
    var entities =
        ListRoomEntitiesResponse.newBuilder()
            .setEntitySnapshotId(ground.getEntitySnapshotId())
            .build();
    var ordinaryWorld = mock(WorldManagementServiceBlockingStub.class);
    var ordinaryEntity = mock(EntityManagementServiceBlockingStub.class);
    var projector =
        new LookAggregationService(ordinaryWorld, ordinaryEntity, new LookResultRenderer());
    if (outcome == Outcome.SUCCESS || outcome == Outcome.INSTALLED_SUCCESS) {
      when(look.project(snapshot, entities))
          .thenAnswer(ignored -> {
            calls.add("project");
            return projector.project(snapshot, entities);
          });
    }

    var result = new Result();
    var selectedReceiver = receiver;
    context.run(() ->
        selectedReceiver.resolveRunOwnedFixtureLook(
            ResolveRunOwnedFixtureLookRequest.newBuilder().setRoom(request).build(), result));

    List<String> expected =
        switch (outcome) {
          case SUCCESS -> List.of("world", "entity", "world", "project");
          case POPULATED_GROUND -> List.of("world", "entity");
          case CHANGED_WORLD -> List.of("world", "entity", "world");
          case INSTALLED_SUCCESS ->
              List.of("receipt", "world", "entity", "world", "receipt", "project");
          case INSTALLED_MISMATCH -> List.of("receipt");
          case INSTALLED_CHANGED_RECEIPT, INSTALLED_QUARANTINED ->
              List.of("receipt", "world", "entity", "world", "receipt");
          case INSTALLED_MISSING_CERTIFICATE,
              INSTALLED_WRONG_CERTIFICATE,
              INSTALLED_MISSING_PLACEMENT ->
              throw new AssertionError("rejected before dispatch");
        };
    assertThat(calls).containsExactlyElementsOf(expected);
    if (outcome == Outcome.SUCCESS || outcome == Outcome.INSTALLED_SUCCESS) {
      assertThat(result.failure).isNull();
      assertThat(result.completed).isTrue();
      var projected = result.response.getLook();
      assertThat(projected.getRoomInstance()).isEqualTo(room);
      assertThat(projected.getRoomName()).isEqualTo("Fixture room");
      assertThat(projected.getWorldSnapshotId()).isEqualTo(readFence);
      assertThat(projected.getEntitySnapshotId()).isEqualTo(readFence);
      assertThat(projected.getLookSnapshotId()).isEqualTo(readFence);
      assertThat(projected.getEntitiesList()).isEmpty();
    } else {
      assertThat(result.failure).isEqualTo(Status.Code.FAILED_PRECONDITION);
      assertThat(result.completed).isFalse();
      assertThat(result.response).isNull();
      verifyNoInteractions(look);
    }
    verifyNoInteractions(ordinaryWorld, ordinaryEntity);
  }

  @Test
  void wrongWorkloadStopsBeforeDownstreamAccess() {
    var result = new Result();
    runAs(
        "world-management-service",
        () ->
            service.resolveRunOwnedFixtureLook(
                ResolveRunOwnedFixtureLookRequest.getDefaultInstance(), result));
    assertThat(result.failure).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(result.response).isNull();
    assertThat(result.completed).isFalse();
    verifyNoInteractions(world, entity, look);
  }

  private static ReadRunOwnedFixtureActorReceiptResponse actorWire(
      ReadPreseededActorAssignmentReceiptResponse receipt) {
    return ReadRunOwnedFixtureActorReceiptResponse.newBuilder()
        .setCanonicalReceipt(receipt.toByteString())
        .build();
  }

  private static String digest(char digit) {
    return "sha256:" + String.valueOf(digit).repeat(64);
  }

  private static void runAs(String workload, Runnable action) {
    Context.ROOT
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            new GrpcPeerIdentity("spiffe://firemud/ns/test/sa/" + workload, "test", workload))
        .run(action);
  }

  private static final class Result implements StreamObserver<ResolveRunOwnedFixtureLookResponse> {
    private Status.Code failure;
    private ResolveRunOwnedFixtureLookResponse response;
    private boolean completed;

    @Override
    public void onNext(ResolveRunOwnedFixtureLookResponse response) {
      this.response = response;
    }

    @Override
    public void onError(Throwable error) {
      failure = Status.fromThrowable(error).getCode();
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
