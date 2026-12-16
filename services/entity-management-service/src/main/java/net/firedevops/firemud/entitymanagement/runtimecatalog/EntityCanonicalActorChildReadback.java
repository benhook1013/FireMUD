package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static net.firedevops.firemud.entitymanagement.jooq.Tables.ACTOR_ACTIVE_CONDITIONS;
import static net.firedevops.firemud.entitymanagement.jooq.Tables.ACTOR_RESOURCE_STATES;
import static net.firedevops.firemud.entitymanagement.jooq.Tables.CHARACTERS;
import static net.firedevops.firemud.entitymanagement.jooq.Tables.ENTITY_PLAYABLE_STATE_NAMESPACE_SCOPES;
import static net.firedevops.firemud.entitymanagement.jooq.Tables.ENTITY_TENANT_IDENTITIES;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.entity.ActorIdentityStatus;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/** Positive-only, as-of observation of retained legacy child links, not an applicability proof. */
final class EntityCanonicalActorChildReadback {
  sealed interface Result permits Attached, Hold {}

  enum Hold implements Result {
    UNPROVEN
  }

  record Attached(boolean resource, boolean condition) implements Result {
    Attached {
      if (!resource && !condition) throw new IllegalArgumentException("No observed child link");
    }
  }

  private final DSLContext dsl;

  EntityCanonicalActorChildReadback(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  Result read(
      long holderTenantRowId,
      long characterRowId,
      UUID tenantId,
      UUID accountId,
      UUID characterId,
      UUID namespaceId,
      PlayableStateScope scope) {
    if (holderTenantRowId <= 0
        || characterRowId <= 0
        || !nonNil(tenantId)
        || !nonNil(accountId)
        || !nonNil(characterId)
        || !nonNil(namespaceId)
        || (scope != PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED
            && scope != PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)) {
      return Hold.UNPROVEN;
    }

    var namespace = ENTITY_PLAYABLE_STATE_NAMESPACE_SCOPES;
    var tenant = ENTITY_TENANT_IDENTITIES;
    // The physical character FK defines an attachment. Do not discard a linked retained row
    // merely because its legacy tenant/key fields do not establish the canonical namespace.
    var resource =
        DSL.exists(
                DSL.selectOne()
                    .from(ACTOR_RESOURCE_STATES)
                    .where(ACTOR_RESOURCE_STATES.CHARACTER_ID.eq(CHARACTERS.ID)))
            .as("has_resource");
    var condition =
        DSL.exists(
                DSL.selectOne()
                    .from(ACTOR_ACTIVE_CONDITIONS)
                    .where(ACTOR_ACTIVE_CONDITIONS.CHARACTER_ID.eq(CHARACTERS.ID)))
            .as("has_condition");
    var rows =
        dsl.select(resource, condition)
            .from(CHARACTERS)
            .join(tenant)
            .on(tenant.ENTITY_TENANT_ROW_ID.eq(CHARACTERS.TENANT_ID))
            .and(tenant.CANONICAL_TENANT_UUID.eq(CHARACTERS.TENANT_UUID))
            .join(namespace)
            .on(namespace.TENANT_UUID.eq(CHARACTERS.TENANT_UUID))
            .and(namespace.PLAYABLE_STATE_NAMESPACE_ID.eq(CHARACTERS.PLAYABLE_STATE_NAMESPACE_ID))
            .and(namespace.PLAYABLE_STATE_SCOPE.eq(CHARACTERS.PLAYABLE_STATE_SCOPE))
            .where(CHARACTERS.ID.eq(characterRowId))
            .and(CHARACTERS.TENANT_ID.eq(holderTenantRowId))
            .and(CHARACTERS.TENANT_UUID.eq(tenantId))
            .and(CHARACTERS.ACCOUNT_UUID.eq(accountId))
            .and(CHARACTERS.CHARACTER_UUID.eq(characterId))
            .and(namespace.PLAYABLE_STATE_NAMESPACE_ID.eq(namespaceId))
            .and(namespace.PLAYABLE_STATE_SCOPE.eq(scope.name()))
            .and(CHARACTERS.ACTOR_IDENTITY_STATUS.eq(ActorIdentityStatus.OWNER_RESOLVED.name()))
            .and(CHARACTERS.ACTOR_IDENTITY_QUARANTINE_REASON.isNull())
            .limit(2)
            .fetch();
    if (rows.size() != 1) return Hold.UNPROVEN;
    var observation = rows.getFirst();
    var hasResource = observation.value1();
    var hasCondition = observation.value2();
    if (hasResource == null || hasCondition == null || (!hasResource && !hasCondition)) {
      return Hold.UNPROVEN;
    }
    return new Attached(hasResource, hasCondition);
  }

  private static boolean nonNil(UUID value) {
    return value != null
        && (value.getMostSignificantBits() != 0 || value.getLeastSignificantBits() != 0);
  }
}
