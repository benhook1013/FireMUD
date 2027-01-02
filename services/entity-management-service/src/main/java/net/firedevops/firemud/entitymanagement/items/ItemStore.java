package net.firedevops.firemud.entitymanagement.items;

import static net.firedevops.firemud.entitymanagement.items.ItemHolder.carried;
import static net.firedevops.firemud.entitymanagement.items.ItemHolder.ground;
import static net.firedevops.firemud.entitymanagement.items.ItemHolder.inside;

import io.grpc.Status;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.command.ItemBatchContract;
import net.firedevops.firemud.common.command.MoveBatchContract;
import net.firedevops.firemud.common.command.RegionalWords.ItemNames;
import net.firedevops.firemud.entitymanagement.v1.ItemBatch;
import net.firedevops.firemud.entitymanagement.v1.ItemBatchAnswers;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemFacts;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsResponse;
import net.firedevops.firemud.entitymanagement.v1.SealedItem;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import net.firedevops.firemud.gamesession.v1.PlayerAction.Kind;
import org.jooq.DSLContext;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Bounded holder lookups. SQL statement count is independent of the number of commands. */
final class ItemStore {
  private static final String HOLDERS =
      """
      SELECT h.n, f.*
      FROM jsonb_to_recordset(?::jsonb) h(n integer,tenant uuid,canonical_version_uuid uuid,
          ns uuid,actor uuid,world uuid,room bigint,container uuid)
      CROSS JOIN LATERAL (
      """
          + ItemReads.DETAILS
          + "("
          + ItemReads.CARRIED
          + ") UNION ALL ("
          + ItemReads.GROUND
          + ") UNION ALL ("
          + ItemReads.CONTENTS
          + ")"
          + ItemReads.KIND
          + ") f ORDER BY h.n, f.item_id";
  private final DSLContext dsl;
  private final int carryLimit;
  private final int groundLimit;

  ItemStore(DSLContext dsl, int carryLimit, int groundLimit) {
    if (carryLimit < 1 || carryLimit > 200 || groundLimit < 1 || groundLimit > 200)
      throw new IllegalArgumentException("Invalid item capacity");
    this.dsl = dsl;
    this.carryLimit = carryLimit;
    this.groundLimit = groundLimit;
  }

  ReadItemFactsResponse facts(ReadItemFactsRequest request) {
    var turn = request.getTurn();
    var owner = turn.getOwner();
    var moves = request.getMovesList();
    if (!request.getUnknownFields().asMap().isEmpty()
        || !turn.getUnknownFields().asMap().isEmpty()
        || !MoveBatchContract.validOwner(owner)
        || !turn.hasTickId()
        || turn.getTickId() < 0
        || moves.isEmpty()) throw new IllegalArgumentException("Invalid item turn");
    var actors = new HashSet<String>();
    var commands = new HashSet<String>();
    for (var move : moves) {
      if (!ItemBatchContract.validPick(owner, move)
          || !actors.add(move.getPlayer().getCharacterId())
          || !commands.add(move.getCommandId()))
        throw new IllegalArgumentException("Invalid item pick");
    }
    var region = owner.getRegion();
    if (dsl.fetchOptional(
            """
            SELECT 1 FROM entity_item_region WHERE tenant_id=? AND game_instance_id=? AND region_id=?
              AND region_epoch=? AND executor_fence=? AND owner_count=? AND last_batch_tick<?
            """,
            UUID.fromString(region.getTenantId()),
            UUID.fromString(region.getGameInstanceId()),
            UUID.fromString(region.getRegionId()),
            owner.getRegionEpoch(),
            owner.getExecutorFence(),
            owner.getOwnerCount(),
            turn.getTickId())
        .isEmpty()) throw Status.FAILED_PRECONDITION.asRuntimeException();
    var world = world(moves, false);
    var version = world.version();
    var roots =
        load(region.getTenantId(), roots(moves.stream().filter(world::has).toList()), version);
    var names = new ItemNames();
    var response = ReadItemFactsResponse.newBuilder().setTurn(turn);
    var readers = new LinkedHashMap<ItemHolder, List<ItemFacts.Builder>>();
    for (var move : moves) {
      var facts = response.addFactsBuilder().setCommandId(move.getCommandId());
      if (!world.has(move) || !roots.has(carried(move), ground(move))) {
        facts.setUnreadable(true);
        continue;
      }
      facts.addAllItems(roots.items().get(carried(move)).values());
      facts.addAllItems(roots.items().get(ground(move)).values());
      if (move.getAction().getKind() != Kind.KIND_TAKE) continue;

      // Preserve every candidate for Game Logic, including ambiguous names and non-containers.
      var matches =
          names.matches(facts.getItemsList(), move.getAction().getContainer(), item -> true);
      if (matches.size() != 1) continue;
      var target = matches.firstEntry().getValue();
      if (target.getKind().getHolds() > 0) {
        readers.computeIfAbsent(inside(target.getItemId()), key -> new ArrayList<>()).add(facts);
      }
    }
    var contents = load(region.getTenantId(), readers.keySet(), version);
    readers.forEach((key, requests) -> {
      if (!contents.has(key)) {
        for (var facts : requests) facts.clearItems().setUnreadable(true);
        return;
      }
      var children = contents.items().get(key).values();
      for (var facts : requests) facts.addAllItems(children);
    });
    return response.build();
  }

  private static Set<ItemHolder> roots(List<PickedMove> moves) {
    var keys = new LinkedHashSet<ItemHolder>();
    for (var move : moves) {
      keys.add(carried(move));
      keys.add(ground(move));
    }
    return keys;
  }

  /** Even an empty inventory needs exclusion. Lock in a single order across regions. */
  private void lock(String tenant, Set<ItemHolder> keys) {
    var names = JsonNodeFactory.instance.arrayNode();
    for (var key : keys)
      names.add("entity-item/" + tenant + "/" + key.type() + "/" + key.scope() + "/" + key.id());
    dsl.fetch(
        """
        SELECT pg_advisory_xact_lock(k) FROM (
          SELECT DISTINCT hashtextextended(value,0) AS k FROM jsonb_array_elements_text(?::jsonb)
          ORDER BY k
        ) ordered
        """,
        names.toString());
  }

  /** The version its launch gave this world, and the actors whose records agree with it. */
  private record World(String version, Set<String> actors) {
    boolean has(PickedMove move) {
      return actors.contains(move.getPlayer().getCharacterId());
    }
  }

  /** One actor's missing or contradictory record never decides for the others. */
  private World world(List<PickedMove> moves, boolean write) {
    var players = JsonNodeFactory.instance.arrayNode();
    for (var move : moves) ItemReads.player(players.addObject(), move.getPlayer());
    var rows =
        dsl.fetch(
            "SELECT q.actor,a.canonical_version_uuid "
                + (write ? ItemReads.LOCK_PLAYERS : ItemReads.PLAYERS)
                + """
                CROSS JOIN LATERAL (
                  SELECT 1 FROM entity_item_setup s
                  WHERE s.tenant_id=q.tenant AND s.game_instance_id=q.world
                    AND s.game_version_id=a.canonical_version_uuid LIMIT 1
                ) s
                """,
            players.toString());
    var actors = new HashSet<String>();
    for (var row : rows) actors.add(row.get(0, String.class));
    return new World(rows.isEmpty() ? "" : rows.getFirst().get(1, String.class), actors);
  }

  /** A holder beyond any limit is left out whole. Only those who need it are refused. */
  private record Loaded(Map<ItemHolder, Map<String, ItemFact>> items, Set<ItemHolder> overfull) {
    boolean has(ItemHolder... holders) {
      return Arrays.stream(holders).noneMatch(overfull::contains);
    }
  }

  private Loaded load(String tenant, Set<ItemHolder> holders, String version) {
    var keys = List.copyOf(holders);
    var request = JsonNodeFactory.instance.arrayNode();
    var result = new HashMap<ItemHolder, Map<String, ItemFact>>();
    for (var key : keys) {
      int n = request.size();
      key.put(
          request
              .addObject()
              .put("n", n)
              .put("tenant", tenant)
              .put("canonical_version_uuid", version));
      result.put(key, new LinkedHashMap<>());
    }
    if (!keys.isEmpty()) {
      for (var row : dsl.fetch(HOLDERS, request.toString())) {
        var key = keys.get(row.get("n", Integer.class));
        var item = ItemReads.fact(row, key.type());
        var current = result.get(key);
        current.put(item.getItemId(), item);
      }
    }
    var overfull = new HashSet<ItemHolder>();
    result.forEach((key, items) -> {
      if (items.size() > 200) overfull.add(key);
    });
    result.keySet().removeAll(overfull);
    return new Loaded(result, overfull);
  }

  ItemBatchAnswers apply(ItemBatch batch) {
    var tenant = batch.getTurn().getOwner().getRegion().getTenantId();
    var moves = batch.getMembersList().stream().map(SealedItem::getMove).toList();
    // Take every lock before reading, as an unreadable actor is only known afterwards.
    var keys = roots(moves);
    var awards = new HashSet<String>();
    for (var member : batch.getMembersList()) {
      var plan = member.getMutation();
      if (!plan.getContainerId().isEmpty()) keys.add(inside(plan.getContainerId()));
      if (member.getMove().getAction().getKind() == Kind.KIND_CREATE) awards.add(plan.getKindId());
    }
    lock(tenant, keys);
    var world = world(moves, true);
    var version = world.version();
    if (world.actors().isEmpty()) {
      keys.clear();
      awards.clear();
    }
    var held = load(tenant, keys, version);
    var exams =
        moves.stream()
            .filter(world::has)
            .filter(move -> move.getAction().getKind() == Kind.KIND_EXAMINE)
            .toList();
    var region = batch.getTurn().getOwner().getRegion();
    var inspection =
        new RoomFactInspection(
            dsl,
            UUID.fromString(tenant),
            UUID.fromString(region.getGameInstanceId()),
            version,
            exams);
    var changes =
        new ItemChanges(
            held.items(),
            kinds(dsl, tenant, version, awards),
            member ->
                world.has(member.getMove())
                    && held.has(
                        carried(member.getMove()),
                        ground(member.getMove()),
                        inside(member.getMutation().getContainerId())),
            carryLimit,
            groundLimit,
            inspection);
    var result = changes.apply(batch);
    changes.persist(this, batch);
    inspection.persist(dsl);
    return result;
  }

  static Map<String, ItemKind> kinds(
      DSLContext dsl, String tenant, String version, Set<String> ids) {
    var result = new HashMap<String, ItemKind>();
    if (ids.isEmpty()) return result;
    var kinds = JsonNodeFactory.instance.arrayNode();
    ids.forEach(kinds::add);
    for (var row :
        dsl.fetch(
            """
            SELECT k.*,k.worn_where AS slot FROM jsonb_array_elements_text(?::jsonb) id
            CROSS JOIN LATERAL (SELECT * FROM entity_item_kind
              WHERE tenant_id=? AND kind_id=id.value::uuid AND game_version_id=? LIMIT 1) k
            """,
            kinds.toString(),
            UUID.fromString(tenant),
            UUID.fromString(version))) {
      var kind = ItemReads.kind(row);
      result.put(kind.getKindId(), kind);
    }
    return result;
  }

  void save(ItemBatch batch, ArrayNode deleted, ArrayNode writes, ArrayNode audit) {
    var turn = batch.getTurn();
    var region = turn.getOwner().getRegion();
    var tenant = UUID.fromString(region.getTenantId());
    int removed =
        dsl.execute(
            """
            DELETE FROM entity_item WHERE tenant_id=? AND item_id=ANY(
                ARRAY(SELECT value::uuid FROM jsonb_array_elements_text(?::jsonb)))
            """,
            tenant,
            deleted.toString());
    int changed =
        dsl.execute(
            """
            INSERT INTO entity_item (tenant_id,item_id,kind_id,kind_version_id,stacks,quantity,version,
              namespace_id,character_id,game_instance_id,room_instance_id,container_id,worn_where)
            SELECT ?,id,kind,defined,stacks,qty,version,ns,actor,world,room,container,slot
            FROM jsonb_to_recordset(?::jsonb) AS w(id uuid,kind uuid,defined uuid,stacks boolean,qty int,version bigint,
              ns uuid,actor uuid,world uuid,room bigint,container uuid,slot text)
            ON CONFLICT (tenant_id,item_id) DO UPDATE SET quantity=excluded.quantity,version=excluded.version,
              namespace_id=excluded.namespace_id,character_id=excluded.character_id,
              game_instance_id=excluded.game_instance_id,room_instance_id=excluded.room_instance_id,
              container_id=excluded.container_id,worn_where=excluded.worn_where,
              kind_version_id=excluded.kind_version_id
            WHERE entity_item.version<excluded.version AND entity_item.kind_id=excluded.kind_id
            """,
            tenant,
            writes.toString());
    int recorded =
        dsl.execute(
            """
            INSERT INTO entity_item_change (tenant_id,game_instance_id,effect_id,character_id,
                room_instance_id,action,kind_id,item_id,container_id,quantity)
            SELECT ?,?,effect,actor,room,action,kind,item,container,quantity
            FROM jsonb_to_recordset(?::jsonb) AS a(effect uuid,actor uuid,room bigint,action text,
               kind uuid,item uuid,container uuid,quantity int)
            """,
            tenant,
            UUID.fromString(region.getGameInstanceId()),
            audit.toString());
    if (removed != deleted.size() || changed != writes.size() || recorded != audit.size())
      throw new IllegalStateException("Incomplete item change");
  }
}
