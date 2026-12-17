package net.firedevops.firemud.entitymanagement.runtimecatalog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Validates Entity-local holder topology against already owner-resolved inputs. This component
 * neither enumerates storage nor authorizes cleanup: certification of census completeness, source
 * custody, and application of an S2 remap belongs to the caller's separate owner transaction.
 */
final class EntityHolderClosure {
  private EntityHolderClosure() {}

  enum Family {
    ITEM,
    STACK,
    CONTAINER
  }

  enum Applicability {
    S1_SURVIVOR,
    S2_SURVIVOR,
    S3_SOURCE_INSTANCE
  }

  enum Scope {
    SHARED,
    ISOLATED
  }

  enum TemplateDisposition {
    UNCHANGED,
    OWNER_APPLIED_REMAP,
    UNRESOLVED
  }

  record Key(Family family, long id) {
    Key {
      Objects.requireNonNull(family);
      if (id <= 0) throw unqualified();
    }
  }

  sealed interface Holder permits Player, Ground, Inside {}

  /** The namespace ID and scope must come from the owner; neither is inferred from a character. */
  record Player(UUID namespaceId, Scope scope, long characterId) implements Holder {
    Player {
      Objects.requireNonNull(namespaceId);
      Objects.requireNonNull(scope);
      if (characterId <= 0) throw unqualified();
    }
  }

  record Ground(String instanceId, String roomId) implements Holder {
    Ground {
      requireText(instanceId);
      requireText(roomId);
    }
  }

  record Inside(Key container) implements Holder {
    Inside {
      if (Objects.requireNonNull(container).family() != Family.CONTAINER) throw unqualified();
    }
  }

  record Source(UUID tenantId, UUID namespaceId, Scope scope, String instanceId) {
    Source {
      Objects.requireNonNull(tenantId);
      Objects.requireNonNull(namespaceId);
      Objects.requireNonNull(scope);
      requireText(instanceId);
    }
  }

  record Row(
      Key key,
      UUID tenantId,
      Holder holder,
      Key backingItem,
      TemplateDisposition templateDisposition) {
    Row {
      Objects.requireNonNull(key);
      Objects.requireNonNull(tenantId);
      Objects.requireNonNull(holder);
      Objects.requireNonNull(templateDisposition);
      if (key.family() == Family.CONTAINER) {
        if (backingItem == null
            || backingItem.family() != Family.ITEM
            || holder instanceof Inside) {
          throw unqualified();
        }
      } else if (backingItem != null) {
        throw unqualified();
      }
    }
  }

  record Member(Key key, Holder root, Applicability applicability) {}

  static List<Member> classify(Source source, List<Row> ownerRows) {
    Objects.requireNonNull(source);
    if (ownerRows.isEmpty()) throw unqualified(); // Absence requires separate owner evidence.
    var rowsByKey = new HashMap<Key, Row>();
    Set<Key> backingItems = new HashSet<>();
    for (Row row : ownerRows) {
      if (!source.tenantId().equals(row.tenantId())
          || rowsByKey.putIfAbsent(row.key(), row) != null) {
        throw unqualified();
      }
      if (row.backingItem() != null && !backingItems.add(row.backingItem())) throw unqualified();
    }

    List<Member> members = new ArrayList<>(ownerRows.size());
    for (Row row : ownerRows) {
      Holder root = root(row, rowsByKey);
      Applicability applicability;
      if (root instanceof Ground ground && source.instanceId().equals(ground.instanceId())) {
        applicability = Applicability.S3_SOURCE_INSTANCE;
      } else if (root instanceof Player player
          && source.namespaceId().equals(player.namespaceId())
          && source.scope().equals(player.scope())) {
        TemplateDisposition disposition = row.templateDisposition();
        if (row.backingItem() != null) {
          // The container and its backing item share the same item definition.
          // Different receipts do not prove either side can survive the replacement.
          if (disposition != required(rowsByKey, row.backingItem()).templateDisposition()) {
            throw unqualified();
          }
        } else if (row.holder() instanceof Inside inside) {
          Row container = required(rowsByKey, inside.container());
          disposition = combine(disposition, container.templateDisposition());
          disposition =
              combine(
                  disposition, required(rowsByKey, container.backingItem()).templateDisposition());
        }
        applicability =
            switch (disposition) {
              case UNCHANGED -> Applicability.S1_SURVIVOR;
              case OWNER_APPLIED_REMAP -> Applicability.S2_SURVIVOR;
              case UNRESOLVED -> throw unqualified();
            };
      } else {
        throw unqualified();
      }
      members.add(new Member(row.key(), root, applicability));
    }
    return List.copyOf(members);
  }

  private static Holder root(Row row, Map<Key, Row> rows) {
    Row container =
        row.holder() instanceof Inside inside ? required(rows, inside.container()) : row;
    if (container.key().family() == Family.CONTAINER
        && !container.holder().equals(required(rows, container.backingItem()).holder())) {
      throw unqualified();
    }
    return container.holder();
  }

  private static Row required(Map<Key, Row> rows, Key key) {
    Row row = key == null ? null : rows.get(key);
    if (row == null) throw unqualified();
    return row;
  }

  private static TemplateDisposition combine(TemplateDisposition left, TemplateDisposition right) {
    if (left == TemplateDisposition.UNRESOLVED || right == TemplateDisposition.UNRESOLVED) {
      return TemplateDisposition.UNRESOLVED;
    }
    if (left == TemplateDisposition.OWNER_APPLIED_REMAP
        || right == TemplateDisposition.OWNER_APPLIED_REMAP) {
      return TemplateDisposition.OWNER_APPLIED_REMAP;
    }
    return TemplateDisposition.UNCHANGED;
  }

  private static void requireText(String value) {
    if (value == null || value.isBlank()) throw unqualified();
  }

  private static IllegalArgumentException unqualified() {
    return new IllegalArgumentException("Entity holder closure is not qualified");
  }
}
