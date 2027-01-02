package net.firedevops.firemud.entitymanagement.items;

import com.google.protobuf.CodedOutputStream;
import io.grpc.Context;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.common.authoring.PlayerFactRules;
import net.firedevops.firemud.common.authoring.WorldThings;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.ItemFact.Holder;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.LookContents;
import net.firedevops.firemud.entitymanagement.v1.LookGround;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.RoomSubject;
import net.firedevops.firemud.gamesession.v1.LookProof;
import net.firedevops.firemud.gamesession.v1.LookRead;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.Record;
import org.jooq.Result;
import org.postgresql.jdbc.PgStatement;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Read only the projected actors, the exact region and their holders from the same snapshot. */
public final class ItemReads {
  private static final int MAX_ITEMS = 200;
  private static final ObjectMapper JSON = new ObjectMapper();
  // The published population part is byte-bounded. Only the leading row for each room
  // carries its visible subjects, including rooms with no ground items.
  private static final String POPULATION =
      """
      SELECT i.*, p.subjects::text AS subjects,
          v.keys AS fact_keys, held.kinds AS held_kinds
      FROM (SELECT items.*, row_number() OVER (PARTITION BY n ORDER BY item_id) AS row_number
            FROM (%s) items) i
      LEFT JOIN LATERAL (
        SELECT jsonb_agg(jsonb_build_object(
            'name', coalesce(definition->>'name', definition->'names'->>0),
            'present', definition->'present',
            'look', definition->'look'
          ) ORDER BY is_person DESC, source_key) AS subjects
        FROM entity_room_population
        WHERE i.n=i.lead AND i.row_number=1 AND tenant_id=i.read_tenant
          AND game_instance_id=i.world AND game_version_id=i.canonical_version_uuid
          AND room_instance_id=i.room
      ) p ON true
      LEFT JOIN LATERAL (
        SELECT array_agg(f.fact_key ORDER BY f.fact_key) AS keys
        FROM (
          SELECT fact_key FROM entity_player_fact
          WHERE i.row_number=1 AND tenant_id=i.read_tenant AND namespace_id=i.read_namespace
            AND character_id=i.reader AND (expires_at IS NULL OR expires_at>statement_timestamp())
          ORDER BY fact_key LIMIT 257
        ) f
      ) v ON true
      LEFT JOIN LATERAL (
        SELECT array_agg(k.kind_id::text ORDER BY k.kind_id) AS kinds
        FROM (
          SELECT item.kind_id FROM entity_item item
          JOIN entity_item_kind kind ON kind.tenant_id=item.tenant_id AND kind.kind_id=item.kind_id
              AND kind.game_version_id=i.canonical_version_uuid AND kind.stacks=item.stacks
          WHERE i.row_number=1 AND item.tenant_id=i.read_tenant AND item.namespace_id=i.read_namespace
            AND item.character_id=i.reader
          ORDER BY item.item_id LIMIT 201
        ) k
      ) held ON true
      ORDER BY i.n, i.item_id
      """;
  // The existing Game Logic client receive limit for this unary response.
  private static final int MAX_LOOK_RESPONSE_BYTES = 4 * 1024 * 1024;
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
      FROM jsonb_to_recordset(?::jsonb) q(tenant uuid,world uuid,ns uuid,actor uuid,account uuid,realm uuid,scope text,
        n int,room bigint)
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
        SELECT a.*, q.tenant,q.ns,q.actor,q.world,q.room,q.n,
               coalesce(r.last_batch_tick,-1) AS applied,
               min(q.n) OVER (PARTITION BY q.room,a.canonical_version_uuid) AS lead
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
          SELECT h.n, h.lead, h.tenant AS read_tenant, h.ns AS read_namespace, h.actor AS reader, h.world, h.room, h.runtime_entity_id, h.projection_generation, h.projection_fence, h.applied,
                 h.canonical_version_uuid, f.*
          FROM h LEFT JOIN LATERAL (
          """;
  private static final String END = KIND + ") f ON true ORDER BY h.n, f.item_id";
  // The first player in each room brings its ground for everyone else there.
  private static final String SHARED_GROUND =
      "SELECT * FROM (" + GROUND + ") ground WHERE h.n=h.lead";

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
    var contents = ground(dsl, List.of(read));
    var answer = contents.getAnswers(0);
    if (!answer.hasProof()) throw Status.FAILED_PRECONDITION.asRuntimeException();
    return ReadLookEntitiesResponse.newBuilder()
        .setProof(answer.getProof())
        .addAllItems(contents.getGrounds(answer.getGround()).getItemsList())
        .addAllSubjects(contents.getGrounds(answer.getGround()).getSubjectsList())
        .build();
  }

  public static ReadLookContentsResponse ground(DSLContext dsl, List<LookRead> reads) {
    var rows = snapshot(dsl, reads, Holder.HOLDER_GROUND);
    var response = new GroundResponseBudget(reads.size(), MAX_LOOK_RESPONSE_BYTES);
    for (int n = 0; n < reads.size(); n++) {
      var own = rows.get(n);
      int lead = own == null ? n : own.getFirst().get("lead", Integer.class);
      if (own == null || rows.get(lead).size() > MAX_ITEMS) {
        response.empty();
        continue;
      }
      var viewer = Viewer.of(own.getFirst(), lead);
      if (viewer.facts().size() > 256) {
        response.empty();
        continue;
      }
      response.add(
          viewer,
          proof(reads.get(n), own),
          () ->
              LookGround.newBuilder()
                  .addAllItems(facts(rows.get(lead), Holder.HOLDER_GROUND))
                  .addAllSubjects(subjects(rows.get(lead), viewer))
                  .build());
    }
    return response.build();
  }

  private record Viewer(
      int lead, UUID tenant, java.util.Set<String> facts, java.util.Set<String> kinds) {
    static Viewer of(Record row, int lead) {
      return new Viewer(
          lead,
          row.get("read_tenant", UUID.class),
          values(row.get("fact_keys", String[].class)),
          values(row.get("held_kinds", String[].class)));
    }

    private static java.util.Set<String> values(String[] values) {
      return values == null ? java.util.Set.of() : java.util.Set.copyOf(Arrays.asList(values));
    }
  }

  private static List<RoomSubject> subjects(List<Record> rows, Viewer viewer) {
    var visible =
        PlayerFactRules.visible(
            viewer.facts(),
            key -> viewer.kinds().contains(WorldThings.kindId(viewer.tenant(), key).toString()));
    var result = new java.util.ArrayList<RoomSubject>();
    String authored = rows.getFirst().get("subjects", String.class);
    if (authored != null) {
      for (var definition : JSON.readTree(authored)) {
        if (!PlayerFactRules.applies(
            definition.get("present").isNull() ? null : definition.get("present"), visible))
          continue;
        var subject =
            RoomSubject.newBuilder()
                .setName(definition.get("name").asText())
                .setLook(text(PlayerFactRules.firstLine(definition.get("look"), visible)));
        result.add(subject.build());
      }
    }
    return result;
  }

  private static String text(tools.jackson.databind.JsonNode line) {
    return line == null ? "" : line.get("say").asText();
  }

  /** A complete room and answer fit together, or this player gets the existing empty answer. */
  static final class GroundResponseBudget {
    private static final LookContents EMPTY = LookContents.getDefaultInstance();
    private static final int EMPTY_BYTES =
        CodedOutputStream.computeMessageSize(ReadLookContentsResponse.ANSWERS_FIELD_NUMBER, EMPTY);

    private final ReadLookContentsResponse.Builder response = ReadLookContentsResponse.newBuilder();
    private final Map<Object, Integer> grounds = new HashMap<>();
    private long remaining;

    GroundResponseBudget(int reads, int limit) {
      // Every request keeps its answer position, even if its full answer does not fit.
      remaining = (long) limit - (long) reads * EMPTY_BYTES;
      if (remaining < 0) throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
    }

    void empty() {
      response.addAnswers(EMPTY);
    }

    void add(Object lead, LookProof proof, Supplier<LookGround> groundSource) {
      Integer index = grounds.get(lead);
      var ground = index == null ? groundSource.get() : null;
      int position = index == null ? response.getGroundsCount() : index;
      var answer = LookContents.newBuilder().setProof(proof).setGround(position).build();
      long cost =
          CodedOutputStream.computeMessageSize(
                  ReadLookContentsResponse.ANSWERS_FIELD_NUMBER, answer)
              - EMPTY_BYTES;
      if (ground != null) {
        cost +=
            CodedOutputStream.computeMessageSize(
                ReadLookContentsResponse.GROUNDS_FIELD_NUMBER, ground);
      }
      if (cost > remaining) {
        empty();
        return;
      }
      remaining -= cost;
      if (ground != null) {
        grounds.put(lead, position);
        response.addGrounds(ground);
      }
      response.addAnswers(answer);
    }

    ReadLookContentsResponse build() {
      return response.build();
    }
  }

  static ReadCarriedResponse carried(DSLContext dsl, ReadCarriedRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty())
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    var rows = snapshot(dsl, List.of(request.getRead()), Holder.HOLDER_CARRIED).get(0);
    if (rows == null || rows.size() > MAX_ITEMS)
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    return ReadCarriedResponse.newBuilder()
        .setProof(proof(request.getRead(), rows))
        .addAllItems(facts(rows, Holder.HOLDER_CARRIED))
        .build();
  }

  /** Each player's rows by position. A player who can't be confirmed has none. */
  private static Map<Integer, Result<Record>> snapshot(
      DSLContext dsl, List<LookRead> reads, Holder holder) {
    RegionLookEvidence.requireReads(reads);
    var floor = reads.getFirst().getFloor();
    var players = JsonNodeFactory.instance.arrayNode();
    for (int n = 0; n < reads.size(); n++) {
      var q = players.addObject().put("n", n);
      q.put("room", reads.get(n).getFloor().getRoomInstanceId());
      player(q, reads.get(n).getPlayer());
    }
    boolean room = holder == Holder.HOLDER_GROUND;
    String query =
        room
            ? POPULATION.formatted(SNAPSHOT + DETAILS + SHARED_GROUND + END)
            : SNAPSHOT + DETAILS + CARRIED + END;
    return dsl.resultQuery(
            query,
            players.toString(),
            UUID.fromString(floor.getRegion().getRegionId()),
            floor.getRegionEpoch())
        .fetch()
        .intoGroups(row -> row.get("n", Integer.class));
  }

  private static LookProof proof(LookRead read, List<Record> rows) {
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
            + read.getFloor().getRegionEpoch()
            + ":"
            + applied;
    return RegionLookEvidence.proof(read, applied, version);
  }

  private static List<ItemFact> facts(List<Record> rows, Holder holder) {
    return rows.stream()
        .filter(row -> row.get("item_id") != null)
        .map(row -> fact(row, holder))
        .toList();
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
