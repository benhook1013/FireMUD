package net.firedevops.firemud.automationscripting.repository;

import static net.firedevops.firemud.automationscripting.jooq.tables.FactionStanding.FACTION_STANDING;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Optional;
import net.firedevops.firemud.automationscripting.entity.Faction;
import net.firedevops.firemud.automationscripting.entity.FactionStanding;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

@Repository
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Injected DSLContext is an internal Spring collaborator.")
public class FactionStandingRepository {
  private final DSLContext dsl;

  public FactionStandingRepository(DSLContext dsl) {
    this.dsl = dsl;
  }

  public Optional<FactionStanding> findByTenantIdAndCharacterIdAndPlayableStateKeyAndFaction_Id(
      Long tenantId, Long characterId, String playableStateKey, Long factionId) {
    return dsl.selectFrom(FACTION_STANDING)
        .where(
            FACTION_STANDING
                .TENANT_ID
                .eq(tenantId)
                .and(FACTION_STANDING.CHARACTER_ID.eq(characterId))
                .and(FACTION_STANDING.PLAYABLE_STATE_KEY.eq(playableStateKey))
                .and(FACTION_STANDING.FACTION_ID.eq(factionId)))
        .fetchOptional(this::toEntity);
  }

  private FactionStanding toEntity(Record record) {
    FactionStanding entity = new FactionStanding();
    entity.setId(record.get(FACTION_STANDING.ID));
    entity.setTenantId(record.get(FACTION_STANDING.TENANT_ID));
    entity.setCharacterId(record.get(FACTION_STANDING.CHARACTER_ID));
    entity.setPlayableStateKey(record.get(FACTION_STANDING.PLAYABLE_STATE_KEY));
    Long factionId = record.get(FACTION_STANDING.FACTION_ID);
    if (factionId != null) {
      Faction faction = new Faction();
      faction.setId(factionId);
      entity.setFaction(faction);
    }
    Integer reputation = record.get(FACTION_STANDING.REPUTATION);
    entity.setReputation(reputation == null ? 0 : reputation);
    Integer rowVersion = record.get(FACTION_STANDING.ROW_VERSION);
    entity.setVersion(rowVersion == null ? 0 : rowVersion);
    return entity;
  }
}
