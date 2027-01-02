package unit.net.firedevops.firemud.entitymanagement.runtimecatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.entitymanagement.runtimecatalog.FixedDemoEntitySqlCoverage;
import net.firedevops.firemud.entitymanagement.runtimecatalog.FixedDemoEntitySqlCoverage.Installation;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;

class FixedDemoEntitySqlCoverageTest {
  @Test
  void exactInstallationIncludesBothRetainedProjectionsAndUnresolvedPhysicalRelations() {
    Map<String, Long> ids = roster();
    var installation = installation(ids);
    assertThat(installation.relationIds())
        .containsKeys(
            "entity_preseeded_actor_runtime_projections",
            "entity_player_created_runtime_projections",
            "npcs",
            "item_visible_ref_counters",
            "entity_item",
            "entity_room_population",
            "entity_player_fact",
            "entity_region_health_state");
    ids.remove("entity_item");
    assertThatIllegalArgumentException().isThrownBy(() -> installation(ids));
    assertThat(installation.relationIds()).containsKey("entity_item");
    ids.put("entity_item", ids.get("npcs"));
    assertThatIllegalArgumentException().isThrownBy(() -> installation(ids));
  }

  @Test
  void requestForAnotherNamespaceDoesNotStartTheOwnerTransaction() {
    var owner = mock(DSLContext.class);
    var coverage = new FixedDemoEntitySqlCoverage(owner, installation(roster()));
    assertThatIllegalStateException()
        .isThrownBy(() -> coverage.observe(new Request(UUID.randomUUID(), "other")))
        .withMessageContaining("namespace differs");
    verifyNoInteractions(owner);
  }

  private static Installation installation(Map<String, Long> relations) {
    return new Installation("dev", "entity_fixture", 1, "entity", 2, 3, "observer", 4, relations);
  }

  private static Map<String, Long> roster() {
    var names =
        List.of(
            "characters",
            "character_friend",
            "inventory",
            "character_equipment",
            "actor_resource_states",
            "actor_active_conditions",
            "container_instances",
            "item_instances",
            "item_stacks",
            "room_ground_inventory",
            "entity_item",
            "entity_room_population",
            "entity_region_health_state",
            "entity_player_fact",
            "npcs",
            "item_visible_ref_counters",
            "entity_preseeded_actor_runtime_projections",
            "entity_player_created_runtime_projections");
    Map<String, Long> result = new LinkedHashMap<>();
    for (String name : names) result.put(name, result.size() + 100L);
    return result;
  }
}
