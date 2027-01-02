package net.firedevops.firemud.entitymanagement.items;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.PlayerFactRules.Remember;
import net.firedevops.firemud.gamesession.v1.PickedMove;
import org.jooq.DSLContext;
import org.jooq.Record;
import tools.jackson.databind.node.JsonNodeFactory;

/** Runs inside the Entity batch transaction after actor and holder locks. */
final class PlayerFactRows {
  static final int LIMIT = 256;

  private record Actor(UUID tenant, UUID namespace, UUID character) {
    static Actor of(PickedMove move) {
      var player = move.getPlayer();
      return new Actor(
          UUID.fromString(player.getTenantId()),
          UUID.fromString(player.getPlayableStateNamespaceId()),
          UUID.fromString(player.getCharacterId()));
    }
  }

  private final Map<Actor, Set<String>> active = new HashMap<>();
  private final Map<Actor, Map<String, Remember>> pending = new HashMap<>();

  PlayerFactRows(DSLContext dsl, Collection<PickedMove> readers) {
    if (readers.isEmpty()) return;
    var selectors = JsonNodeFactory.instance.arrayNode();
    readers.stream()
        .map(Actor::of)
        .distinct()
        .forEach(actor ->
            selectors
                .addObject()
                .put("tenant", actor.tenant().toString())
                .put("namespace", actor.namespace().toString())
                .put("actor", actor.character().toString()));
    for (Record row :
        dsl.fetch(
            """
            SELECT fact.tenant_id, fact.namespace_id, fact.character_id, fact.fact_key
            FROM jsonb_to_recordset(?::jsonb) q(tenant uuid,namespace uuid,actor uuid)
            CROSS JOIN LATERAL (
              SELECT tenant_id,namespace_id,character_id,fact_key FROM entity_player_fact
              WHERE (tenant_id,namespace_id,character_id)=(q.tenant,q.namespace,q.actor)
                AND (expires_at IS NULL OR expires_at>transaction_timestamp())
              ORDER BY fact_key LIMIT 257
            ) fact
            """,
            selectors.toString())) {
      var actor = new Actor(row.get(0, UUID.class), row.get(1, UUID.class), row.get(2, UUID.class));
      active.computeIfAbsent(actor, ignored -> new HashSet<>()).add(row.get(3, String.class));
    }
  }

  Set<String> active(PickedMove actor) {
    return Set.copyOf(active.getOrDefault(Actor.of(actor), Set.of()));
  }

  boolean remember(PickedMove move, List<Remember> facts) {
    if (facts.isEmpty()) return true;
    var actor = Actor.of(move);
    var known = active.computeIfAbsent(actor, ignored -> new HashSet<>());
    long newKeys =
        facts.stream().map(Remember::key).distinct().filter(key -> !known.contains(key)).count();
    if (known.size() + newKeys > LIMIT) return false;
    var writes = pending.computeIfAbsent(actor, ignored -> new LinkedHashMap<>());
    for (var fact : facts) {
      known.add(fact.key());
      writes.put(fact.key(), fact);
    }
    return true;
  }

  void persist(DSLContext dsl) {
    if (pending.isEmpty()) return;
    var rows = JsonNodeFactory.instance.arrayNode();
    pending.forEach((actor, facts) ->
        facts.forEach((key, fact) ->
            rows.addObject()
                .put("tenant", actor.tenant().toString())
                .put("namespace", actor.namespace().toString())
                .put("actor", actor.character().toString())
                .put("key", key)
                .put("seconds", fact.lifetime().toSeconds())));
    int written =
        dsl.execute(
            """
            INSERT INTO entity_player_fact (tenant_id, namespace_id, character_id, fact_key, expires_at)
            SELECT tenant, namespace, actor, key,
                   transaction_timestamp() + NULLIF(seconds,0) * INTERVAL '1 second'
            FROM jsonb_to_recordset(?::jsonb) q(tenant uuid,namespace uuid,actor uuid,key text,seconds bigint)
            ON CONFLICT (tenant_id,namespace_id,character_id,fact_key)
            DO UPDATE SET expires_at=EXCLUDED.expires_at
            """,
            rows.toString());
    if (written != rows.size()) throw new IllegalStateException("Incomplete fact change");
  }
}
