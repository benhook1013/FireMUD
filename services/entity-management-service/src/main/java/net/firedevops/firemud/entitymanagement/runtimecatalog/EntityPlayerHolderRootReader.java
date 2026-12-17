package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static net.firedevops.firemud.entitymanagement.jooq.Tables.CHARACTERS;
import static net.firedevops.firemud.entitymanagement.jooq.Tables.ENTITY_PLAYABLE_STATE_NAMESPACE_SCOPES;

import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.entity.ActorIdentityStatus;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Player;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityHolderClosure.Scope;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import org.jooq.DSLContext;

/**
 * Unregistered, as-of Entity-only read of one canonical player holder's stored namespace binding.
 * The numeric IDs are physical Entity row IDs, not platform tenant or actor authority. The caller
 * still owes the exact active-instance lease, version/remap proof, and complete holder census.
 */
final class EntityPlayerHolderRootReader {
  private final DSLContext dsl;

  EntityPlayerHolderRootReader(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  Player requireCurrentRoot(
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
        || !nonNil(namespaceId)) {
      throw unqualified();
    }
    Scope holderScope = mapScope(scope);
    var configured = ENTITY_PLAYABLE_STATE_NAMESPACE_SCOPES;
    var roots =
        dsl.select(CHARACTERS.ID, configured.PLAYABLE_STATE_NAMESPACE_ID)
            .from(CHARACTERS)
            .join(configured)
            .on(configured.TENANT_UUID.eq(CHARACTERS.TENANT_UUID))
            .and(configured.PLAYABLE_STATE_NAMESPACE_ID.eq(CHARACTERS.PLAYABLE_STATE_NAMESPACE_ID))
            .and(configured.PLAYABLE_STATE_SCOPE.eq(CHARACTERS.PLAYABLE_STATE_SCOPE))
            .where(CHARACTERS.ID.eq(characterRowId))
            .and(CHARACTERS.TENANT_ID.eq(holderTenantRowId))
            .and(CHARACTERS.TENANT_UUID.eq(tenantId))
            .and(CHARACTERS.ACCOUNT_UUID.eq(accountId))
            .and(CHARACTERS.CHARACTER_UUID.eq(characterId))
            .and(configured.PLAYABLE_STATE_NAMESPACE_ID.eq(namespaceId))
            .and(configured.PLAYABLE_STATE_SCOPE.eq(scope.name()))
            .and(CHARACTERS.ACTOR_IDENTITY_STATUS.eq(ActorIdentityStatus.OWNER_RESOLVED.name()))
            .and(CHARACTERS.ACTOR_IDENTITY_QUARANTINE_REASON.isNull())
            .limit(2)
            .fetch();
    if (roots.size() != 1) throw unqualified();
    var root = roots.getFirst();
    return new Player(root.value2(), holderScope, root.value1());
  }

  static Scope mapScope(PlayableStateScope scope) {
    if (scope == PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED) return Scope.SHARED;
    if (scope == PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED) return Scope.ISOLATED;
    throw unqualified();
  }

  private static boolean nonNil(UUID value) {
    return value != null
        && (value.getMostSignificantBits() != 0 || value.getLeastSignificantBits() != 0);
  }

  private static IllegalStateException unqualified() {
    return new IllegalStateException("Entity player holder root is not qualified");
  }
}
