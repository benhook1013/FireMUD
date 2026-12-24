package net.firedevops.firemud.gamelogic.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorOrigin;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentReceiptStatus;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorAssignmentReceiptResponse;
import net.firedevops.firemud.gamelogic.client.OrdinaryLookEntityClient;
import net.firedevops.firemud.gamelogic.client.OrdinaryLookWorldClient;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.service.LookResultRenderer;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.ResolveOrdinaryLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveOrdinaryLookResponse;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.RoomExitSnapshot;
import net.firedevops.firemud.worldmanagement.v1.RoomSnapshot;
import org.junit.jupiter.api.Test;

/** World and Entity are mocked; the composition and every refusal are real. */
class OrdinaryLookGrpcServiceTest {
  private static final String TENANT = "11111111-1111-4111-8111-111111111111";
  private static final String GAME = "22222222-2222-4222-8222-222222222222";
  private static final String REGION = "33333333-3333-4333-8333-333333333333";
  private static final String CHARACTER = "44444444-4444-4444-8444-444444444444";
  private static final String PLACEMENT = "55555555-5555-4555-8555-555555555555";
  private static final String MARKER = TENANT + ":" + GAME + ":R-7";
  private static final RoomInstanceRef ROOM =
      RoomInstanceRef.newBuilder()
          .setTenantId(TENANT)
          .setGameInstanceId(GAME)
          .setRoomInstanceId("R-7")
          .build();

  private final OrdinaryLookWorldClient world = mock(OrdinaryLookWorldClient.class);
  private final OrdinaryLookEntityClient entity = mock(OrdinaryLookEntityClient.class);
  private final OrdinaryLookGrpcService service =
      new OrdinaryLookGrpcService(
          "playable-dev",
          world,
          entity,
          new LookAggregationService(null, null, new LookResultRenderer()));

  @Test
  void composesTheCurrentWorldRoomAndEntityIntoOneLook() {
    when(world.read(any(), any())).thenReturn(room());
    when(entity.read(any(), any())).thenReturn(ground());

    var look = look(request());

    assertThat(look.getRoomName()).isEqualTo("Mill Pond");
    assertThat(look.getLongDescription()).isEqualTo("Still water.");
    assertThat(look.getRoomInstance()).isEqualTo(ROOM);
    assertThat(look.getExitsList())
        .singleElement()
        .satisfies(exit -> {
          assertThat(exit.getLabel()).isEqualTo("north");
          assertThat(exit.getTargetRoomInstanceId()).isEqualTo("R-8");
        });
    assertThat(List.of(look.getWorldSnapshotId(), look.getEntitySnapshotId())).containsOnly(MARKER);
    var ordered = inOrder(world, entity);
    ordered.verify(world).read(eq(request().getRoom()), any());
    ordered
        .verify(entity)
        .read(
            eq(
                ReadOrdinaryLookGroundRequest.newBuilder()
                    .setActor(receiptRequest())
                    .setRoom(ROOM)
                    .build()),
            any());
    ordered.verify(world).read(eq(request().getRoom()), any());
  }

  @Test
  void refusesEveryOtherCallerBeforeReadingAnything() {
    for (var peer :
        List.of(
            peer("playable-dev", "world-management-service"),
            peer("dev", "game-session-service"))) {
      assertThat(refusal(peer, request())).isEqualTo(Status.Code.PERMISSION_DENIED);
    }
    assertThat(refusal(null, request())).isEqualTo(Status.Code.UNAUTHENTICATED);
    verifyNoInteractions(world, entity);
  }

  @Test
  void refusesFixtureAndPlayerCreatedPlacementsBeforeReadingAnything() {
    List<UnaryOperator<CanonicalInitialPlayerLocationRequest>> changes =
        List.of(
            placement ->
                placement.toBuilder()
                    .setExpectedTarget(
                        target().toBuilder()
                            .setFixturePolicySeal(
                                PreseededActorAssignmentFixturePolicySeal.getDefaultInstance()))
                    .build(),
            placement ->
                placement.toBuilder()
                    .setPlayerCreatedOrigin(PlayerCreatedActorOrigin.getDefaultInstance())
                    .build(),
            placement -> placement.toBuilder().setSchemaVersion(3).build(),
            placement -> placement.toBuilder().clearExpectedTarget().build());
    for (var change : changes) {
      var request =
          ResolveOrdinaryLookRequest.newBuilder()
              .setRoom(
                  request().getRoom().toBuilder().setPlacement(change.apply(placement())).build())
              .build();
      assertThat(refusal(gameSession(), request)).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }
    assertThat(refusal(gameSession(), ResolveOrdinaryLookRequest.getDefaultInstance()))
        .isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(world, entity);
  }

  @Test
  void refusesAWorldAnswerForAnotherActorRegionLifecycleOrInstance() {
    List<UnaryOperator<ReadOrdinaryLookRoomResponse>> changes =
        List.of(
            room -> room.toBuilder().setCharacterUuid(TENANT).build(),
            room -> room.toBuilder().setPlacementOperationUuid(TENANT).build(),
            room -> room.toBuilder().setOperationalRegionUuid(TENANT).build(),
            room -> room.toBuilder().setLifecycleEpoch(4).build(),
            room -> room.toBuilder().clearSnapshot().build(),
            room ->
                room.toBuilder()
                    .setSnapshot(room.getSnapshot().toBuilder().setGameInstanceId(TENANT))
                    .build(),
            room ->
                room.toBuilder()
                    .setSnapshot(room.getSnapshot().toBuilder().setRoomInstanceId("7"))
                    .build());
    for (var change : changes) {
      when(world.read(any(), any())).thenReturn(change.apply(room()));
      assertThat(refusal(gameSession(), request())).isEqualTo(Status.Code.FAILED_PRECONDITION);
    }
    verify(entity, never()).read(any(), any());
  }

  @Test
  void refusesAnEntityAnswerForAnotherActorOrRoomOrWithoutProvenGround() {
    when(world.read(any(), any())).thenReturn(room());
    List<UnaryOperator<ReadOrdinaryLookGroundResponse>> changes =
        List.of(
            ground -> ground.toBuilder().clearEmptyGroundVerified().build(),
            ground -> ground.toBuilder().clearRoom().build(),
            ground -> ground.toBuilder().clearActor().build(),
            ground ->
                ground.toBuilder()
                    .setActor(ground.getActor().toBuilder().setCharacterUuid(TENANT))
                    .build(),
            ground -> ground.toBuilder().setEntitySnapshotId("another").build());
    for (var change : changes) {
      when(entity.read(any(), any())).thenReturn(change.apply(ground()));
      assertThat(refusal(gameSession(), request())).isEqualTo(Status.Code.FAILED_PRECONDITION);
    }
  }

  @Test
  void refusesAMixedViewWhenThePlayerMovedMeanwhile() {
    when(entity.read(any(), any())).thenReturn(ground());
    when(world.read(any(), any()))
        .thenReturn(room(), room().toBuilder().setLocationVersion(3).build());
    assertThat(refusal(gameSession(), request())).isEqualTo(Status.Code.FAILED_PRECONDITION);
  }

  @Test
  void passesOnAnOwnersStatusWithoutItsDetail() {
    when(world.read(any(), any()))
        .thenThrow(Status.UNAVAILABLE.withDescription("jdbc:secret").asRuntimeException());
    var failure = failure(gameSession(), request());
    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(failure.getStatus().getDescription()).isNull();
  }

  @Test
  void neverOutlivesTheCallersDeadline() {
    var seen = new java.util.concurrent.atomic.AtomicReference<Deadline>();
    when(world.read(any(), any()))
        .thenAnswer(call -> {
          seen.set(call.getArgument(1));
          throw Status.DEADLINE_EXCEEDED.asRuntimeException();
        });
    refusal(gameSession(), request());
    assertThat(seen.get().timeRemaining(TimeUnit.MILLISECONDS)).isBetween(1L, 5_000L);

    var executor = Executors.newSingleThreadScheduledExecutor();
    try (var limited = Context.current().withDeadlineAfter(500, TimeUnit.MILLISECONDS, executor)) {
      var previous = limited.attach();
      try {
        refusal(gameSession(), request());
      } finally {
        limited.detach(previous);
      }
      assertThat(seen.get().timeRemaining(TimeUnit.MILLISECONDS)).isLessThanOrEqualTo(500);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void existsOnlyInPlayableDev() {
    assertThatThrownBy(() ->
            new OrdinaryLookGrpcService("dev", world, entity, mock(LookAggregationService.class)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private LookResult look(ResolveOrdinaryLookRequest request) {
    var result = call(gameSession(), request);
    assertThat(result.failure).isNull();
    assertThat(result.completed).isTrue();
    return result.response.getLook();
  }

  private Status.Code refusal(GrpcPeerIdentity peer, ResolveOrdinaryLookRequest request) {
    return failure(peer, request).getStatus().getCode();
  }

  private StatusRuntimeException failure(
      GrpcPeerIdentity peer, ResolveOrdinaryLookRequest request) {
    var result = call(peer, request);
    assertThat(result.response).isNull();
    assertThat(result.completed).isFalse();
    assertThat(result.failure).isInstanceOf(StatusRuntimeException.class);
    return (StatusRuntimeException) result.failure;
  }

  private Result call(GrpcPeerIdentity peer, ResolveOrdinaryLookRequest request) {
    var result = new Result();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> service.resolveOrdinaryLook(request, result));
    return result;
  }

  private static GrpcPeerIdentity gameSession() {
    return peer("playable-dev", "game-session-service");
  }

  private static GrpcPeerIdentity peer(String namespace, String service) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service);
  }

  private static ResolveOrdinaryLookRequest request() {
    return ResolveOrdinaryLookRequest.newBuilder()
        .setRoom(
            ReadOrdinaryLookRoomRequest.newBuilder()
                .setSchemaVersion(1)
                .setPlacement(placement())
                .setOperationalRegionUuid(REGION))
        .build();
  }

  private static CanonicalInitialPlayerLocationRequest placement() {
    return CanonicalInitialPlayerLocationRequest.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(PLACEMENT)
        .setExpectedTarget(target())
        .setCanonicalAccountUuid("66666666-6666-4666-8666-666666666666")
        .setCharacterUuid(CHARACTER)
        .setAssignmentUuid("77777777-7777-4777-8777-777777777777")
        .setAssignmentIntentDigest("a".repeat(64))
        .setActiveLifecycleEpoch(3)
        .build();
  }

  private static PreseededActorAssignmentExpectedTarget target() {
    return PreseededActorAssignmentExpectedTarget.newBuilder()
        .setCanonicalTenantUuid(TENANT)
        .setGameInstanceId(GAME)
        .setWorldSlug("small-world")
        .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
        .build();
  }

  private static ReadPreseededActorAssignmentReceiptRequest receiptRequest() {
    var placement = placement();
    return ReadPreseededActorAssignmentReceiptRequest.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(PLACEMENT)
        .setAssignmentUuid(placement.getAssignmentUuid())
        .setCanonicalAccountUuid(placement.getCanonicalAccountUuid())
        .setCharacterUuid(CHARACTER)
        .setIntentDigest(placement.getAssignmentIntentDigest())
        .setExpectedTarget(target())
        .build();
  }

  private static ReadOrdinaryLookRoomResponse room() {
    return ReadOrdinaryLookRoomResponse.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(PLACEMENT)
        .setCharacterUuid(CHARACTER)
        .setOperationalRegionUuid(REGION)
        .setLifecycleEpoch(3)
        .setLocationVersion(2)
        .setSnapshot(
            RoomSnapshot.newBuilder()
                .setTenantId(TENANT)
                .setGameInstanceId(GAME)
                .setRoomInstanceId("R-7")
                .setRoomName("Mill Pond")
                .setShortDescription("Still water.")
                .setLongDescription("Still water.")
                .setWorldSnapshotId(MARKER)
                .addExits(
                    RoomExitSnapshot.newBuilder()
                        .setLabel("north")
                        .setDirection("north")
                        .setTargetRoomInstanceId("R-8")))
        .build();
  }

  private static ReadOrdinaryLookGroundResponse ground() {
    var request = receiptRequest();
    return ReadOrdinaryLookGroundResponse.newBuilder()
        .setActor(
            ReadPreseededActorAssignmentReceiptResponse.newBuilder()
                .setSchemaVersion(1)
                .setPlacementOperationUuid(request.getPlacementOperationUuid())
                .setAssignmentUuid(request.getAssignmentUuid())
                .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
                .setCharacterUuid(request.getCharacterUuid())
                .setIntentDigest(request.getIntentDigest())
                .setExpectedTarget(target())
                .setStatus(
                    PreseededActorAssignmentReceiptStatus
                        .PRESEEDED_ACTOR_ASSIGNMENT_RECEIPT_STATUS_ASSIGNED)
                .setCorePayload(
                    PreseededActorAssignmentCorePayload.newBuilder()
                        .setActorKind(
                            CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                        .setDisplayName("Walker")))
        .setRoom(ROOM)
        .setEntitySnapshotId(MARKER)
        .setEmptyGroundVerified(true)
        .build();
  }

  private static final class Result implements StreamObserver<ResolveOrdinaryLookResponse> {
    private ResolveOrdinaryLookResponse response;
    private Throwable failure;
    private boolean completed;

    @Override
    public void onNext(ResolveOrdinaryLookResponse value) {
      response = value;
    }

    @Override
    public void onError(Throwable error) {
      failure = error;
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
