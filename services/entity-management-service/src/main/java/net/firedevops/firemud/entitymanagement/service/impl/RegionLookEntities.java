package net.firedevops.firemud.entitymanagement.service.impl;

import io.grpc.Context;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.command.RegionLookEvidence;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.postgresql.jdbc.PgStatement;

/** One snapshot of the admitted ordinary actor and all possible ground sources. */
public final class RegionLookEntities {
  private final DSLContext dsl;

  public RegionLookEntities(DSLContext dsl) {
    this.dsl =
        Objects.requireNonNull(dsl)
            .configuration()
            .deriveAppending(
                ExecuteListener.onExecuteStart(ctx -> {
                  try {
                    var jdbc = ctx.statement();
                    if (jdbc == null) throw Status.UNAVAILABLE.asRuntimeException();
                    var statement = jdbc.unwrap(PgStatement.class);
                    var deadline = Context.current().getDeadline();
                    statement.setQueryTimeoutMs(
                        RegionLookEvidence.statementTimeoutMillis(deadline));
                  } catch (SQLException failure) {
                    throw Status.UNAVAILABLE.withCause(failure).asRuntimeException();
                  }
                }))
            .dsl();
  }

  public ReadLookEntitiesResponse read(ReadLookEntitiesRequest request) {
    if (!request.getUnknownFields().asMap().isEmpty()) {
      throw Status.INVALID_ARGUMENT.asRuntimeException();
    }
    var read = request.getRead();
    RegionLookEvidence.requireRead(read);
    // No regional Entity mutations exist yet. A nonempty span needs a real applied watermark.
    if (read.getWork().getLastWorkTick() != -1) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    var player = read.getPlayer();
    var instance = player.getGameInstanceId();
    var actor =
        dsl.resultQuery(
                """
                SELECT p.runtime_entity_id, p.projection_generation, p.projection_fence
                FROM entity_preseeded_actor_runtime_projections p
                JOIN entity_preseeded_actor_assignment_operations a
                  ON a.assignment_uuid = p.assignment_uuid AND a.intent_digest = p.intent_digest
                  AND a.published_owner_proof_digest = p.published_owner_proof_digest
                  AND a.character_uuid = p.character_uuid AND a.tenant_uuid = p.tenant_uuid
                  AND a.playable_state_namespace_id = p.playable_state_namespace_id
                  AND a.game_instance_id = p.game_instance_id
                JOIN characters c ON c.character_uuid = p.character_uuid
                  AND c.tenant_uuid = a.tenant_uuid AND c.account_uuid = a.account_uuid
                  AND c.account_id = a.source_account_row_id AND c.name = a.display_name
                  AND c.playable_state_namespace_id = p.playable_state_namespace_id
                  AND c.playable_state_scope = a.playable_state_scope
                WHERE p.tenant_uuid = ? AND p.playable_state_namespace_id = ?
                  AND p.game_instance_id = ? AND p.character_uuid = ?
                  AND a.account_uuid = ? AND a.realm_uuid = ? AND a.playable_state_scope = ?
                  AND p.projection_state = 'CURRENT' AND a.status = 'ASSIGNED'
                  AND a.completed_at IS NOT NULL AND a.actor_kind = 'PLAYER'
                  AND a.publication_evidence_format = 'CANONICAL_UUID'
                  AND a.original_grant_digest IS NOT NULL
                  AND c.actor_identity_status = 'OWNER_RESOLVED'
                  AND c.actor_identity_quarantine_reason IS NULL
                  AND NOT EXISTS (SELECT 1 FROM room_ground_inventory WHERE game_instance_id = ?
                    UNION ALL SELECT 1 FROM container_instances WHERE game_instance_id = ?
                    UNION ALL SELECT 1 FROM item_instances WHERE game_instance_id = ?
                    UNION ALL SELECT 1 FROM item_stacks WHERE game_instance_id = ?)
                """,
                UUID.fromString(player.getTenantId()),
                UUID.fromString(player.getPlayableStateNamespaceId()),
                instance,
                UUID.fromString(player.getCharacterId()),
                UUID.fromString(player.getAccountId()),
                UUID.fromString(player.getRealmId()),
                "PLAYABLE_STATE_SCOPE_" + player.getPlayableStateScope(),
                instance,
                instance,
                instance,
                instance)
            .fetchOptional()
            .orElseThrow(Status.FAILED_PRECONDITION::asRuntimeException);
    String version =
        "entity:"
            + actor.get("runtime_entity_id", Long.class)
            + ":"
            + actor.get("projection_generation", Long.class)
            + ":"
            + actor.get("projection_fence", Long.class);
    return ReadLookEntitiesResponse.newBuilder()
        .setProof(RegionLookEvidence.proof(read, -1, version))
        .build();
  }
}
