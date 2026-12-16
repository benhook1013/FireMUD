package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class EntityPlayerHolderRootReaderPostgresIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void readsExactCanonicalHolderFromMigratedV1003EntityTables() {
    String schema = "entity_holder_" + UUID.randomUUID().toString().replace("-", "");
    String url = postgres.getJdbcUrl();
    var source =
        new DriverManagerDataSource(
            url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
            postgres.getUsername(),
            postgres.getPassword());
    var migrations =
        Flyway.configure()
            .dataSource(source)
            .locations(
                "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath(),
                "classpath:db/migration/saga")
            .schemas(schema)
            .defaultSchema(schema)
            .placeholders(Map.of("serviceSchema", schema))
            .target("1003");
    migrations
        .getConfigurationExtension(PostgreSQLConfigurationExtension.class)
        .setTransactionalLock(false);
    var flyway = migrations.load();
    flyway.migrate();
    assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1003");

    var dsl = DSL.using(source, SQLDialect.POSTGRES);
    var tenant = UUID.randomUUID();
    var account = UUID.randomUUID();
    var actor = UUID.randomUUID();
    var namespace = UUID.randomUUID();
    var scope = PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
    dsl.execute(
        """
        INSERT INTO entity_playable_state_namespace_scopes
          (tenant_uuid, playable_state_namespace_id, playable_state_scope)
        VALUES (?, ?, ?)
        """,
        tenant,
        namespace,
        scope.name());
    long holderRowId =
        dsl.fetchSingle(
                """
                INSERT INTO characters
                  (account_id, name, tenant_id, playable_state_key, character_uuid, account_uuid,
                   tenant_uuid, playable_state_namespace_id, playable_state_scope,
                   actor_identity_status, actor_identity_quarantine_reason)
                VALUES (51, 'Fixture Player', 73, ?, ?, ?, ?, ?, ?, 'OWNER_RESOLVED', NULL)
                RETURNING id
                """,
                namespace.toString(),
                actor,
                account,
                tenant,
                namespace,
                scope.name())
            .get(0, Long.class);

    long templateId =
        dsl.fetchSingle("INSERT INTO items (tenant_id, name) VALUES (73, 'Fixture Tool') RETURNING id")
            .get(0, Long.class);
    long itemId =
        dsl.fetchSingle(
                """
                INSERT INTO item_instances
                  (tenant_id, character_id, item_id, visible_ref_token, visible_ref_sequence, visible_ref)
                VALUES (73, ?, ?, 'fixture-tool', 1, 'fixture-tool-1')
                RETURNING id
                """,
                holderRowId,
                templateId)
            .get(0, Long.class);
    var census =
        new EntityPlayerHolderCensus(dsl)
            .read(73, holderRowId, tenant, account, actor, namespace, scope);
    assertThat(census.physicalFamiliesOnly())
        .containsExactly(
            new EntityPlayerHolderCensus.Member(
                new EntityHolderClosure.Key(EntityHolderClosure.Family.ITEM, itemId),
                null,
                null,
                templateId));
    var reader = new EntityPlayerHolderRootReader(dsl);
    assertThat(reader.requireCurrentRoot(73, holderRowId, tenant, account, actor, namespace, scope))
        .isEqualTo(new EntityHolderClosure.Player(namespace, EntityHolderClosure.Scope.SHARED, holderRowId));
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                reader.requireCurrentRoot(
                    73,
                    holderRowId,
                    tenant,
                    account,
                    actor,
                    namespace,
                    PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED))
        .withMessage("Entity player holder root is not qualified");
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                reader.requireCurrentRoot(
                    73, holderRowId, tenant, account, actor, UUID.randomUUID(), scope))
        .withMessage("Entity player holder root is not qualified");
  }
}
