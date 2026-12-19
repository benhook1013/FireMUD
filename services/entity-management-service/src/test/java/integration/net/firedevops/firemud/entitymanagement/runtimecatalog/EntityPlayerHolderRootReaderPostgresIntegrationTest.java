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
import org.jooq.DSLContext;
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

  private static DSLContext migratedEntity(String target) {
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
            .target(target);
    migrations
        .getConfigurationExtension(PostgreSQLConfigurationExtension.class)
        .setTransactionalLock(false);
    var flyway = migrations.load();
    flyway.migrate();
    assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo(target);
    return DSL.using(source, SQLDialect.POSTGRES);
  }

  @Test
  void readsExactCanonicalHolderFromMigratedV1003EntityTables() {
    var dsl = migratedEntity("1003");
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
    long holderRowId = insertActor(dsl, 73, tenant, namespace, scope, 51, account, actor);

    long containerTemplateId =
        dsl.fetchSingle(
                """
                INSERT INTO items (tenant_id, name, is_container)
                VALUES (73, 'Fixture Container', true)
                RETURNING id
                """)
            .get(0, Long.class);
    long stackTemplateId =
        dsl.fetchSingle(
                """
                INSERT INTO items (tenant_id, name, is_stackable)
                VALUES (73, 'Fixture Contents', true)
                RETURNING id
                """)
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
                containerTemplateId)
            .get(0, Long.class);
    long containerId =
        dsl.fetchSingle(
                """
                INSERT INTO container_instances (tenant_id, character_id, item_id, item_instance_id)
                VALUES (73, ?, ?, ?)
                RETURNING id
                """,
                holderRowId,
                containerTemplateId,
                itemId)
            .get(0, Long.class);
    long stackId =
        dsl.fetchSingle(
                """
                INSERT INTO item_stacks
                  (tenant_id, container_instance_id, item_id, compatibility_fingerprint, quantity)
                VALUES (73, ?, ?, 'fixture-compatible', 2)
                RETURNING id
                """,
                containerId,
                stackTemplateId)
            .get(0, Long.class);
    var item = new EntityHolderClosure.Key(EntityHolderClosure.Family.ITEM, itemId);
    var container = new EntityHolderClosure.Key(EntityHolderClosure.Family.CONTAINER, containerId);
    var stack = new EntityHolderClosure.Key(EntityHolderClosure.Family.STACK, stackId);
    var census =
        new EntityPlayerHolderCensus(dsl)
            .read(73, holderRowId, tenant, account, actor, namespace, scope);
    assertThat(census.physicalFamiliesOnly())
        .containsExactlyInAnyOrder(
            new EntityPlayerHolderCensus.Member(item, null, null, containerTemplateId),
            new EntityPlayerHolderCensus.Member(container, null, item, containerTemplateId),
            new EntityPlayerHolderCensus.Member(stack, container, null, stackTemplateId));
    var reader = new EntityPlayerHolderRootReader(dsl);
    assertThat(reader.requireCurrentRoot(73, holderRowId, tenant, account, actor, namespace, scope))
        .isEqualTo(
            new EntityHolderClosure.Player(
                namespace, EntityHolderClosure.Scope.SHARED, holderRowId));
    assertThatIllegalStateException()
        .isThrownBy(() ->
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
        .isThrownBy(() ->
            reader.requireCurrentRoot(
                73, holderRowId, tenant, account, actor, UUID.randomUUID(), scope))
        .withMessage("Entity player holder root is not qualified");
  }

  @Test
  void observesRetainedChildrenOnlyOnTheirExactActorWithinOneTenant() {
    var dsl = migratedEntity("1006");
    var tenant = UUID.randomUUID();
    var namespace = UUID.randomUUID();
    var account = UUID.randomUUID();
    var actor = UUID.randomUUID();
    var scope = PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
    long tenantRow =
        dsl.fetchSingle(
                """
                INSERT INTO entity_tenant_identities (canonical_tenant_uuid)
                VALUES (?)
                RETURNING entity_tenant_row_id
                """,
                tenant)
            .get(0, Long.class);
    dsl.execute(
        """
        INSERT INTO entity_playable_state_namespace_scopes
          (tenant_uuid, playable_state_namespace_id, playable_state_scope)
        VALUES (?, ?, ?)
        """,
        tenant,
        namespace,
        scope.name());
    long selected = insertActor(dsl, tenantRow, tenant, namespace, scope, 51L, account, actor);
    long other =
        insertActor(
            dsl, tenantRow, tenant, namespace, scope, 52L, UUID.randomUUID(), UUID.randomUUID());
    attachResource(dsl, tenantRow, other, namespace.toString());
    attachCondition(dsl, tenantRow, other, namespace.toString());
    var readback = new EntityCanonicalActorChildReadback(dsl);

    assertThat(readback.read(tenantRow, selected, tenant, account, actor, namespace, scope))
        .isEqualTo(EntityCanonicalActorChildReadback.Hold.UNPROVEN);
    attachResource(dsl, tenantRow, selected, "shared-live");
    assertThat(readback.read(tenantRow, selected, tenant, account, actor, namespace, scope))
        .isEqualTo(new EntityCanonicalActorChildReadback.Attached(true, false));
    attachCondition(dsl, tenantRow, selected, "shared-live");
    assertThat(readback.read(tenantRow, selected, tenant, account, actor, namespace, scope))
        .isEqualTo(new EntityCanonicalActorChildReadback.Attached(true, true));

    assertThat(
            readback.read(tenantRow, selected, tenant, UUID.randomUUID(), actor, namespace, scope))
        .as("different account")
        .isEqualTo(EntityCanonicalActorChildReadback.Hold.UNPROVEN);
    assertThat(
            readback.read(tenantRow, selected, UUID.randomUUID(), account, actor, namespace, scope))
        .as("different tenant")
        .isEqualTo(EntityCanonicalActorChildReadback.Hold.UNPROVEN);
    assertThat(readback.read(tenantRow, selected, tenant, account, actor, UUID.randomUUID(), scope))
        .as("different namespace")
        .isEqualTo(EntityCanonicalActorChildReadback.Hold.UNPROVEN);
    assertThat(
            readback.read(
                tenantRow,
                selected,
                tenant,
                account,
                actor,
                namespace,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED))
        .as("different scope")
        .isEqualTo(EntityCanonicalActorChildReadback.Hold.UNPROVEN);

    assertThat(
            dsl.execute(
                """
                UPDATE characters
                SET actor_identity_status = 'QUARANTINED', actor_identity_quarantine_reason = 'REVOKED'
                WHERE id = ?
                """,
                selected))
        .isEqualTo(1);
    assertThat(readback.read(tenantRow, selected, tenant, account, actor, namespace, scope))
        .as("quarantined player with retained children")
        .isEqualTo(EntityCanonicalActorChildReadback.Hold.UNPROVEN);
  }

  private static long insertActor(
      DSLContext dsl,
      long tenantRow,
      UUID tenant,
      UUID namespace,
      PlayableStateScope scope,
      long accountRow,
      UUID account,
      UUID actor) {
    return dsl.fetchSingle(
            """
            INSERT INTO characters
              (account_id, name, tenant_id, playable_state_key, character_uuid, account_uuid,
               tenant_uuid, playable_state_namespace_id, playable_state_scope,
               actor_identity_status, actor_identity_quarantine_reason)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'OWNER_RESOLVED', NULL)
            RETURNING id
            """,
            accountRow,
            "Fixture Actor " + accountRow,
            tenantRow,
            namespace.toString(),
            actor,
            account,
            tenant,
            namespace,
            scope.name())
        .get(0, Long.class);
  }

  private static void attachResource(DSLContext dsl, long tenant, long actor, String legacyKey) {
    dsl.execute(
        """
        INSERT INTO actor_resource_states
          (tenant_id, character_id, stat_key, current_value, playable_state_key)
        VALUES (?, ?, 'fixture-stat', 1, ?)
        """,
        tenant,
        actor,
        legacyKey);
  }

  private static void attachCondition(DSLContext dsl, long tenant, long actor, String legacyKey) {
    dsl.execute(
        """
        INSERT INTO actor_active_conditions
          (tenant_id, character_id, condition_key, source_type, playable_state_key)
        VALUES (?, ?, 'fixture-condition', 'FIXTURE', ?)
        """,
        tenant,
        actor,
        legacyKey);
  }
}
