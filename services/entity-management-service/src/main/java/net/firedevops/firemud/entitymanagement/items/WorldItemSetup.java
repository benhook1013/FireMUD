package net.firedevops.firemud.entitymanagement.items;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.WorldItemPlan;
import net.firedevops.firemud.common.authoring.WorldPopulation;
import net.firedevops.firemud.common.authoring.WorldThings;
import net.firedevops.firemud.entitymanagement.v1.ItemKind;
import net.firedevops.firemud.entitymanagement.v1.SetUpWorldItemsRequest;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;

/** Internal launch step. Only a new instance gets starting items, even after those items move. */
public final class WorldItemSetup {
  public record Placement(long roomInstanceId, UUID kindId, int quantity) {}

  private final DSLContext dsl;
  private final TransactionTemplate write;
  private final int groundLimit;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected DSLContext is a shared service dependency")
  public WorldItemSetup(DSLContext dsl, PlatformTransactionManager transactions, int groundLimit) {
    if (groundLimit < 1 || groundLimit > 200)
      throw new IllegalArgumentException("Invalid ground capacity");
    this.dsl = dsl;
    this.write = new TransactionTemplate(transactions);
    this.groundLimit = groundLimit;
  }

  void install(SetUpWorldItemsRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty())
      throw new IllegalArgumentException("Unknown setup fields");
    var kinds = request.getKindsList();
    WorldThings part = null;
    if (!request.getPublishedPopulation().isEmpty()) {
      part = WorldThings.fromStored(request.getPublishedPopulation().toByteArray());
      var rooms = request.getPopulationRoomsMap();
      if (new HashSet<>(rooms.values()).size() != rooms.size())
        throw new IllegalArgumentException("Population rooms must be distinct");
      try {
        if (!request.equals(
            WorldItemPlan.request(
                UUID.fromString(request.getTenantId()),
                UUID.fromString(request.getGameInstanceId()),
                UUID.fromString(request.getGameVersionId()),
                part,
                rooms::get))) throw new IllegalArgumentException("Inconsistent launch plan");
      } catch (IllegalStateException absent) {
        throw new IllegalArgumentException("Missing population room");
      }
    } else if (request.getPopulationRoomsCount() > 0) {
      throw new IllegalArgumentException("Population rooms without definitions");
    }
    install(
        UUID.fromString(request.getTenantId()),
        UUID.fromString(request.getGameInstanceId()),
        UUID.fromString(request.getGameVersionId()),
        kinds,
        request.getGroundList().stream()
            .map(start -> {
              if (start.getKind() < 0 || start.getKind() >= kinds.size())
                throw new IllegalArgumentException("Unknown starting kind");
              return new Placement(
                  start.getRoomInstanceId(),
                  UUID.fromString(kinds.get(start.getKind()).getKindId()),
                  start.getQuantity());
            })
            .toList(),
        part,
        request.getPopulationRoomsMap());
  }

  public void install(
      UUID tenant, UUID instance, UUID version, List<ItemKind> kinds, List<Placement> ground) {
    install(tenant, instance, version, kinds, ground, null, Map.of());
  }

  private void install(
      UUID tenant,
      UUID instance,
      UUID version,
      List<ItemKind> kinds,
      List<Placement> ground,
      WorldThings part,
      Map<String, Long> rooms) {
    if (nil(tenant) || nil(instance) || nil(version))
      throw new IllegalArgumentException("Missing launch identity");
    Map<String, ItemKind> byId = new TreeMap<>();
    for (var kind : kinds) {
      var id = UUID.fromString(kind.getKindId());
      if (!kind.getUnknownFields().asMap().isEmpty()
          || nil(id)
          || !id.toString().equals(kind.getKindId())
          || !version.toString().equals(kind.getGameVersionId())
          || byId.putIfAbsent(kind.getKindId(), kind) != null
          || !label(kind.getName())
          || !label(kind.getPlural())
          || kind.getWordsCount() == 0
          || kind.getWordsList().stream().anyMatch(word -> !label(word))
          || kind.getHolds() < 0
          || kind.getHolds() > 200
          || (!kind.getWornWhere().isEmpty() && !label(kind.getWornWhere()))
          || (kind.getStacks() && (!kind.getWornWhere().isEmpty() || kind.getHolds() > 0))) {
        throw new IllegalArgumentException("Invalid item kind");
      }
    }
    var closeLines = new HashMap<String, String>();
    if (part != null) {
      part.things()
          .keySet()
          .forEach(key -> {
            String id = WorldThings.kindId(tenant, key).toString();
            closeLines.put(id, part.population().portableExamineLines(key));
          });
    }
    var setup = JsonNodeFactory.instance.objectNode();
    var definitions = setup.putArray("definitions");
    for (var kind : byId.values()) {
      var definition =
          definitions
              .addObject()
              .put("id", kind.getKindId())
              .put("name", kind.getName())
              .put("plural", kind.getPlural())
              .put("stacks", kind.getStacks())
              .put("portable", kind.getCanCarry())
              .put("holds", kind.getHolds())
              .put("slot", kind.getWornWhere());
      var words = definition.putArray("words");
      kind.getWordsList().forEach(words::add);
      String authored = closeLines.getOrDefault(kind.getKindId(), "");
      if (!authored.isEmpty()) definition.put("examine_lines", authored);
    }
    var placements = setup.putArray("ground");
    var entries = new HashMap<Long, Integer>();
    var stacks = new HashSet<String>();
    int count = 0;
    // The digest covers this order, so a repeat may list the same things differently.
    var ordered =
        ground.stream()
            .sorted(
                Comparator.comparingLong(Placement::roomInstanceId)
                    .thenComparing(Placement::kindId)
                    .thenComparingInt(Placement::quantity))
            .toList();
    for (var placement : ordered) {
      var kind = byId.get(placement.kindId().toString());
      int n = placement.quantity();
      long room = placement.roomInstanceId();
      if (room <= 0
          || kind == null
          || n <= 0
          || (kind.getStacks() && !stacks.add(room + "/" + kind.getKindId())))
        throw new IllegalArgumentException("Invalid starting item");
      int slots = kind.getStacks() ? 1 : n;
      if (slots > groundLimit || entries.merge(room, slots, Integer::sum) > groundLimit)
        throw new IllegalArgumentException("Room capacity exceeded");
      count = Math.addExact(count, slots);
      placements
          .addObject()
          .put("room", room)
          .put("kind", kind.getKindId())
          .put("stacks", kind.getStacks())
          .put("qty", n);
    }
    var population = JsonNodeFactory.instance.arrayNode();
    if (part != null) {
      var residents = part.population();
      for (boolean person : List.of(false, true)) {
        for (WorldPopulation.Entry entry : person ? residents.people() : residents.fixed()) {
          Long room = rooms.get(entry.room());
          if (room == null || room <= 0)
            throw new IllegalArgumentException("Missing population room");
          population
              .addObject()
              .put("person", person)
              .put("key", entry.key())
              .put("room", room)
              .put("definition", entry.definition());
        }
      }
      setup.put("populationDigest", part.digest());
      setup.set("population", population);
    }
    int expected = count;
    write.executeWithoutResult(status -> {
      dsl.execute("SET LOCAL lock_timeout = '2s'");
      String input = setup.toString();
      if (dsl.execute(
              """
              INSERT INTO entity_item_setup(tenant_id,game_instance_id,game_version_id,setup_digest)
              VALUES (?,?,?,sha256(convert_to(?::text,'UTF8'))) ON CONFLICT DO NOTHING
              """,
              tenant,
              instance,
              version,
              input)
          == 0) {
        if (dsl.fetchOptional(
                """
                SELECT 1 FROM entity_item_setup WHERE tenant_id=? AND game_instance_id=?
                  AND game_version_id=? AND setup_digest=sha256(convert_to(?::text,'UTF8'))
                """,
                tenant,
                instance,
                version,
                input)
            .isEmpty()) throw new IllegalArgumentException("Different setup for this instance");
        return;
      }
      // Another launch must see these definitions before it compares its own.
      dsl.fetch(
          "SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "entity-item-kinds/" + tenant);
      // The setup receipt distinguishes an empty published version from a new one.
      var other =
          dsl.fetchOptional(
              """
              SELECT p.part_digest FROM entity_item_setup s
              LEFT JOIN entity_room_population p USING (tenant_id,game_instance_id)
              WHERE s.tenant_id=? AND s.game_version_id=? AND s.game_instance_id<>? LIMIT 1
              """,
              tenant,
              version,
              instance);
      if (other.isPresent()
          && !java.util.Objects.equals(
              other.get().get(0, String.class), population.isEmpty() ? null : part.digest()))
        throw new IllegalArgumentException("Different population for this game version");
      if (other.isEmpty()) {
        if (dsl.fetchOptional(
                """
                SELECT 1 FROM jsonb_to_recordset(?::jsonb) AS n(id uuid,stacks boolean,holds int)
                JOIN entity_item_kind k ON k.tenant_id=? AND k.kind_id=n.id
                  AND (k.stacks<>n.stacks OR (k.holds>0)<>(n.holds>0)) LIMIT 1
                """,
                definitions.toString(),
                tenant)
            .isPresent())
          throw new IllegalArgumentException(
              "An item kind can't start or stop stacking or holding things");
        dsl.execute(
            """
            INSERT INTO entity_item_kind (tenant_id,kind_id,game_version_id,name,plural,words,stacks,can_carry,holds,worn_where,examine_lines)
            SELECT ?,id,?,name,plural,words,stacks,portable,holds,nullif(slot,''),examine_lines::jsonb
            FROM jsonb_to_recordset(?::jsonb) AS k(id uuid,name text,plural text,words text[],stacks boolean,portable boolean,holds int,slot text,examine_lines text)
            ORDER BY id ON CONFLICT DO NOTHING
            """,
            tenant,
            version,
            definitions.toString());
      }
      var json = new tools.jackson.databind.ObjectMapper();
      var published =
          dsl.fetch(
                  """
                  SELECT *,worn_where AS slot FROM entity_item_kind
                  WHERE tenant_id=? AND game_version_id=? ORDER BY kind_id
                  """,
                  tenant,
                  version)
              .map(row -> {
                var kind = ItemReads.kind(row);
                String expectedLines = closeLines.getOrDefault(kind.getKindId(), "");
                String storedLines =
                    row.get("examine_lines", org.jooq.JSONB.class) == null
                        ? ""
                        : row.get("examine_lines", org.jooq.JSONB.class).data();
                if ((!expectedLines.isEmpty() || !storedLines.isEmpty())
                    && (expectedLines.isEmpty()
                        || storedLines.isEmpty()
                        || !json.readTree(expectedLines).equals(json.readTree(storedLines))))
                  throw new IllegalArgumentException(
                      "Different inspection lines for this game version");
                return kind;
              });
      if (!published.equals(List.copyOf(byId.values())))
        throw new IllegalArgumentException("Different item definitions for this game version");
      int inserted =
          dsl.execute(
              """
              INSERT INTO entity_item(tenant_id,item_id,kind_id,kind_version_id,stacks,quantity,version,game_instance_id,room_instance_id)
              SELECT ?,uuidv7(),kind,?,stacks,CASE WHEN stacks THEN qty ELSE 1 END,1,?,room
              FROM jsonb_to_recordset(?::jsonb) AS p(room bigint,kind uuid,stacks boolean,qty int)
              CROSS JOIN LATERAL generate_series(1,CASE WHEN p.stacks THEN 1 ELSE p.qty END)
              """,
              tenant,
              version,
              instance,
              placements.toString());
      if (inserted != expected) throw new IllegalStateException("Incomplete starting inventory");
      if (!population.isEmpty()) {
        int placed =
            dsl.execute(
                """
                INSERT INTO entity_room_population (tenant_id, game_instance_id, game_version_id, room_instance_id,
                    is_person, source_key, definition, part_digest)
                SELECT ?,?,?,room,person,key,definition::jsonb,?
                FROM jsonb_to_recordset(?::jsonb) AS r(room bigint, person boolean, key text, definition text)
                """,
                tenant,
                instance,
                version,
                part.digest(),
                population.toString());
        if (placed != population.size())
          throw new IllegalStateException("Incomplete room population");
      }
    });
  }

  private static boolean label(String text) {
    return !text.isBlank()
        && text.length() <= 128
        && text.equals(text.strip())
        && text.chars().allMatch(c -> c >= 32 && c < 127);
  }

  private static boolean nil(UUID id) {
    return id == null || id.equals(new UUID(0, 0));
  }
}
