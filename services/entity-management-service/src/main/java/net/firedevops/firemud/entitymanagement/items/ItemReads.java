package net.firedevops.firemud.entitymanagement.items;

import io.grpc.Context;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.postgresql.jdbc.PgStatement;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Read only the projected actor, the exact region and one holder from the same snapshot. */
public final class ItemReads {
  private static final String ACTOR_QUERY =
      """
      SELECT a.canonical_version_uuid, p.runtime_entity_id, p.projection_generation, p.projection_fence
      FROM LATERAL (
        SELECT * FROM entity_preseeded_actor_runtime_projections
        WHERE tenant_uuid=q.tenant AND playable_state_namespace_id=q.ns
          AND game_instance_id=q.world::text AND character_uuid=q.actor
          AND projection_state='CURRENT'
        LIMIT 1
      ) p
      CROSS JOIN LATERAL (
        SELECT * FROM (
          -- OFFSET 0 keeps this on the primary key. Without fresh statistics the planner can pick
          -- the unique name index and read every character in the namespace for each player.
          SELECT * FROM entity_preseeded_actor_assignment_operations
          WHERE assignment_uuid=p.assignment_uuid OFFSET 0
        ) o
        WHERE intent_digest=p.intent_digest
          AND published_owner_proof_digest=p.published_owner_proof_digest
          AND character_uuid=p.character_uuid AND tenant_uuid=p.tenant_uuid
          AND playable_state_namespace_id=p.playable_state_namespace_id
          AND game_instance_id=p.game_instance_id
          AND account_uuid=q.account AND (q.realm IS NULL OR realm_uuid=q.realm)
          AND playable_state_scope=q.scope AND status='ASSIGNED'
          AND completed_at IS NOT NULL AND actor_kind='PLAYER'
          AND publication_evidence_format='CANONICAL_UUID' AND original_grant_digest IS NOT NULL
        LIMIT 1
      ) a
      CROSS JOIN LATERAL (
        SELECT 1 FROM characters
        WHERE character_uuid=a.character_uuid AND tenant_uuid=a.tenant_uuid
          AND account_uuid=a.account_uuid AND account_id=a.source_account_row_id
          AND name=a.display_name AND playable_state_namespace_id=a.playable_state_namespace_id
          AND playable_state_scope=a.playable_state_scope
          AND actor_identity_status='OWNER_RESOLVED' AND actor_identity_quarantine_reason IS NULL
        LIMIT 1 /*lock*/
      ) c
      """;
  private static final String ACTORS =
      """
      FROM jsonb_to_recordset(?::jsonb) q(tenant uuid,world uuid,ns uuid,actor uuid,account uuid,realm uuid,scope text)
      CROSS JOIN LATERAL (
      """
          + ACTOR_QUERY
          + ") a ";
  static final String PLAYERS = ACTORS.replace("/*lock*/", "");
  static final String LOCK_PLAYERS = ACTORS.replace("/*lock*/", "FOR SHARE");
  static final String DETAILS =
      """
      SELECT i.*, k.name, k.plural, k.words, k.can_carry, k.holds, k.worn_where AS slot,
             k.game_version_id, k.unusable
      FROM (
      """;

  /** The holder's current game version defines an item. Its own version only keeps its name. */
  static final String KIND =
      """
      ) i CROSS JOIN LATERAL (
          SELECT d.*, false AS unusable FROM entity_item_kind d
          WHERE d.tenant_id=i.tenant_id AND d.kind_id=i.kind_id
            AND d.game_version_id=h.canonical_version_uuid AND d.stacks=i.stacks
          UNION ALL
          SELECT d.*, true FROM entity_item_kind d
          WHERE d.tenant_id=i.tenant_id AND d.kind_id=i.kind_id
            AND d.game_version_id=i.kind_version_id AND i.kind_version_id<>h.canonical_version_uuid
          ORDER BY unusable LIMIT 1
      ) k
      """;

  static final String GROUND =
      """
      SELECT * FROM entity_item WHERE tenant_id=h.tenant AND game_instance_id=h.world
          AND room_instance_id=h.room ORDER BY item_id LIMIT 201
      """;
  static final String CARRIED =
      """
      SELECT * FROM entity_item WHERE tenant_id=h.tenant AND namespace_id=h.ns
          AND character_id=h.actor ORDER BY item_id LIMIT 201
      """;
  static final String CONTENTS =
      """
      SELECT * FROM entity_item WHERE tenant_id=h.tenant AND container_id=h.container
          ORDER BY item_id LIMIT 201
      """;
  private static final String SNAPSHOT =
      """
      WITH h AS MATERIALIZED (
        SELECT a.*, q.tenant,q.ns,q.actor,q.world,?::bigint AS room,
               coalesce(r.last_batch_tick,-1) AS applied
      """
          + PLAYERS
          + """
            LEFT JOIN LATERAL (
              SELECT region_epoch,last_batch_tick FROM entity_item_region
              WHERE tenant_id=q.tenant AND game_instance_id=q.world AND region_id=? LIMIT 1
            ) r ON true
            WHERE (r.region_epoch IS NULL OR r.region_epoch=?)
              AND NOT EXISTS (SELECT 1 FROM entity_item_setup s
                 WHERE s.tenant_id=q.tenant AND s.game_instance_id=q.world
                   AND s.game_version_id<>a.canonical_version_uuid)
              AND NOT EXISTS (SELECT 1 FROM room_ground_inventory WHERE game_instance_id=q.world::text
                 UNION ALL SELECT 1 FROM container_instances WHERE game_instance_id=q.world::text
                 UNION ALL SELECT 1 FROM item_instances WHERE game_instance_id=q.world::text
                 UNION ALL SELECT 1 FROM item_stacks WHERE game_instance_id=q.world::text)
          )
          SELECT h.runtime_entity_id, h.projection_generation, h.projection_fence, h.applied,
                 h.canonical_version_uuid, f.*
          FROM h LEFT JOIN LATERAL (
          """
          + DETAILS;
  private static final String END = KIND + ") f ON true ORDER BY f.item_id";

  private ItemReads() {}

  /** Bounds every statement by its caller's remaining time, after pool checkout. */
  public static DSLContext timed(DSLContext dsl) {
    return dsl.configuration()
        .deriveAppending(
            ExecuteListener.onExecuteStart(ctx -> {
              try {
                var jdbc = ctx.statement();
                if (jdbc == null) throw Status.UNAVAILABLE.asRuntimeException();
                jdbc.unwrap(PgStatement.class)
                    .setQueryTimeoutMs(
                        RegionLookEvidence.statementTimeoutMillis(Context.current().getDeadline()));
              } catch (SQLException failure) {
                throw Status.UNAVAILABLE.withCause(failure).asRuntimeException();
              }
            }))
        .dsl();
  }

  static void player(ObjectNode q, PlayerExecutionContext player) {
    q.put("tenant", player.getTenantId())
        .put("world", player.getGameInstanceId())
        .put("ns", player.getPlayableStateNamespaceId())
        .put("actor", player.getCharacterId())
        .put("account", player.getAccountId())
        .put("scope", "PLAYABLE_STATE_SCOPE_" + player.getPlayableStateScope());
    if (!player.getRealmId().isEmpty()) q.put("realm", player.getRealmId());
  }

  public static ReadLookEntitiesResponse ground(DSLContext dsl, LookRead read) {
    var snapshot = snapshot(dsl, read, Holder.HOLDER_GROUND);
    return ReadLookEntitiesResponse.newBuilder()
        .setProof(snapshot.getProof())
        .addAllItems(snapshot.getItemsList())
        .build();
  }

  static ReadCarriedResponse carried(DSLContext dsl, ReadCarriedRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty())
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    return snapshot(dsl, request.getRead(), Holder.HOLDER_CARRIED);
  }

  private static ReadCarriedResponse snapshot(DSLContext dsl, LookRead read, Holder holder) {
    RegionLookEvidence.requireRead(read);
    var floor = read.getFloor();
    var players = JsonNodeFactory.instance.arrayNode();
    player(players.addObject(), read.getPlayer());
    var rows =
        dsl.resultQuery(
                SNAPSHOT + (holder == Holder.HOLDER_GROUND ? GROUND : CARRIED) + END,
                floor.getRoomInstanceId(),
                players.toString(),
                UUID.fromString(floor.getRegion().getRegionId()),
                floor.getRegionEpoch())
            .fetch();
    if (rows.isEmpty() || rows.size() > 200) throw Status.FAILED_PRECONDITION.asRuntimeException();
    var first = rows.getFirst();
    long applied = first.get("applied", Long.class);
    String version =
        "entity:"
            + first.get("runtime_entity_id", Long.class)
            + ":"
            + first.get("projection_generation", Long.class)
            + ":"
            + first.get("projection_fence", Long.class)
            + ":"
            + floor.getRegionEpoch()
            + ":"
            + applied;
    var result =
        ReadCarriedResponse.newBuilder().setProof(RegionLookEvidence.proof(read, applied, version));
    for (var row : rows) {
      if (row.get("item_id") == null) continue;
      result.addItems(fact(row, holder));
    }
    return result.build();
  }

  static ItemKind kind(Record row) {
    return ItemKind.newBuilder()
        .setKindId(row.get("kind_id", String.class))
        .setGameVersionId(row.get("game_version_id", String.class))
        .setName(row.get("name", String.class))
        .setPlural(row.get("plural", String.class))
        .addAllWords(Arrays.asList(row.get("words", String[].class)))
        .setStacks(row.get("stacks", Boolean.class))
        .setCanCarry(row.get("can_carry", Boolean.class))
        .setHolds(row.get("holds", Integer.class))
        .setWornWhere(Objects.toString(row.get("slot"), ""))
        .build();
  }

  static ItemFact fact(Record row, Holder holder) {
    return ItemFact.newBuilder()
        .setItemId(row.get("item_id", String.class))
        .setVersion(row.get("version", Long.class))
        .setQuantity(row.get("quantity", Integer.class))
        .setHolder(holder)
        .setContainerId(Objects.toString(row.get("container_id"), ""))
        .setWornWhere(Objects.toString(row.get("worn_where"), ""))
        .setKind(kind(row))
        .setUnusable(row.get("unusable", Boolean.class))
        .build();
  }
}
