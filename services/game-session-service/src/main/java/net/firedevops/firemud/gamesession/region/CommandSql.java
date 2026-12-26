package net.firedevops.firemud.gamesession.region;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.gamesession.region.RegionCommands.Address;
import net.firedevops.firemud.gamesession.v1.ActorPlace;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** PostgreSQL row locks, typed record sets and data-modifying CTEs for the regional queue. */
final class CommandSql {
  private CommandSql() {}

  private static final ObjectMapper JSON = new ObjectMapper();

  static <T> T transaction(DSLContext db, Function<DSLContext, T> work) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Region commands require a separate short transaction");
    return db.transactionResult(configuration -> {
      var tx = configuration.dsl();
      tx.execute("set transaction isolation level read committed");
      tx.fetch(
          "select set_config('lock_timeout','40ms',true),"
              + " set_config('statement_timeout','2s',true)");
      return work.apply(tx);
    });
  }

  static String json(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (JsonProcessingException invalid) {
      throw new IllegalArgumentException("Invalid command records", invalid);
    }
  }

  static boolean uuid(String value) {
    try {
      var id = UUID.fromString(value);
      return !id.equals(new UUID(0, 0)) && id.toString().equals(value);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  static String text(Record r, String name) {
    return r.get(name, String.class);
  }

  static long number(Record r, String name) {
    return r.get(name, Long.class);
  }

  static CommandRegion region(Record r) {
    return CommandRegion.newBuilder()
        .setTenantId(text(r, "tenant_id"))
        .setGameInstanceId(text(r, "game_instance_id"))
        .setRegionId(text(r, "region_id"))
        .build();
  }

  static RegionOwner owner(Record r) {
    return RegionOwner.newBuilder()
        .setRegion(region(r))
        .setRegionEpoch(number(r, "region_epoch"))
        .setExecutorFence(text(r, "executor_fence"))
        .setOwnerCount(number(r, "owner_count"))
        .build();
  }

  static Address address(Record r) {
    return new Address(
        region(r),
        text(r, "connection_server"),
        CommandHolder.newBuilder()
            .setSessionId(text(r, "session_id"))
            .setBindingGeneration(text(r, "binding_generation"))
            .setFrontEndGeneration(number(r, "front_end_generation"))
            .build());
  }

  static PickedMove move(Record r) {
    return move(r, null);
  }

  static PickedMove move(Record r, ActorPlace sealedPlace) {
    var player =
        PlayerExecutionContext.newBuilder()
            .setAccountId(text(r, "subject_id"))
            .setTenantId(text(r, "tenant_id"))
            .setGameInstanceId(text(r, "game_instance_id"))
            .setPlayableStateNamespaceId(text(r, "namespace_id"))
            .setPlayableStateScope(text(r, "playable_state_scope"))
            .setCharacterId(text(r, "actor_id"))
            .setSessionId(text(r, "session_id"));
    if (r.get("realm_id") != null) player.setRealmId(text(r, "realm_id"));
    var request = ByteString.copyFrom(r.get("normalized_request", byte[].class));
    if (!request.isValidUtf8() || !request.toStringUtf8().startsWith("v1:"))
      throw new IllegalStateException("Unknown normalized command version");
    var pick =
        PickedMove.newBuilder()
            .setPlayer(player)
            .setCommandId(text(r, "command_id"))
            .setCommandRevision(number(r, "command_revision"))
            .setActorOrder(number(r, "actor_order"))
            .setBindingGeneration(text(r, "binding_generation"))
            .setContentFingerprint(ByteString.copyFrom(r.get("content_fingerprint", byte[].class)));
    if (r.get("is_step", Boolean.class))
      return pick.setDirection(request.toStringUtf8().substring(3)).build();
    var place =
        sealedPlace != null
            ? sealedPlace
            : ActorPlace.newBuilder()
                .setRoomInstanceId(number(r, "room_instance_id"))
                .setLocationVersion(number(r, "location_version"))
                .setLifecycleEpoch(number(r, "lifecycle_epoch"))
                .build();
    return pick.setPlace(place).setAction(RegionIntake.decode(request)).build();
  }

  static final String REGION = " (tenant_id,game_instance_id,region_id)=(?::uuid,?::uuid,?::uuid) ";

  static Record lock(DSLContext tx, CommandRegion scope) {
    return tx.fetchSingle(
        "select * from gs_command_region where " + REGION + " for update",
        scope.getTenantId(),
        scope.getGameInstanceId(),
        scope.getRegionId());
  }

  static Record lock(DSLContext tx, RegionOwner expected) {
    var row = lock(tx, expected.getRegion());
    require(owner(row).equals(expected));
    return row;
  }

  static void require(boolean valid) {
    if (!valid) throw new IllegalStateException("Regional command precondition changed");
  }
}
