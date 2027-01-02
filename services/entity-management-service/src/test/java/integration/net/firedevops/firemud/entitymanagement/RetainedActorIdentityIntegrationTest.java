package net.firedevops.firemud.entitymanagement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import net.firedevops.firemud.entitymanagement.repository.ActorActiveConditionRepository;
import net.firedevops.firemud.entitymanagement.repository.ActorIdentityRepository;
import net.firedevops.firemud.entitymanagement.repository.ActorResourceStateRepository;
import net.firedevops.firemud.entitymanagement.repository.CharacterFriendRepository;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@SpringBootTest(
    webEnvironment = WebEnvironment.NONE,
    classes = EntityManagementServiceApplication.class,
    properties = "spring.grpc.server.port=0")
class RetainedActorIdentityIntegrationTest {
  private long tenantId;
  private long accountId;
  private UUID tenantUuid;
  private UUID accountUuid;
  private UUID namespaceUuid;

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) {
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "entity_management_service");
    registry.add(
        "spring.flyway.locations", () -> "classpath:db/migration,classpath:db/migration/saga");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
  }

  @Autowired private CharacterRepository characterRepository;
  @Autowired private ActorIdentityRepository actorIdentityRepository;
  @Autowired private ActorActiveConditionRepository conditionRepository;
  @Autowired private ActorResourceStateRepository resourceRepository;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private CharacterFriendRepository friendRepository;
  @Autowired private Flyway flyway;

  @MockitoBean private GrpcServerLifecycle grpcServerLifecycle;

  @BeforeEach
  void allocateIsolatedFixtureIdentities() {
    tenantId = ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE);
    accountId = ThreadLocalRandom.current().nextLong(1L, Long.MAX_VALUE);
    tenantUuid = UUID.randomUUID();
    accountUuid = UUID.randomUUID();
    namespaceUuid = UUID.randomUUID();
  }

  @Test
  void storedCanonicalIdentityRequiresExactTupleWithoutPromotingLegacyRows() {
    // SQL fixtures prove storage isolation only; they provide no owner authority or runtime
    // admission.
    insertNamespace(tenantUuid, namespaceUuid, PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED);
    UUID legacyActorUuid = UUID.randomUUID();
    long legacyId =
        insertActor(
            "legacy-shared",
            legacyActorUuid,
            null,
            null,
            null,
            null,
            "shared-live",
            "QUARANTINED",
            "OWNER_PROVENANCE_MISSING",
            accountId,
            tenantId);
    UUID resolvedActorUuid = UUID.randomUUID();
    long resolvedId =
        insertActor(
            "owner-resolved",
            resolvedActorUuid,
            accountUuid,
            tenantUuid,
            namespaceUuid,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "shared-live",
            "OWNER_RESOLVED",
            null,
            accountId,
            tenantId);
    assertThat(
            storedActorUuids(
                tenantUuid,
                accountUuid,
                namespaceUuid,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
        .containsExactly(resolvedActorUuid);
    assertThat(
            storedActorUuids(
                UUID.randomUUID(),
                accountUuid,
                namespaceUuid,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
        .isEmpty();
    assertThat(
            storedActorUuids(
                tenantUuid,
                UUID.randomUUID(),
                namespaceUuid,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
        .isEmpty();
    assertThat(
            storedActorUuids(
                tenantUuid,
                accountUuid,
                UUID.randomUUID(),
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
        .isEmpty();
    assertThat(
            storedActorUuids(
                tenantUuid,
                accountUuid,
                namespaceUuid,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED))
        .isEmpty();
    assertThat(characterRepository.findById(resolvedId)).isEmpty();
    var resolved =
        actorIdentityRepository
            .findOwnerResolvedActor(
                tenantUuid.toString(),
                accountUuid.toString(),
                namespaceUuid.toString(),
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
                resolvedActorUuid.toString())
            .orElseThrow();
    assertThat(resolved.characterUuid()).isEqualTo(resolvedActorUuid);
    assertThat(resolved.accountUuid()).isEqualTo(accountUuid);
    assertThat(resolved.tenantUuid()).isEqualTo(tenantUuid);
    assertThat(resolved.playableStateNamespaceId()).isEqualTo(namespaceUuid);
    assertThat(resolved.playableStateScope())
        .isEqualTo(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED);
    assertThat(resolved.status().name()).isEqualTo("OWNER_RESOLVED");
    assertThat(
            characterRepository.findById(legacyId).orElseThrow().getActorIdentity().status().name())
        .isEqualTo("QUARANTINED");
    assertThatThrownBy(() ->
            insertActor(
                "duplicate UUID",
                resolvedActorUuid,
                null,
                null,
                null,
                null,
                "shared-live",
                "QUARANTINED",
                "OWNER_PROVENANCE_MISSING",
                accountId,
                tenantId))
        .isInstanceOf(org.springframework.dao.DuplicateKeyException.class)
        .hasMessageContaining("ux_characters_character_uuid");
    assertThatThrownBy(() ->
            insertNamespace(
                tenantUuid, namespaceUuid, PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED))
        .isInstanceOf(org.springframework.dao.DuplicateKeyException.class)
        .hasMessageContaining("pk_entity_playable_state_namespace_scopes");
  }

  private List<UUID> storedActorUuids(
      UUID tenantUuid, UUID accountUuid, UUID namespaceUuid, PlayableStateScope scope) {
    return jdbcTemplate.queryForList(
        "SELECT character_uuid FROM characters WHERE tenant_uuid = ? AND account_uuid = ? "
            + "AND playable_state_namespace_id = ? AND playable_state_scope = ? "
            + "AND actor_identity_status = 'OWNER_RESOLVED' "
            + "AND actor_identity_quarantine_reason IS NULL ORDER BY character_uuid",
        UUID.class,
        tenantUuid,
        accountUuid,
        namespaceUuid,
        scope.name());
  }

  @Test
  void canonicalOwnerRepositoryReadsExactScopedActorsAndExcludesQuarantine() {
    // These stored identities are controlled SQL inputs, not owner issuance or player admission.
    var shared = PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
    var isolated = PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED;
    UUID otherAccount = UUID.randomUUID();
    UUID otherTenant = UUID.randomUUID();
    UUID otherNamespace = UUID.randomUUID();
    UUID targetActor = UUID.randomUUID();
    UUID accountActor = UUID.randomUUID();
    UUID tenantActor = UUID.randomUUID();
    UUID namespaceActor = UUID.randomUUID();
    UUID quarantinedActor = UUID.randomUUID();
    insertNamespace(tenantUuid, namespaceUuid, shared);
    insertNamespace(tenantUuid, otherNamespace, shared);
    insertNamespace(otherTenant, namespaceUuid, shared);
    // Identical private numeric keys deliberately do not grant canonical tuple equivalence.
    insertActor(
        "reader-target",
        targetActor,
        accountUuid,
        tenantUuid,
        namespaceUuid,
        shared,
        "shared-live",
        "OWNER_RESOLVED",
        null,
        accountId,
        tenantId);
    insertActor(
        "reader-account",
        accountActor,
        otherAccount,
        tenantUuid,
        namespaceUuid,
        shared,
        "shared-live",
        "OWNER_RESOLVED",
        null,
        accountId,
        tenantId);
    insertActor(
        "reader-tenant",
        tenantActor,
        accountUuid,
        otherTenant,
        namespaceUuid,
        shared,
        "shared-live",
        "OWNER_RESOLVED",
        null,
        accountId,
        tenantId);
    insertActor(
        "reader-namespace",
        namespaceActor,
        accountUuid,
        tenantUuid,
        otherNamespace,
        shared,
        "shared-live",
        "OWNER_RESOLVED",
        null,
        accountId,
        tenantId);
    insertActor(
        "reader-quarantine",
        quarantinedActor,
        accountUuid,
        tenantUuid,
        namespaceUuid,
        shared,
        "shared-live",
        "QUARANTINED",
        "TEST_ONLY_UNQUALIFIED",
        accountId,
        tenantId);
    var originalRows =
        jdbcTemplate.queryForList(
            "SELECT to_jsonb(actor)::text || ':' || xmin::text FROM characters actor "
                + "WHERE id IN (SELECT id FROM characters WHERE tenant_id = ? AND account_id = ?) "
                + "ORDER BY character_uuid",
            String.class,
            tenantId,
            accountId);
    assertThat(originalRows).hasSize(5);

    assertThat(
            actorIdentityRepository.findOwnerResolvedRoster(
                tenantUuid.toString(), accountUuid.toString(), namespaceUuid.toString(), shared))
        .extracting(identity -> identity.characterUuid())
        .containsExactly(targetActor);
    assertThat(
            actorIdentityRepository.findOwnerResolvedRoster(
                tenantUuid.toString(), otherAccount.toString(), namespaceUuid.toString(), shared))
        .extracting(identity -> identity.characterUuid())
        .containsExactly(accountActor);
    assertThat(
            actorIdentityRepository.findOwnerResolvedRoster(
                otherTenant.toString(), accountUuid.toString(), namespaceUuid.toString(), shared))
        .extracting(identity -> identity.characterUuid())
        .containsExactly(tenantActor);
    assertThat(
            actorIdentityRepository.findOwnerResolvedRoster(
                tenantUuid.toString(), accountUuid.toString(), otherNamespace.toString(), shared))
        .extracting(identity -> identity.characterUuid())
        .containsExactly(namespaceActor);
    assertThat(
            actorIdentityRepository.findOwnerResolvedRoster(
                tenantUuid.toString(), accountUuid.toString(), namespaceUuid.toString(), isolated))
        .isEmpty();
    assertThat(
            actorIdentityRepository.findOwnerResolvedActor(
                tenantUuid.toString(),
                accountUuid.toString(),
                namespaceUuid.toString(),
                shared,
                targetActor.toString()))
        .get()
        .satisfies(identity -> {
          assertThat(identity.characterUuid()).isEqualTo(targetActor);
          assertThat(identity.accountUuid()).isEqualTo(accountUuid);
          assertThat(identity.tenantUuid()).isEqualTo(tenantUuid);
          assertThat(identity.playableStateNamespaceId()).isEqualTo(namespaceUuid);
          assertThat(identity.playableStateScope()).isEqualTo(shared);
          assertThat(identity.status().name()).isEqualTo("OWNER_RESOLVED");
        });
    for (UUID excluded : List.of(accountActor, tenantActor, namespaceActor, quarantinedActor)) {
      assertThat(
              actorIdentityRepository.findOwnerResolvedActor(
                  tenantUuid.toString(),
                  accountUuid.toString(),
                  namespaceUuid.toString(),
                  shared,
                  excluded.toString()))
          .isEmpty();
    }
    assertThat(
            actorIdentityRepository.findOwnerResolvedActor(
                tenantUuid.toString(),
                otherAccount.toString(),
                namespaceUuid.toString(),
                shared,
                targetActor.toString()))
        .isEmpty();
    assertThat(
            actorIdentityRepository.findOwnerResolvedActor(
                otherTenant.toString(),
                accountUuid.toString(),
                namespaceUuid.toString(),
                shared,
                targetActor.toString()))
        .isEmpty();
    assertThat(
            actorIdentityRepository.findOwnerResolvedActor(
                tenantUuid.toString(),
                accountUuid.toString(),
                otherNamespace.toString(),
                shared,
                targetActor.toString()))
        .isEmpty();
    assertThat(
            actorIdentityRepository.findOwnerResolvedActor(
                tenantUuid.toString(),
                accountUuid.toString(),
                namespaceUuid.toString(),
                isolated,
                targetActor.toString()))
        .isEmpty();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT to_jsonb(actor)::text || ':' || xmin::text FROM characters actor "
                    + "WHERE id IN (SELECT id FROM characters WHERE tenant_id = ? AND account_id = ?) "
                    + "ORDER BY character_uuid",
                String.class,
                tenantId,
                accountId))
        .isEqualTo(originalRows);
  }

  @Test
  void namespaceIdentityAndScopeAreImmutableWithoutActorReferences() {
    for (PlayableStateScope scope :
        new PlayableStateScope[] {
          PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
          PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED
        }) {
      UUID tenantUuid = UUID.randomUUID();
      UUID namespaceUuid = UUID.randomUUID();
      UUID changedTenantUuid = UUID.randomUUID();
      UUID changedNamespaceUuid = UUID.randomUUID();
      PlayableStateScope changedScope =
          scope == PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED
              ? PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED
              : PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
      insertNamespace(tenantUuid, namespaceUuid, scope);

      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM characters WHERE tenant_uuid = ? AND playable_state_namespace_id = ?",
                  Integer.class,
                  tenantUuid,
                  namespaceUuid))
          .isZero();
      assertThat(
              jdbcTemplate.update(
                  "UPDATE entity_playable_state_namespace_scopes "
                      + "SET tenant_uuid = ?, playable_state_namespace_id = ?, playable_state_scope = ? "
                      + "WHERE tenant_uuid = ? AND playable_state_namespace_id = ?",
                  tenantUuid,
                  namespaceUuid,
                  scope.name(),
                  tenantUuid,
                  namespaceUuid))
          .isOne();

      assertNamespaceIdentityUpdateRejected(
          "UPDATE entity_playable_state_namespace_scopes SET tenant_uuid = ? "
              + "WHERE tenant_uuid = ? AND playable_state_namespace_id = ?",
          changedTenantUuid,
          tenantUuid,
          namespaceUuid);
      assertNamespaceIdentityUpdateRejected(
          "UPDATE entity_playable_state_namespace_scopes SET playable_state_namespace_id = ? "
              + "WHERE tenant_uuid = ? AND playable_state_namespace_id = ?",
          changedNamespaceUuid,
          tenantUuid,
          namespaceUuid);
      assertNamespaceIdentityUpdateRejected(
          "UPDATE entity_playable_state_namespace_scopes SET playable_state_scope = ? "
              + "WHERE tenant_uuid = ? AND playable_state_namespace_id = ?",
          changedScope.name(),
          tenantUuid,
          namespaceUuid);

      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT playable_state_scope FROM entity_playable_state_namespace_scopes "
                      + "WHERE tenant_uuid = ? AND playable_state_namespace_id = ?",
                  String.class,
                  tenantUuid,
                  namespaceUuid))
          .isEqualTo(scope.name());
    }
  }

  @Test
  void freshDefaultFlywayInstallsCompleteCombinedManifest() {
    // Flyway normalizes the declared Saga sub-location into its recursive parent location.
    assertThat(flyway.getConfiguration().getLocations())
        .extracting(location -> location.getDescriptor())
        .containsExactly("classpath:db/migration");
    assertThat(flyway.getConfiguration().getTable())
        .isEqualTo("flyway_schema_history_entity_management_service");
    assertThat(flyway.getConfiguration().isOutOfOrder()).isFalse();
    assertThat(flyway.info().applied())
        .filteredOn(migration -> migration.getVersion() != null)
        .extracting(migration -> migration.getVersion().getVersion())
        .containsExactly(
            "1", "1000", "1001", "1002", "1003", "1004", "1005", "1006", "1007", "1008", "1009",
            "1010", "1011", "1012", "1014", "1015", "1016", "1017", "1018", "1019", "1020", "1021",
            "1022", "1023", "1024", "1025", "1026", "1027", "1028", "1029", "1030", "1031", "1032",
            "1033");
    assertThat(flyway.info().applied())
        .filteredOn(migration -> migration.getVersion() != null)
        .extracting(migration -> migration.getScript())
        .containsExactly(
            "V1__baseline.sql",
            "saga/V1000__create_saga_schema.sql",
            "saga/V1001__saga_instance_table.sql",
            "saga/V1002__saga_step_table.sql",
            "V1003__quarantine_unresolved_actor_identity.sql",
            "V1004__build_actor_identity_indexes_concurrently.sql",
            "V1005__validate_actor_identity_constraints.sql",
            "V1006__preseeded_actor_assignment.sql",
            "V1007__preseeded_assignment_owner_snapshot.sql",
            "V1008__canonical_gameplay_roster_snapshots.sql",
            "V1009__canonical_publication_uuid_actor_evidence.sql",
            "V1010__canonical_roster_owner_counters.sql",
            "V1011__fresh_selected_empty_source_catalogue.sql",
            "V1012__canonical_roster_retention.sql",
            "V1014__canonical_roster_retirement_observation.sql",
            "V1015__entity_character_create_terminal.sql",
            "V1016__player_created_roster_snapshot_receipts.sql",
            "V1017__player_created_actor_quarantine.sql",
            "V1018__canonical_roster_staged_retirement.sql",
            "V1019__canonical_roster_snapshot_retirement_seals.sql",
            "V1020__canonical_roster_created_retirement_recognition.sql",
            "V1021__character_create_binary_safe_immutability.sql",
            "V1022__preseeded_runtime_actor_projection.sql",
            "V1023__player_created_runtime_projection.sql",
            "V1024__ordinary_account_uuid_owner.sql",
            "V1025__entity_owner_runtime_family_catalog.sql",
            "V1026__entity_catalog_snapshot_exact_frames.sql",
            "V1027__preseeded_fixture_assignment_provenance.sql",
            "V1028__ordinary_dev_assignment_grant.sql",
            "V1029__entity_mutation_request_digest.sql",
            "V1030__unique_character_names.sql",
            "V1031__region_items.sql",
            "V1032__room_population.sql",
            "V1033__item_examine_description.sql",
            "V1034__regional_health.sql",
            "V1035__regional_player_facts.sql");
    assertThat(flyway.info().current().getVersion())
        .isEqualTo(MigrationVersion.fromVersion("1035"));
    assertThat(flyway.info().applied())
        .extracting(migration -> migration.getState())
        .doesNotContain(MigrationState.OUT_OF_ORDER);
  }

  private void insertNamespace(UUID tenantUuid, UUID namespaceUuid, PlayableStateScope scope) {
    jdbcTemplate.update(
        "INSERT INTO entity_playable_state_namespace_scopes "
            + "(tenant_uuid, playable_state_namespace_id, playable_state_scope) VALUES (?, ?, ?)",
        tenantUuid,
        namespaceUuid,
        scope.name());
  }

  private void assertNamespaceIdentityUpdateRejected(String sql, Object... arguments) {
    assertThatThrownBy(() -> jdbcTemplate.update(sql, arguments))
        .hasMessageContaining("entity playable-state namespace identity is immutable");
  }

  private long insertActor(
      String name,
      UUID characterUuid,
      UUID accountUuid,
      UUID tenantUuid,
      UUID namespaceUuid,
      PlayableStateScope scope,
      String legacyStateKey,
      String status,
      String quarantineReason,
      long legacyAccountId,
      long legacyTenantId) {
    Long actorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO characters (account_id, name, tenant_id, playable_state_key, character_uuid, account_uuid, tenant_uuid, playable_state_namespace_id, playable_state_scope, actor_identity_status, actor_identity_quarantine_reason) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id",
            Long.class,
            legacyAccountId,
            name,
            legacyTenantId,
            legacyStateKey,
            characterUuid,
            accountUuid,
            tenantUuid,
            namespaceUuid,
            scope == null ? null : scope.name(),
            status,
            quarantineReason);
    return Objects.requireNonNull(
        actorId, "Character INSERT ... RETURNING id must return the inserted actor ID");
  }

  private record MigrationHistoryEntry(
      int installedRank, String version, String script, Integer checksum, boolean success) {}
}
