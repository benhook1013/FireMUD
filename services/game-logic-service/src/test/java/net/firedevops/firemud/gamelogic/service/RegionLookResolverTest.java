package net.firedevops.firemud.gamelogic.service;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.firedevops.firemud.common.command.RegionCommandExamples.LOOK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.worldmanagement.v1.LookRoomSnapshot;
import net.firedevops.firemud.worldmanagement.v1.ReadLookRoomResponse;
import net.firedevops.firemud.worldmanagement.v1.RoomExitSnapshot;
import net.firedevops.firemud.worldmanagement.v1.RoomSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class RegionLookResolverTest {
  private final LookAggregationService projection =
      new LookAggregationService(null, null, new LookResultRenderer());
  private final List<LookRead> rooms = new ArrayList<>();
  private final List<LookRead> contents = new ArrayList<>();
  private final List<Deadline> deadlines = new ArrayList<>();

  @Test
  void startsBothReadsBeforeWaitingAndKeepsIndependentVersionsAndThePreviousText() {
    var first = new CompletableFuture<ReadLookRoomResponse>();
    var resolver =
        new RegionLookResolver(
            (request, deadline) -> {
              rooms.add(request.getRead());
              assertThat(request.getPreferredLocale()).isEqualTo("en-NZ");
              deadlines.add(deadline);
              return first;
            },
            (request, deadline) -> {
              contents.add(request.getRead());
              deadlines.add(deadline);
              first.complete(room(rooms.getFirst()));
              return completedFuture(entities(request.getRead()));
            },
            projection);
    var response = resolver.resolve(LOOK.toBuilder().setPreferredLocale("en-NZ").build());
    assertThat(rooms).containsExactly(read(LOOK));
    assertThat(contents).containsExactly(read(LOOK).toBuilder().setWork(LOOK.getEntity()).build());
    assertThat(deadlines).hasSize(2).containsOnly(deadlines.getFirst());
    assertThat(response.getWorld().getAppliedWorkTick()).isEqualTo(8);
    assertThat(response.getEntity().getAppliedWorkTick()).isEqualTo(3);
    assertThat(response.getEntity().getServedThroughTick()).isEqualTo(9);
    var look = response.getLook();
    assertThat(look.getWorldSnapshotId()).isEqualTo("world-8");
    assertThat(look.getEntitySnapshotId()).isEqualTo("entity-3");
    assertThat(look.getLookSnapshotId()).contains("world-8", "entity-3");
    assertThat(look.getRoomInstance().getRoomInstanceId()).isEqualTo("R-101");
    assertThat(look.getRoomName()).isEqualTo("Mill Pond");
    assertThat(look.getLongDescription()).isEqualTo("Still water.");
    assertThat(look.getExitsList())
        .singleElement()
        .satisfies(exit -> {
          assertThat(exit.getLabel()).isEqualTo("north");
          assertThat(exit.getTargetRoomInstanceId()).isEqualTo("R-102");
        });
  }

  @Test
  void returnsOnlyTheCorrectedRoomAfterOnePairOfReads() {
    var discarded = new CompletableFuture<ReadLookEntitiesResponse>();
    var resolver =
        new RegionLookResolver(
            (request, deadline) -> {
              rooms.add(request.getRead());
              return completedFuture(correction(102));
            },
            (request, deadline) -> {
              contents.add(request.getRead());
              return discarded;
            },
            projection);
    assertThat(resolver.resolve(LOOK))
        .isEqualTo(ResolveRegionLookResponse.newBuilder().setCorrectedRoomInstanceId(102).build());
    assertThat(discarded.isCancelled()).isTrue();
    assertThat(rooms).hasSize(1);
    assertThat(contents).hasSize(1);
  }

  @Test
  void refusesACorrectionThatNamesNoOtherRoom() {
    for (long room : new long[] {0, -1, 101}) {
      refused(
          new RegionLookResolver(
              (r, d) -> completedFuture(correction(room)),
              (r, d) -> completedFuture(entities(r.getRead())),
              projection),
          LOOK,
          Status.Code.FAILED_PRECONDITION);
    }
  }

  @Test
  void refusesAnUnscopedActorOrIncompleteSpanBeforeCallingEitherService() {
    var resolver =
        new RegionLookResolver(
            (request, deadline) -> {
              throw new AssertionError();
            },
            (request, deadline) -> {
              throw new AssertionError();
            },
            projection);
    for (var request :
        List.of(
            LOOK.toBuilder().setPlayer(LOOK.getPlayer().toBuilder().setAccountId("1")),
            LOOK.toBuilder().setPlayer(LOOK.getPlayer().toBuilder().clearSessionId()),
            LOOK.toBuilder()
                .setPlayer(LOOK.getPlayer().toBuilder().setTenantId(LOOK.getPlayer().getRealmId())),
            LOOK.toBuilder().setFloor(LOOK.getFloor().toBuilder().clearCommittedTick()),
            LOOK.toBuilder().setWorld(LOOK.getWorld().toBuilder().setLastWorkTick(10)),
            LOOK.toBuilder()
                .setEntity(LOOK.getEntity().toBuilder().setNoLaterWorkThroughTick(8)))) {
      refused(resolver, request.build(), Status.Code.INVALID_ARGUMENT);
    }
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> resolver.resolve(LOOK)).isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void rejectsMixedScopesMissingVersionsAndUnprovenWork() {
    var good = room(read(LOOK)).getRoom();
    var proof = good.getProof();
    for (var wrong :
        List.of(
            good.toBuilder().setProof(proof.toBuilder().setAppliedWorkTick(7)),
            good.toBuilder().setProof(proof.toBuilder().clearComponentVersion()),
            good.toBuilder().setProof(proof.toBuilder().setServedThroughTick(8)),
            good.toBuilder().setSnapshot(good.getSnapshot().toBuilder().setRoomInstanceId("R-102")),
            good.toBuilder().setSnapshot(good.getSnapshot().toBuilder().setGameInstanceId("other")),
            good.toBuilder()
                .setSnapshot(good.getSnapshot().toBuilder().setWorldSnapshotId("other")))) {
      refused(
          new RegionLookResolver(
              (r, d) -> completedFuture(ReadLookRoomResponse.newBuilder().setRoom(wrong).build()),
              (r, d) -> completedFuture(entities(r.getRead())),
              projection),
          LOOK,
          Status.Code.FAILED_PRECONDITION);
    }
    var other = LOOK.getFloor().toBuilder().setRegionEpoch(2);
    var seen = entities(read(LOOK).toBuilder().setWork(LOOK.getEntity()).build());
    for (var wrong :
        List.of(
            seen.getProof().toBuilder().setFloor(other),
            seen.getProof().toBuilder().setAppliedWorkTick(2),
            seen.getProof().toBuilder().setFloor(other.setRegionEpoch(1).setRoomInstanceId(102)))) {
      refused(
          new RegionLookResolver(
              (r, d) -> completedFuture(room(r.getRead())),
              (r, d) -> completedFuture(seen.toBuilder().setProof(wrong).build()),
              projection),
          LOOK,
          Status.Code.FAILED_PRECONDITION);
    }
  }

  @Test
  void failureDoesNotLeakProviderDetailsAndCancelsTheOtherRead() {
    var outstanding = new CompletableFuture<ReadLookEntitiesResponse>();
    var resolver =
        new RegionLookResolver(
            (r, d) ->
                CompletableFuture.failedFuture(
                    Status.UNAVAILABLE.withDescription("source").asRuntimeException()),
            (r, d) -> outstanding,
            projection);
    refused(resolver, LOOK, Status.Code.UNAVAILABLE);
    assertThat(outstanding.isCancelled()).isTrue();
  }

  @Test
  void cannotOutliveTheCaller() {
    var outstanding = new CompletableFuture<ReadLookRoomResponse>();
    var resolver =
        new RegionLookResolver(
            (r, d) -> outstanding, (r, d) -> completedFuture(entities(r.getRead())), projection);
    try (var timer = Executors.newSingleThreadScheduledExecutor();
        var context = Context.current().withDeadlineAfter(100, TimeUnit.MILLISECONDS, timer)) {
      context.run(() -> refused(resolver, LOOK, Status.Code.DEADLINE_EXCEEDED));
    }
    assertThat(outstanding.isCancelled()).isTrue();
  }

  private static void refused(
      RegionLookResolver resolver, ResolveRegionLookRequest request, Status.Code code) {
    assertThatThrownBy(() -> resolver.resolve(request))
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure -> {
              assertThat(failure.getStatus().getCode()).isEqualTo(code);
              assertThat(failure.getStatus().getDescription()).isNull();
            });
  }

  @Test
  void listsTheThingsLyingHere() {
    var lamp =
        ItemFact.newBuilder()
            .setKind(ItemKind.newBuilder().setName("a brass lamp").setPlural("brass lamps"))
            .setHolder(ItemFact.Holder.HOLDER_GROUND)
            .setQuantity(1)
            .build();
    var coins =
        lamp.toBuilder()
            .setKind(ItemKind.newBuilder().setName("a copper coin").setPlural("copper coins"))
            .setQuantity(12)
            .build();
    var resolver =
        new RegionLookResolver(
            (query, limit) -> completedFuture(room(query.getRead())),
            (query, limit) ->
                completedFuture(
                    entities(query.getRead()).toBuilder().addItems(lamp).addItems(coins).build()),
            projection);
    assertThat(resolver.resolve(LOOK).getLook().getLongDescription()).isEqualTo("Still water.");
    assertThat(resolver.resolve(LOOK).getLook().getGround())
        .isEqualTo("On the ground: a brass lamp and 12 copper coins.");
  }

  @Test
  void privatePossessionsNeverAppearOnTheGround() {
    var privateItem =
        new RegionLookResolver(
            (query, limit) -> completedFuture(room(query.getRead())),
            (query, limit) ->
                completedFuture(
                    entities(query.getRead()).toBuilder()
                        .addItems(
                            ItemFact.newBuilder()
                                .setHolder(ItemFact.Holder.HOLDER_CARRIED)
                                .setQuantity(1)
                                .setKind(
                                    ItemKind.newBuilder()
                                        .setName("a brass lamp")
                                        .setPlural("brass lamps")))
                        .build()),
            projection);
    refused(privateItem, LOOK, Status.Code.FAILED_PRECONDITION);
  }

  private static LookRead read(ResolveRegionLookRequest request) {
    return LookRead.newBuilder()
        .setFloor(request.getFloor())
        .setPlayer(request.getPlayer())
        .setWork(request.getWorld())
        .build();
  }

  private static ReadLookRoomResponse correction(long room) {
    return ReadLookRoomResponse.newBuilder().setCorrectedRoomInstanceId(room).build();
  }

  private static ReadLookRoomResponse room(LookRead read) {
    return ReadLookRoomResponse.newBuilder()
        .setRoom(
            LookRoomSnapshot.newBuilder()
                .setProof(RegionLookEvidence.proof(read, 8, "world-8"))
                .setSnapshot(
                    RoomSnapshot.newBuilder()
                        .setTenantId(read.getPlayer().getTenantId())
                        .setGameInstanceId(read.getPlayer().getGameInstanceId())
                        .setRoomInstanceId("R-" + read.getFloor().getRoomInstanceId())
                        .setRoomName("Mill Pond")
                        .setShortDescription("Still water.")
                        .setLongDescription("Still water.")
                        .setWorldSnapshotId("world-8")
                        .addExits(
                            RoomExitSnapshot.newBuilder()
                                .setLabel("north")
                                .setTargetRoomInstanceId("R-102"))))
        .build();
  }

  private static ReadLookEntitiesResponse entities(LookRead read) {
    return ReadLookEntitiesResponse.newBuilder()
        .setProof(RegionLookEvidence.proof(read, 3, "entity-3"))
        .build();
  }
}
