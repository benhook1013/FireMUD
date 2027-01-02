package net.firedevops.firemud.entitymanagement.items;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.security.PrivateMethodAccess;
import net.firedevops.firemud.entitymanagement.v1.HealthActor;
import net.firedevops.firemud.entitymanagement.v1.HealthValue;
import net.firedevops.firemud.entitymanagement.v1.ReadRegionHealthRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadRegionHealthResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionHealthServiceGrpc;
import org.jooq.DSLContext;
import tools.jackson.databind.node.JsonNodeFactory;

/** Current Entity-owned HP for an admitted player, without inspecting another actor. */
final class RegionHealthRpc extends RegionHealthServiceGrpc.RegionHealthServiceImplBase {
  private final PrivateMethodAccess access;
  private final DSLContext dsl;

  RegionHealthRpc(PrivateMethodAccess access, DSLContext dsl) {
    this.access = access;
    this.dsl = ItemReads.timed(dsl);
  }

  @Override
  public void readRegionHealth(
      ReadRegionHealthRequest request, StreamObserver<ReadRegionHealthResponse> reply) {
    ReadRegionHealthResponse response;
    try {
      access.requireCaller(RegionHealthServiceGrpc.getReadRegionHealthMethod().getFullMethodName());
      response = read(dsl, request);
    } catch (StatusRuntimeException status) {
      reply.onError(status);
      return;
    } catch (RuntimeException unavailable) {
      reply.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    reply.onNext(response);
    reply.onCompleted();
  }

  static ReadRegionHealthResponse read(DSLContext db, ReadRegionHealthRequest request) {
    var owner = request.getOwner();
    var region = owner.getRegion();
    var player = request.getPlayer();
    if (!request.getUnknownFields().asMap().isEmpty()
        || !player.getUnknownFields().asMap().isEmpty()
        || !MoveBatchContract.validOwner(owner)
        || !region.getTenantId().equals(player.getTenantId())
        || !region.getGameInstanceId().equals(player.getGameInstanceId())
        || !MoveBatchContract.uuid(player.getPlayableStateNamespaceId())
        || !MoveBatchContract.uuid(player.getCharacterId())
        || !MoveBatchContract.uuid(player.getAccountId())
        || (!player.getRealmId().isEmpty() && !MoveBatchContract.uuid(player.getRealmId()))
        || !("SHARED".equals(player.getPlayableStateScope())
            || "ISOLATED".equals(player.getPlayableStateScope()))) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    var players = JsonNodeFactory.instance.arrayNode();
    ItemReads.player(players.addObject(), player);
    var row =
        db.fetchOne(
            "SELECT h.current_hp,h.maximum_hp,h.revision "
                + ItemReads.PLAYERS
                + """
                JOIN entity_item_region r ON r.tenant_id=q.tenant AND r.game_instance_id=q.world
                JOIN entity_region_health_state h
                  ON h.tenant_id=q.tenant AND h.game_instance_id=q.world AND h.region_id=r.region_id
                  AND h.namespace_id=q.ns AND h.actor_id=q.actor
                WHERE r.region_id=? AND r.region_epoch=? AND r.owner_count=? AND r.executor_fence=?
                """,
            players.toString(),
            UUID.fromString(region.getRegionId()),
            owner.getRegionEpoch(),
            owner.getOwnerCount(),
            owner.getExecutorFence());
    if (row == null) throw Status.FAILED_PRECONDITION.asRuntimeException();
    return ReadRegionHealthResponse.newBuilder()
        .setOwner(owner)
        .setActor(
            HealthActor.newBuilder()
                .setNamespaceId(player.getPlayableStateNamespaceId())
                .setActorId(player.getCharacterId()))
        .setValue(
            HealthValue.newBuilder()
                .setCurrent(row.get("current_hp", Integer.class))
                .setMaximum(row.get("maximum_hp", Integer.class))
                .setRevision(row.get("revision", Long.class)))
        .build();
  }
}
