package net.firedevops.firemud.entitymanagement.items;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.common.authoring.PlayerFactRules;
import net.firedevops.firemud.common.authoring.WorldThings;
import net.firedevops.firemud.common.command.InspectionNames;
import net.firedevops.firemud.entitymanagement.v1.ItemFact;
import net.firedevops.firemud.entitymanagement.v1.RoomSubject;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import org.jooq.DSLContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

final class RoomFactInspection {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final Map<Long, List<JsonNode>> rooms = new HashMap<>();
  private final PortableLines portable;
  private final PlayerFactRows facts;

  RoomFactInspection(
      DSLContext dsl, UUID tenant, UUID instance, String version, Collection<PickedMove> picks) {
    facts = new PlayerFactRows(dsl, picks);
    portable = new PortableLines(ids -> portableLines(dsl, tenant, version, ids));
    if (picks.isEmpty()) return;
    var roomNumbers = JsonNodeFactory.instance.arrayNode();
    picks.stream()
        .map(pick -> pick.getPlace().getRoomInstanceId())
        .distinct()
        .forEach(roomNumbers::add);
    for (var row :
        dsl.fetch(
            """
            SELECT p.room_instance_id, p.definition::text
            FROM jsonb_array_elements_text(?::jsonb) AS room(id)
            JOIN entity_room_population p ON p.tenant_id=? AND p.game_instance_id=? AND p.game_version_id=?::uuid
                AND p.room_instance_id=room.id::bigint
            ORDER BY p.room_instance_id,p.is_person DESC,p.source_key
            """,
            roomNumbers.toString(),
            tenant,
            instance,
            version)) {
      rooms
          .computeIfAbsent(row.get(0, Long.class), ignored -> new ArrayList<>())
          .add(JSON.readTree(row.get(1, String.class)));
    }
  }

  private static Map<String, JsonNode> portableLines(
      DSLContext dsl, UUID tenant, String version, Set<String> ids) {
    var result = new HashMap<String, JsonNode>();
    var kindIds = JsonNodeFactory.instance.arrayNode();
    ids.forEach(kindIds::add);
    for (var row :
        dsl.fetch(
            """
            SELECT kind.kind_id::text, kind.examine_lines::text
            FROM jsonb_array_elements_text(?::jsonb) AS requested(id)
            JOIN entity_item_kind kind ON kind.tenant_id=? AND kind.game_version_id=?::uuid
                AND kind.kind_id=requested.id::uuid
            WHERE kind.examine_lines IS NOT NULL
            """,
            kindIds.toString(),
            tenant,
            version)) {
      result.put(row.get(0, String.class), JSON.readTree(row.get(1, String.class)));
    }
    return result;
  }

  // Earlier sealed commands can place a new kind on the ground before an EXAMINE.
  // Read only the actual ground kinds, and remember absent lines as well as present ones.
  static final class PortableLines {
    private final Function<Set<String>, Map<String, JsonNode>> load;
    private final Set<String> seen = new HashSet<>();
    private final Map<String, JsonNode> lines = new HashMap<>();

    PortableLines(Function<Set<String>, Map<String, JsonNode>> load) {
      this.load = load;
    }

    void include(Collection<ItemFact> ground) {
      var missing = new HashSet<String>();
      for (var item : ground) {
        var id = item.getKind().getKindId();
        if (!seen.contains(id)) missing.add(id);
      }
      if (missing.isEmpty()) return;
      lines.putAll(load.apply(Set.copyOf(missing)));
      seen.addAll(missing);
    }

    JsonNode get(String kindId) {
      return lines.get(kindId);
    }
  }

  String examine(
      PickedMove move,
      String playerName,
      Collection<ItemFact> inventory,
      Collection<ItemFact> ground) {
    var held = new HashSet<String>();
    for (var item : inventory) if (!item.getUnusable()) held.add(item.getKind().getKindId());
    UUID tenant = UUID.fromString(move.getPlayer().getTenantId());
    var known = facts.active(move);
    if (known.size() > PlayerFactRows.LIMIT) return "You can't examine that right now.";
    var visible =
        PlayerFactRules.visible(
            known, key -> held.contains(WorldThings.kindId(tenant, key).toString()));
    var subjects = new ArrayList<RoomSubject>();
    var lines = new ArrayList<JsonNode>();
    for (var definition : rooms.getOrDefault(move.getPlace().getRoomInstanceId(), List.of())) {
      if (!PlayerFactRules.applies(definition.get("present"), visible)) continue;
      var subject = RoomSubject.newBuilder();
      definition.get("names").forEach(alias -> subject.addNames(alias.asText()));
      subject.setName(
          definition.has("name") ? definition.get("name").asText() : subject.getNames(0));
      subjects.add(subject.build());
      lines.add(PlayerFactRules.firstLine(definition.get("examine"), visible));
    }
    portable.include(ground);
    var kinds = new HashSet<String>();
    for (var item :
        ground.stream().sorted(java.util.Comparator.comparing(ItemFact::getItemId)).toList()) {
      var kind = item.getKind();
      if (!kinds.add(kind.getKindId())) continue;
      subjects.add(
          RoomSubject.newBuilder()
              .setName(kind.getName())
              .addNames(kind.getPlural())
              .addAllNames(kind.getWordsList())
              .build());
      lines.add(PlayerFactRules.firstLine(portable.get(kind.getKindId()), visible));
    }
    var match = InspectionNames.match(move.getAction().getItem(), subjects, playerName);
    if (match.index() < 0) return match.reply();
    var answer = lines.get(match.index());
    if (answer == null)
      return "You see nothing more about " + subjects.get(match.index()).getName() + ".";
    if (!facts.remember(move, PlayerFactRules.remembered(answer)))
      return "You can't remember anything else right now.";
    return answer.get("say").asText();
  }

  void persist(DSLContext dsl) {
    facts.persist(dsl);
  }
}
