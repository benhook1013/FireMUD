package net.firedevops.firemud.entitymanagement.runtimecatalog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Family;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Key;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Player;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import org.jooq.DSLContext;

/**
 * A single-snapshot census of Entity's three physical holder families for one exact canonical
 * player. It is neither a namespace-wide census nor proof of application, quiescence or authorized
 * cleanup. Matching the stored actor binding does not establish the platform tenant mapping or
 * source/target definition disposition; the registered replacement owner must prove those
 * independently. Terminating ground requires a separately supplied registered owner read, not a raw
 * instance string. Legacy inventory and other families require their own owner adapters.
 */
final class EntityPlayerHolderCensus {
  private static final int MAX_ROWS = 512;

  private static final String READ =
      """
      WITH root AS MATERIALIZED (
        SELECT c.id, c.tenant_id
        FROM characters c
        JOIN entity_playable_state_namespace_scopes s
          ON s.tenant_uuid = c.tenant_uuid
          AND s.playable_state_namespace_id = c.playable_state_namespace_id
          AND s.playable_state_scope = c.playable_state_scope
        WHERE c.id = ? AND c.tenant_id = ?
          AND c.tenant_uuid = ? AND c.account_uuid = ? AND c.character_uuid = ?
          AND s.playable_state_namespace_id = ? AND s.playable_state_scope = ?
          AND c.actor_identity_status = 'OWNER_RESOLVED'
          AND c.actor_identity_quarantine_reason IS NULL
      ), direct_items AS MATERIALIZED (
        SELECT i.* FROM item_instances i JOIN root r ON r.id = i.character_id LIMIT 513
      ), containers AS MATERIALIZED (
        SELECT c.* FROM container_instances c
        WHERE c.character_id IN (SELECT id FROM root)
           OR c.item_instance_id IN (SELECT id FROM direct_items)
        LIMIT 513
      ), observed AS (
        SELECT 'ITEM' AS family, i.id, i.tenant_id, i.character_id,
          i.game_instance_id, i.room_instance_id, i.container_instance_id,
          NULL::bigint AS backing_id, i.item_id
        FROM item_instances i
        WHERE i.id IN (SELECT id FROM direct_items)
           OR i.id IN (SELECT item_instance_id FROM containers)
           OR i.container_instance_id IN (SELECT id FROM containers)
        UNION ALL
        SELECT 'STACK', t.id, t.tenant_id, t.character_id,
          t.game_instance_id, t.room_instance_id, t.container_instance_id, NULL, t.item_id
        FROM item_stacks t
        WHERE t.character_id IN (SELECT id FROM root)
           OR t.container_instance_id IN (SELECT id FROM containers)
        UNION ALL
        SELECT 'CONTAINER', c.id, c.tenant_id, c.character_id,
          c.game_instance_id, c.room_instance_id, NULL, c.item_instance_id, c.item_id
        FROM containers c
      ), bounded AS MATERIALIZED (
        SELECT * FROM observed LIMIT 513
      )
      SELECT bounded.*, EXISTS (
        SELECT 1 FROM container_instances nested WHERE nested.item_instance_id = bounded.id
          AND bounded.family = 'ITEM' AND bounded.container_instance_id IS NOT NULL
      ) AS nested_container, (
        SELECT definition.is_container FROM items definition WHERE definition.id = bounded.item_id
          AND definition.tenant_id = bounded.tenant_id
      ) AS container_definition
      FROM bounded
      """;

  record PhysicalRow(
      Key key,
      long tenantRowId,
      Long characterRowId,
      String instanceId,
      String roomId,
      Long parentContainerId,
      Long backingItemId,
      long itemDefinitionRowId,
      boolean containerDefinition,
      boolean nestedContainer) {}

  record Member(Key key, Key parentContainer, Key backingItem, long itemDefinitionRowId) {}

  record Observation(Player player, List<Member> physicalFamiliesOnly) {
    Observation {
      physicalFamiliesOnly = List.copyOf(physicalFamiliesOnly);
    }
  }

  private final DSLContext dsl;

  EntityPlayerHolderCensus(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  Observation read(
      long physicalTenantId,
      long physicalCharacterId,
      UUID tenant,
      UUID account,
      UUID actor,
      UUID namespace,
      PlayableStateScope scope) {
    if (physicalTenantId <= 0
        || physicalCharacterId <= 0
        || !nonNil(tenant)
        || !nonNil(account)
        || !nonNil(actor)
        || !nonNil(namespace)) {
      throw hold();
    }
    var player =
        new Player(namespace, EntityPlayerHolderRootReader.mapScope(scope), physicalCharacterId);
    var records =
        dsl.fetch(
            READ,
            physicalCharacterId,
            physicalTenantId,
            tenant,
            account,
            actor,
            namespace,
            scope.name());
    List<PhysicalRow> rows = new ArrayList<>(records.size());
    for (var row : records) {
      Boolean containerDefinition = row.get("container_definition", Boolean.class);
      if (containerDefinition == null) throw hold();
      rows.add(
          new PhysicalRow(
              new Key(Family.valueOf(row.get("family", String.class)), row.get("id", Long.class)),
              row.get("tenant_id", Long.class),
              row.get("character_id", Long.class),
              row.get("game_instance_id", String.class),
              row.get("room_instance_id", String.class),
              row.get("container_instance_id", Long.class),
              row.get("backing_id", Long.class),
              row.get("item_id", Long.class),
              containerDefinition,
              row.get("nested_container", Boolean.class)));
    }
    return qualify(physicalTenantId, player, rows);
  }

  static Observation qualify(long tenantRowId, Player player, List<PhysicalRow> rows) {
    if (rows.isEmpty() || rows.size() > MAX_ROWS) throw hold();
    var seen = new HashMap<Key, PhysicalRow>();
    for (var row : rows) {
      if (row.tenantRowId() != tenantRowId
          || row.itemDefinitionRowId() <= 0
          || row.instanceId() != null
          || row.roomId() != null
          || row.nestedContainer()
          || seen.putIfAbsent(row.key(), row) != null) throw hold();
      if ((row.characterRowId() == null) == (row.parentContainerId() == null)
          || (row.characterRowId() != null && row.characterRowId() != player.characterId())) {
        throw hold();
      }
    }

    var uniqueBacking = new HashSet<Key>();
    var members = new ArrayList<Member>(rows.size());
    for (var row : rows) {
      Key parent =
          row.parentContainerId() == null
              ? null
              : new Key(Family.CONTAINER, row.parentContainerId());
      Key backing = row.backingItemId() == null ? null : new Key(Family.ITEM, row.backingItemId());
      if (parent != null && !seen.containsKey(parent)) throw hold();
      if (row.key().family() == Family.CONTAINER) {
        var item = backing == null ? null : seen.get(backing);
        if (parent != null
            || !row.containerDefinition()
            || item == null
            || !item.containerDefinition()
            || item.parentContainerId() != null
            || item.itemDefinitionRowId() != row.itemDefinitionRowId()
            || !uniqueBacking.add(backing)) {
          throw hold();
        }
      } else if (backing != null
          || (row.key().family() == Family.STACK && row.containerDefinition())) {
        throw hold();
      }
      members.add(new Member(row.key(), parent, backing, row.itemDefinitionRowId()));
    }
    for (var row : rows) {
      if (row.key().family() == Family.ITEM
          && row.containerDefinition()
          && !uniqueBacking.contains(row.key())) {
        throw hold();
      }
    }
    members.sort(
        java.util.Comparator.comparing((Member member) -> member.key().family())
            .thenComparingLong(member -> member.key().id()));
    return new Observation(player, members);
  }

  private static boolean nonNil(UUID value) {
    return value != null
        && (value.getMostSignificantBits() != 0 || value.getLeastSignificantBits() != 0);
  }

  private static IllegalStateException hold() {
    return new IllegalStateException("Entity selected physical holder census is not qualified");
  }
}
