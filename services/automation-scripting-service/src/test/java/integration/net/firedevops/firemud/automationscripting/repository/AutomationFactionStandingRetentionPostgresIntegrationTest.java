package net.firedevops.firemud.automationscripting.repository;

import static net.firedevops.firemud.automationscripting.repository.AutomationRuntimeFamilyCatalogPostgresIntegrationTest.HISTORY;
import static net.firedevops.firemud.automationscripting.repository.AutomationRuntimeFamilyCatalogPostgresIntegrationTest.fixture;
import static net.firedevops.firemud.automationscripting.repository.AutomationRuntimeFamilyCatalogPostgresIntegrationTest.migration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.automationscripting.service.impl.FactionServiceImpl;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = false)
class AutomationFactionStandingRetentionPostgresIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void upgradePreservesLegacyRowsAndEvidenceWhileRefusingFurtherStandingWrites() {
    try (var f = fixture(postgres, "1005", HISTORY)) {
      var sql = f.dsl();
      sql.execute("INSERT INTO factions(id,tenant_id,name) VALUES (41,7001,'Retained')");
      sql.execute(
          "INSERT INTO faction_standing(id,tenant_id,character_id,faction_id,reputation,row_version,playable_state_key)"
              + " VALUES (91,7001,9,41,42,7,'instance:legacy'), (92,7001,9,41,-4,12,'shared-live')");
      List<byte[]> standingBefore = standingRows(sql);

      var previous = f.owner().read(new Request(UUID.randomUUID(), "test"));
      assertThat(previous.catalog().catalogEpoch()).isEqualTo(2);
      String epochsBefore =
          f.catalogRows("automation_runtime_family_catalog_epoch WHERE catalog_epoch<=2");
      String snapshotsBefore = f.catalogRows("automation_runtime_family_catalog_snapshot");
      List<String> historyBefore = f.historyRows(false);

      migration(f.source(), f.schema(), f.history(), null).migrate();

      assertThat(standingRows(sql)).containsExactlyElementsOf(standingBefore);
      assertThat(f.catalogRows("automation_runtime_family_catalog_epoch WHERE catalog_epoch<=2"))
          .isEqualTo(epochsBefore);
      assertThat(f.catalogRows("automation_runtime_family_catalog_snapshot"))
          .isEqualTo(snapshotsBefore);
      assertThat(f.historyRows(false)).startsWith(historyBefore.toArray(String[]::new));
      assertThat(f.owner().read(new Request(UUID.randomUUID(), "test")).catalog().catalogEpoch())
          .isEqualTo(3);

      var read =
          new FactionServiceImpl(new FactionRepository(sql), new FactionStandingRepository(sql));
      assertThat(
              read.getReputation(
                  7001L, 9L, "legacy", PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED, 41L))
          .isEqualTo(42);
      assertThat(
              read.getReputation(
                  7001L, 9L, "legacy", PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED, 41L))
          .isEqualTo(-4);
      assertThat(
              read.getReputation(
                  7001L, 9L, "other", PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED, 41L))
          .isZero();

      for (String command :
          List.of(
              "INSERT INTO faction_standing SELECT 93,7001,9,41,50,0,'instance:new'",
              "UPDATE faction_standing SET reputation=50 WHERE id=91",
              "DELETE FROM faction_standing WHERE id=91",
              "TRUNCATE faction_standing",
              "TRUNCATE factions CASCADE")) {
        assertThatThrownBy(() -> sql.execute(command))
            .isInstanceOfSatisfying(
                DataAccessException.class,
                failure -> {
                  assertThat(failure.sqlState()).isEqualTo("23514");
                  assertThat(failure)
                      .hasMessageContaining("Legacy Automation faction standing is immutable");
                });
      }

      assertThat(sql.execute("INSERT INTO factions(id,tenant_id,name) VALUES (42,7001,'Draft')"))
          .isEqualTo(1);
      assertThat(sql.execute("UPDATE factions SET name='Authored' WHERE id=42")).isEqualTo(1);
      assertThat(sql.fetchSingle("SELECT name FROM factions WHERE id=42").get(0, String.class))
          .isEqualTo("Authored");
      assertThat(sql.execute("DELETE FROM factions WHERE id=42")).isEqualTo(1);
      assertThat(standingRows(sql)).containsExactlyElementsOf(standingBefore);
    }
  }

  private static List<byte[]> standingRows(DSLContext sql) {
    return sql.fetch("SELECT record_send(s) FROM faction_standing s ORDER BY id")
        .getValues(0, byte[].class);
  }
}
