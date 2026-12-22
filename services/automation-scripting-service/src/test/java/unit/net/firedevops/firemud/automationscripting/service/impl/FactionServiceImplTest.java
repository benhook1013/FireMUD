package net.firedevops.firemud.automationscripting.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

import java.util.Optional;
import net.firedevops.firemud.automationscripting.entity.Faction;
import net.firedevops.firemud.automationscripting.entity.FactionStanding;
import net.firedevops.firemud.automationscripting.repository.FactionRepository;
import net.firedevops.firemud.automationscripting.repository.FactionStandingRepository;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class FactionServiceImplTest {
  @Test
  void getReputationRejectsExistingStandingForFactionFromAnotherTenant() {
    FactionRepository factionRepository = Mockito.mock(FactionRepository.class);
    FactionStandingRepository standingRepository = Mockito.mock(FactionStandingRepository.class);
    FactionServiceImpl service = new FactionServiceImpl(factionRepository, standingRepository);
    FactionStanding existingStanding = new FactionStanding();
    Faction foreignFaction = new Faction();
    foreignFaction.setId(1L);
    existingStanding.setFaction(foreignFaction);
    existingStanding.setReputation(10);
    when(factionRepository.findByTenantIdAndId(2L, 1L)).thenReturn(Optional.empty());
    when(standingRepository.findByTenantIdAndCharacterIdAndPlayableStateKeyAndFaction_Id(
            2L, 2L, "shared-live", 1L))
        .thenReturn(Optional.of(existingStanding));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            service.getReputation(
                2L, 2L, "live", PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED, 1L));
  }

  @Test
  void getReputationReturnsTheOwnedFactionStanding() {
    FactionRepository factionRepository = Mockito.mock(FactionRepository.class);
    FactionStandingRepository standingRepository = Mockito.mock(FactionStandingRepository.class);
    FactionServiceImpl service = new FactionServiceImpl(factionRepository, standingRepository);
    Faction faction = new Faction();
    faction.setId(1L);
    FactionStanding standing = new FactionStanding();
    standing.setFaction(faction);
    standing.setReputation(12);
    when(factionRepository.findByTenantIdAndId(1L, 1L)).thenReturn(Optional.of(faction));
    when(standingRepository.findByTenantIdAndCharacterIdAndPlayableStateKeyAndFaction_Id(
            1L, 2L, "instance:GI-1", 1L))
        .thenReturn(Optional.of(standing));

    assertEquals(
        12,
        service.getReputation(
            1L, 2L, "GI-1", PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED, 1L));
  }
}
