package net.firedevops.firemud.gamesession.region;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import java.util.Collection;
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
      // Everything here is found by key. Without this, a batch can look large enough next to one
      // world's players for PostgreSQL to read the whole table instead.
      tx.fetch(
          "select set_config('lock_timeout','500ms',true),"
              + " set_config('statement_timeout','2s',true),"
              + " set_config('enable_seqscan','off',true)");
      return work.apply(tx);
    });
  }

  enum SealFailure {
    RETRY,
    STALL,
    UNKNOWN
  }

  /** A known rollback only permits another seal when the failure was transient. */
  static SealFailure sealFailure(Throwable failure) {
    for (var cause = failure; cause != null; cause = cause.getCause())
      // The pool had no connection to lend. Its exception may carry the last connection error.
      if (cause instanceof java.sql.SQLTransientConnectionException) return SealFailure.RETRY;
    String state = sqlState(failure);
    // A lost connection, shutdown or lost commit reply can hide a committed transaction.
    if (state == null || state.startsWith("08") || state.startsWith("57P") || state.equals("40003"))
      return SealFailure.UNKNOWN;
    return switch (state) {
      case "55P03", "57014", "40001", "40P01" -> SealFailure.RETRY;
      default -> SealFailure.STALL;
    };
  }

  static String sqlState(Throwable failure) {
    for (var cause = failure; cause != null; cause = cause.getCause())
      if (cause instanceof java.sql.SQLException sql) return sql.getSQLState();
    return null;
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

  /**
   * Installing and settling an owner shut out every intake and every tick. Take this only there,
   * because each waits for intake that is under way.
   */
  static Record lockForOwnerChange(DSLContext tx, CommandRegion scope) {
    return lock(tx, scope, "for update");
  }

  static Record lockForOwnerChange(DSLContext tx, RegionOwner expected) {
    return installed(lockForOwnerChange(tx, expected.getRegion()), expected);
  }

  /**
   * One tick or session change at a time. Intake runs alongside, so anything that reads or changes
   * the commands of an actor must also hold {@link #lockActors} before it reads them.
   */
  static Record lockForWork(DSLContext tx, CommandRegion scope) {
    return lock(tx, scope, "for no key update");
  }

  static Record lockForWork(DSLContext tx, RegionOwner expected) {
    return installed(lockForWork(tx, expected.getRegion()), expected);
  }

  private static Record lock(DSLContext tx, CommandRegion scope, String strength) {
    return tx.fetchSingle(
        "select * from gs_command_region where " + REGION + strength,
        scope.getTenantId(),
        scope.getGameInstanceId(),
        scope.getRegionId());
  }

  private static Record installed(Record row, RegionOwner expected) {
    require(owner(row).equals(expected));
    return row;
  }

  record ActorKey(String namespace_id, String actor_id) {
    ActorKey(PickedMove move) {
      this(move.getPlayer().getPlayableStateNamespaceId(), move.getPlayer().getCharacterId());
    }
  }

  /**
   * The order intake uses: sessions, then actors, each by ID. Read the commands in a later
   * statement, whose snapshot sees everything intake saved while this waited.
   */
  static void lockSessionsAndActors(
      DSLContext tx, CommandRegion scope, Collection<ActorKey> actors) {
    lockRows(tx, "gs_command_session", scope, actors);
    lockActors(tx, scope, actors);
  }

  /** Enough only for work that never changes a session row. */
  static void lockActors(DSLContext tx, CommandRegion scope, Collection<ActorKey> actors) {
    lockRows(tx, "gs_command_actor", scope, actors);
  }

  private static void lockRows(
      DSLContext tx, String table, CommandRegion scope, Collection<ActorKey> actors) {
    // One lookup for each actor. Joined to the whole world instead, PostgreSQL can expect a few
    // actors there and read them all.
    tx.fetch(
        """
        select 1 from (select distinct * from jsonb_to_recordset(?::jsonb) as k(namespace_id uuid,actor_id uuid)
          order by namespace_id,actor_id) k
        cross join lateral (select 1 from
        """
            + table
            + """
               t where (t.tenant_id,t.game_instance_id,t.namespace_id,t.actor_id)
                =(?::uuid,?::uuid,k.namespace_id,k.actor_id) offset 0 for update) locked
            """,
        json(actors),
        scope.getTenantId(),
        scope.getGameInstanceId());
  }

  private static String waiting(String columns, String actor, String kind, String order) {
    return "(select "
        + columns
        + " from gs_region_command w where"
        + " (w.tenant_id,w.game_instance_id,w.region_id,w.region_epoch,w.namespace_id,w.actor_id)=("
        + "%1$s.tenant_id,%1$s.game_instance_id,%1$s.region_id,%1$s.region_epoch,".formatted(actor)
        + "%1$s.namespace_id,%1$s.actor_id)".formatted(actor)
        + " and w.state='WAITING' and "
        + kind
        + " order by "
        + order
        + ")";
  }

  /**
   * One actor's waiting place work, for a lateral join to a gs_command_actor row. The working table
   * is usually almost empty when PostgreSQL measures it, so every index looks equally cheap. Asking
   * for the order leans it towards the index on the actor, not the one that lists the whole region.
   */
  static String waitingPlaceWork(String columns, String actor) {
    return waiting(columns, actor, "w.depends_on_place", "w.actor_order");
  }

  /** Everything the actor has waiting. Each half matches one partial index. */
  static String waitingWork(String actor) {
    return waitingPlaceWork("*", actor)
        + " union all "
        + waiting(
            "*", actor, "not w.depends_on_place", "w.lane,w.priority,w.due_tick_id,w.actor_order");
  }

  static void require(boolean valid) {
    if (!valid) throw new IllegalStateException("Regional command precondition changed");
  }
}
