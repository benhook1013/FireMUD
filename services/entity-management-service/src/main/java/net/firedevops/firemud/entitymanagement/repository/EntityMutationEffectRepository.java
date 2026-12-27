package net.firedevops.firemud.entitymanagement.repository;

import static net.firedevops.firemud.common.persistence.jooq.JooqPersistenceSupport.toInstant;
import static net.firedevops.firemud.common.persistence.jooq.JooqPersistenceSupport.toOffsetDateTime;
import static net.firedevops.firemud.entitymanagement.jooq.Tables.ENTITY_MUTATION_EFFECTS;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Optional;
import net.firedevops.firemud.entitymanagement.entity.EntityMutationEffect;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

@Repository
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Injected DSLContext is an internal Spring collaborator.")
public class EntityMutationEffectRepository {
  private final DSLContext dsl;

  public EntityMutationEffectRepository(DSLContext dsl) {
    this.dsl = dsl;
  }

  public Optional<EntityMutationEffect> findByTenantIdAndEffectId(Long tenantId, String effectId) {
    return Optional.ofNullable(
        dsl.selectFrom(ENTITY_MUTATION_EFFECTS)
            .where(
                ENTITY_MUTATION_EFFECTS
                    .TENANT_ID
                    .eq(tenantId)
                    .and(ENTITY_MUTATION_EFFECTS.EFFECT_ID.eq(effectId)))
            .limit(1)
            .fetchOne(this::toEntity));
  }

  public Optional<EntityMutationEffect> tryClaim(
      Long tenantId, String effectId, String operationName, String requestDigest) {
    return dsl.insertInto(ENTITY_MUTATION_EFFECTS)
        .set(ENTITY_MUTATION_EFFECTS.TENANT_ID, tenantId)
        .set(ENTITY_MUTATION_EFFECTS.EFFECT_ID, effectId)
        .set(ENTITY_MUTATION_EFFECTS.OPERATION_NAME, operationName)
        .set(ENTITY_MUTATION_EFFECTS.REQUEST_DIGEST, requestDigest)
        .set(ENTITY_MUTATION_EFFECTS.STATUS, "IN_PROGRESS")
        .onConflict(ENTITY_MUTATION_EFFECTS.TENANT_ID, ENTITY_MUTATION_EFFECTS.EFFECT_ID)
        .doNothing()
        .returning()
        .fetchOptional(this::toEntity);
  }

  public void complete(EntityMutationEffect effect) {
    int updated =
        dsl.update(ENTITY_MUTATION_EFFECTS)
            .set(ENTITY_MUTATION_EFFECTS.RESPONSE_TYPE, effect.getResponseType())
            .set(ENTITY_MUTATION_EFFECTS.RESPONSE_PAYLOAD, effect.getResponsePayload())
            .set(ENTITY_MUTATION_EFFECTS.STATUS, effect.getStatus())
            .set(ENTITY_MUTATION_EFFECTS.COMPLETED_AT, toOffsetDateTime(effect.getCompletedAt()))
            .where(ENTITY_MUTATION_EFFECTS.ID.eq(effect.getId()))
            .and(ENTITY_MUTATION_EFFECTS.STATUS.eq("IN_PROGRESS"))
            .execute();
    if (updated != 1) {
      throw new IllegalStateException("Mutation effect claim was lost");
    }
  }

  private EntityMutationEffect toEntity(Record record) {
    if (record == null) {
      return null;
    }
    EntityMutationEffect effect = new EntityMutationEffect();
    effect.setId(record.get(ENTITY_MUTATION_EFFECTS.ID));
    effect.setTenantId(record.get(ENTITY_MUTATION_EFFECTS.TENANT_ID));
    effect.setEffectId(record.get(ENTITY_MUTATION_EFFECTS.EFFECT_ID));
    effect.setOperationName(record.get(ENTITY_MUTATION_EFFECTS.OPERATION_NAME));
    effect.setRequestDigest(record.get(ENTITY_MUTATION_EFFECTS.REQUEST_DIGEST));
    effect.setResponseType(record.get(ENTITY_MUTATION_EFFECTS.RESPONSE_TYPE));
    effect.setResponsePayload(record.get(ENTITY_MUTATION_EFFECTS.RESPONSE_PAYLOAD));
    effect.setStatus(record.get(ENTITY_MUTATION_EFFECTS.STATUS));
    effect.setCreatedAt(toInstant(record.get(ENTITY_MUTATION_EFFECTS.CREATED_AT)));
    effect.setCompletedAt(toInstant(record.get(ENTITY_MUTATION_EFFECTS.COMPLETED_AT)));
    return effect;
  }
}
