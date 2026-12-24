package net.firedevops.firemud.entitymanagement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.RuntimeAccountIdentityEvidence;
import net.firedevops.firemud.common.entity.sourceintake.EntityEmptySelectedSourceIntakeReceipt;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireTestData;
import net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence;
import net.firedevops.firemud.common.world.CanonicalGameplayRunOwnedFixtureSourceEvidence;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold;
import net.firedevops.firemud.entitymanagement.repository.ActorActiveConditionRepository;
import net.firedevops.firemud.entitymanagement.repository.ActorResourceStateRepository;
import net.firedevops.firemud.entitymanagement.repository.CharacterEquipmentRepository;
import net.firedevops.firemud.entitymanagement.repository.CharacterFriendRepository;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.repository.EntityEmptySelectedSourceIntakePostgresFixture;
import net.firedevops.firemud.entitymanagement.repository.InventoryEntryRepository;
import net.firedevops.firemud.entitymanagement.service.CanonicalGameplayRosterEntryPolicy;
import net.firedevops.firemud.entitymanagement.service.CanonicalGameplayRosterExecutionContext;
import net.firedevops.firemud.entitymanagement.service.CanonicalGameplayRosterOwnerEvidence;
import net.firedevops.firemud.entitymanagement.service.CanonicalGameplayRosterReadRequest;
import net.firedevops.firemud.entitymanagement.service.CanonicalGameplayRosterTarget;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentOwnerEvidence;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceipt;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptRequest;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentRequest;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentResult;
import net.firedevops.firemud.entitymanagement.service.PreseededActorCorePayload;
import net.firedevops.firemud.entitymanagement.sourceintake.EntityEmptySelectedSourceIntakeRepository;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.dao.DataAccessException;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
class PreseededActorAssignmentIntegrationTest {
  private UUID assignmentUuid;
  private UUID secondAssignmentUuid;
  private UUID accountUuid;
  private UUID secondAccountUuid;
  private UUID tenantUuid;
  private UUID realmUuid;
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
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
  }

  @Autowired private CharacterRepository characterRepository;
  @Autowired private CharacterFriendRepository characterFriendRepository;
  @Autowired private ActorResourceStateRepository actorResourceStateRepository;
  @Autowired private ActorActiveConditionRepository actorActiveConditionRepository;
  @Autowired private InventoryEntryRepository inventoryEntryRepository;
  @Autowired private CharacterEquipmentRepository characterEquipmentRepository;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private PlatformTransactionManager transactionManager;

  @MockitoBean private GrpcServerLifecycle grpcServerLifecycle;

  @BeforeEach
  void createIsolatedOwnerProofIdentities() {
    assignmentUuid = UUID.randomUUID();
    secondAssignmentUuid = UUID.randomUUID();
    accountUuid = UUID.randomUUID();
    secondAccountUuid = UUID.randomUUID();
    tenantUuid = UUID.randomUUID();
    realmUuid = UUID.randomUUID();
    namespaceUuid = UUID.randomUUID();
  }

  @Test
  void postgresFixtureAssignmentCommitsSeparateProvenanceAndImmutableRuntimeProjection() {
    // Controlled disposable owner wire fixture only. This test exercises the
    // real repository, migrations and transaction, not live fixture authority.
    var source = fixtureAssignmentSource();
    var route = source.request();
    var evidence =
        new PreseededActorAssignmentOwnerEvidence(
            assignmentUuid,
            accountUuid,
            PreseededActorAssignmentOwnerEvidence.Eligibility.ELIGIBLE,
            Instant.parse("2026-10-04T00:00:00Z"),
            9L,
            "1".repeat(64),
            route.canonicalTenantUuid(),
            route.realmUuid(),
            route.worldSlug(),
            route.realmSlug(),
            route.canonicalGameInstanceUuid().toString(),
            route.expectedCatalogRevision(),
            route.canonicalVersionUuid(),
            source.fixturePolicySealEvidenceDigest().substring(7),
            route.playableStateNamespaceUuid(),
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            PreseededActorAssignmentOwnerEvidence.PublishedEntryPolicy.PRESEEDED_ONLY,
            PreseededActorAssignmentOwnerEvidence.AccountPurpose.PRESEEDED_ACTOR_STAGING,
            PreseededActorAssignmentOwnerEvidence.AccountCurrentness.CURRENT_AT_REVALIDATION,
            "3".repeat(64),
            null,
            null,
            source);
    var target =
        new PreseededActorAssignmentExpectedTarget(
            evidence.canonicalTenantUuid(),
            evidence.realmUuid(),
            evidence.worldSlug(),
            evidence.realmSlug(),
            evidence.gameInstanceId(),
            evidence.catalogRevision(),
            evidence.canonicalVersionUuid(),
            evidence.frozenPolicyDigest(),
            evidence.playableStateNamespaceId(),
            null,
            evidence.playableStateScope(),
            evidence.fixturePolicySeal());
    var request =
        new PreseededActorAssignmentRequest(
            assignmentUuid,
            accountUuid,
            new PreseededActorCorePayload(
                PreseededActorCorePayload.ActorKind.PLAYER, "Fixture Actor"),
            target);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT character_maximum_length FROM information_schema.columns WHERE table_schema=current_schema() "
                    + "AND table_name='entity_preseeded_actor_assignment_operations' "
                    + "AND column_name='publication_evidence_format'",
                Integer.class))
        .isEqualTo(24);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                    + "WHERE conrelid='entity_preseeded_actor_assignment_operations'::regclass "
                    + "AND conname='ck_entity_preseeded_assignment_publication_evidence' AND convalidated",
                String.class))
        .contains("RUN_OWNED_FIXTURE");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_get_functiondef(tgfoid) FROM pg_trigger "
                    + "WHERE tgrelid='entity_preseeded_actor_assignment_operations'::regclass "
                    + "AND tgname='trg_entity_preseeded_assignment_current_publication' AND tgenabled='O'",
                String.class))
        .contains("RUN_OWNED_FIXTURE");

    var assigned =
        characterRepository.assignPreseededActor(
            request,
            evidence,
            accountIdentity(assignmentUuid, accountUuid),
            request.mutationIntentDigest());
    assertThat(assigned.outcome()).isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
    var selector =
        new PreseededActorAssignmentReceiptRequest(
            assignmentUuid, accountUuid, assigned.characterUuid(), assigned.intentDigest(), target);
    var receipt = characterRepository.readPreseededActorAssignmentReceipt(selector).orElseThrow();
    var reference = characterRepository.readPreseededActorRuntimeReference(selector).orElseThrow();
    assertThat(receipt.fixtureSource()).isEqualTo(source);
    assertThat(receipt.publishedOwnerProofDigest()).isNull();
    assertThat(receipt.fixtureGameSessionOwnerProofDigest())
        .isEqualTo(source.gameSessionOwnerProof().proofDigest());
    assertThat(reference.runtimeEntityId().value()).isPositive();
    assertThat(reference.projectionGeneration()).isEqualTo(1L);
    assertThat(reference.projectionFence()).isEqualTo(1L);
    assertThat(reference.assignmentReceipt()).isEqualTo(receipt);
    var operation =
        jdbcTemplate.queryForMap(
            "SELECT status,completed_at,publication_evidence_format,published_version_id,"
                + "published_version_number,canonical_version_uuid,published_owner_proof_digest,"
                + "published_release_bundle_ref,fixture_source_bytes,fixture_owner_proof_digest FROM "
                + "entity_preseeded_actor_assignment_operations WHERE assignment_uuid=?",
            assignmentUuid);
    assertThat(operation.get("status")).isEqualTo("ASSIGNED");
    assertThat(operation.get("completed_at")).isNotNull();
    assertThat(operation.get("publication_evidence_format")).isEqualTo("RUN_OWNED_FIXTURE");
    assertThat(operation.get("published_version_id")).isNull();
    assertThat(operation.get("published_version_number")).isNull();
    assertThat(operation.get("canonical_version_uuid")).isEqualTo(route.canonicalVersionUuid());
    assertThat(operation.get("published_owner_proof_digest")).isNull();
    assertThat(operation.get("published_release_bundle_ref")).isNull();
    assertThat((byte[]) operation.get("fixture_source_bytes")).isEqualTo(source.canonicalBytes());
    assertThat(operation.get("fixture_owner_proof_digest"))
        .isEqualTo(source.gameSessionOwnerProof().proofDigest());
    var projection =
        jdbcTemplate.queryForMap(
            "SELECT runtime_entity_id,published_owner_proof_digest,fixture_owner_proof_digest,projection_state "
                + "FROM entity_preseeded_actor_runtime_projections WHERE assignment_uuid=?",
            assignmentUuid);
    assertThat(projection.get("runtime_entity_id")).isEqualTo(reference.runtimeEntityId().value());
    assertThat(projection.get("published_owner_proof_digest")).isNull();
    assertThat(projection.get("fixture_owner_proof_digest"))
        .isEqualTo(source.gameSessionOwnerProof().proofDigest());
    assertThat(projection.get("projection_state")).isEqualTo("CURRENT");

    // Retry the exact original; no second runtime identity or changed receipt.
    assertThat(
            characterRepository.assignPreseededActor(
                request,
                evidence,
                accountIdentity(assignmentUuid, accountUuid),
                request.mutationIntentDigest()))
        .isEqualTo(assigned);
    assertThat(characterRepository.readPreseededActorRuntimeReference(selector))
        .contains(reference);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_preseeded_actor_runtime_projections WHERE assignment_uuid=?",
                Integer.class,
                assignmentUuid))
        .isEqualTo(1);
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "UPDATE entity_preseeded_actor_assignment_operations SET fixture_source_bytes=? WHERE assignment_uuid=?",
                new byte[] {1, 2, 3},
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "UPDATE entity_preseeded_actor_assignment_operations SET fixture_owner_proof_digest=? WHERE assignment_uuid=?",
                "sha256:" + "c".repeat(64),
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "UPDATE entity_preseeded_actor_runtime_projections SET fixture_owner_proof_digest=? WHERE assignment_uuid=?",
                "sha256:" + "c".repeat(64),
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);
    assertThat(characterRepository.readPreseededActorAssignmentReceipt(selector)).contains(receipt);
    assertThat(characterRepository.readPreseededActorRuntimeReference(selector))
        .contains(reference);
  }

  private CanonicalGameplayRunOwnedFixtureSourceEvidence fixtureAssignmentSource() {
    var capability =
        RunOwnedInitialAdmissionFixtureWireCodec.parseCapability(
            RunOwnedInitialAdmissionFixtureWireTestData.validCapabilityJson()
                .getBytes(StandardCharsets.UTF_8));
    var source =
        RunOwnedInitialAdmissionFixtureWireCodec.parseSourceReceipt(
            RunOwnedInitialAdmissionFixtureWireTestData.validSourceReceiptJson()
                .getBytes(StandardCharsets.UTF_8),
            capability);
    var policyBytes =
        RunOwnedInitialAdmissionFixtureWireCodec.fixturePolicyRequestBytes(
            capability,
            source.creationEvidence(),
            source.sourceEvidence(),
            source.launchReadEvidence());
    UUID instance = UUID.randomUUID();
    UUID version =
        UUID.fromString(
            source.launchReadEvidence().publishedReleaseBundle().getCanonicalVersionId());
    var route =
        new CanonicalGameplayRosterOwnerReadEvidence.Request(
            assignmentUuid,
            accountUuid,
            source.sourceEvidence().targetNamespace(),
            source.sourceEvidence().canonicalTenantId(),
            capability.worldSlug(),
            realmUuid,
            capability.realmSlug(),
            namespaceUuid,
            "SHARED",
            instance,
            version,
            1L,
            73L,
            82L);
    var holdRequest =
        new WorldCanonicalInitialAdmissionHold.Request(
            route.targetNamespace(),
            route.canonicalTenantUuid(),
            route.worldSlug(),
            route.realmUuid(),
            route.playableStateNamespaceUuid(),
            route.playableStateScope(),
            route.canonicalGameInstanceUuid(),
            route.canonicalVersionUuid(),
            82L,
            "fixture-first-open",
            "a".repeat(64),
            WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin.NO_PRIOR_POINTER,
            1L,
            null);
    var proof =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            new WorldCanonicalInitialAdmissionHold.HoldIdentity(
                holdRequest, UUID.randomUUID(), UUID.randomUUID()),
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED,
            73L,
            91L,
            "sha256:" + "b".repeat(64),
            false,
            Instant.parse("2026-10-08T03:04:05Z"));
    var seal = source.fixturePolicySeal();
    return new CanonicalGameplayRunOwnedFixtureSourceEvidence(
        route,
        "1".repeat(64),
        proof,
        policyBytes,
        seal.operationId(),
        seal.requestDigest(),
        seal.evidenceDigest());
  }

  @Test
  void receiptLockRequiresCallerOwnedWritableTransactionThroughRepositoryProxy() {
    UUID absentActor = UUID.randomUUID();
    assertThatThrownBy(() ->
            characterRepository.lockCurrentPreseededActorAssignmentReceipt(
                assignmentUuid, accountUuid, absentActor, "a".repeat(64)))
        .isInstanceOf(IllegalTransactionStateException.class);

    TransactionTemplate writable = new TransactionTemplate(transactionManager);
    Optional<PreseededActorAssignmentReceipt> absentReceipt =
        writable.execute(ignored ->
            characterRepository.lockCurrentPreseededActorAssignmentReceipt(
                assignmentUuid, accountUuid, absentActor, "a".repeat(64)));
    assertThat(absentReceipt).isEmpty();

    TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
    readOnly.setReadOnly(true);
    assertThatThrownBy(() ->
            readOnly.execute(ignored ->
                characterRepository.lockCurrentPreseededActorAssignmentReceipt(
                    assignmentUuid, accountUuid, absentActor, "a".repeat(64))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("writable hold transaction");
  }

  @Test
  void postgresMigrationInstallsAndEnforcesDeferredAssignmentForeignKeys() {
    assign(
        assignmentUuid,
        accountUuid,
        4L,
        PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
        "Assigned Actor");

    UUID missingCharacterUuid = UUID.randomUUID();
    UUID invalidOperationUuid = UUID.randomUUID();
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "INSERT INTO entity_preseeded_actor_assignment_operations ("
                    + "assignment_uuid, intent_digest, account_uuid, account_uuid_provenance, "
                    + "account_identity_schema_version, account_identity_target_namespace, "
                    + "source_account_row_id, eligibility, "
                    + "eligibility_evaluated_at, membership_authority_generation, "
                    + "eligibility_evidence_digest, tenant_uuid, realm_uuid, world_slug, "
                    + "realm_slug, game_instance_id, catalog_revision, canonical_version_uuid, "
                    + "publication_evidence_format, frozen_policy_digest, "
                    + "playable_state_namespace_id, playable_state_scope, entry_policy, "
                    + "actor_kind, display_name, status, character_uuid, completed_at, "
                    + "account_authority_snapshot_digest, account_purpose, account_currentness, "
                    + "published_owner_proof_digest, published_release_bundle_ref) "
                    + "SELECT ?, intent_digest, account_uuid, account_uuid_provenance, "
                    + "account_identity_schema_version, account_identity_target_namespace, "
                    + "source_account_row_id, eligibility, "
                    + "eligibility_evaluated_at, membership_authority_generation, "
                    + "eligibility_evidence_digest, tenant_uuid, realm_uuid, world_slug, "
                    + "realm_slug, game_instance_id, catalog_revision, canonical_version_uuid, "
                    + "publication_evidence_format, frozen_policy_digest, "
                    + "playable_state_namespace_id, playable_state_scope, entry_policy, "
                    + "actor_kind, display_name, 'ASSIGNED', ?, CURRENT_TIMESTAMP "
                    + ", account_authority_snapshot_digest, account_purpose, "
                    + "account_currentness, published_owner_proof_digest, "
                    + "published_release_bundle_ref "
                    + "FROM entity_preseeded_actor_assignment_operations "
                    + "WHERE assignment_uuid = ?",
                invalidOperationUuid,
                missingCharacterUuid,
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT conname FROM pg_constraint "
                    + "WHERE conname IN (?, ?, ?) AND contype = 'f' AND convalidated "
                    + "AND condeferrable AND condeferred "
                    + "AND conrelid = 'entity_preseeded_actor_assignment_operations'::regclass",
                String.class,
                "fk_entity_preseeded_assignment_tenant_identity",
                "fk_entity_preseeded_assignment_namespace",
                "fk_entity_preseeded_assignment_character"))
        .containsExactlyInAnyOrder(
            "fk_entity_preseeded_assignment_tenant_identity",
            "fk_entity_preseeded_assignment_namespace",
            "fk_entity_preseeded_assignment_character");
  }

  @Test
  void firstAssignmentCreatesTheFreshEntityTenantMappingAndItsOwnerRows() {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_tenant_identities "
                    + "WHERE canonical_tenant_uuid = ?",
                Integer.class,
                tenantUuid))
        .isZero();

    PreseededActorAssignmentResult assigned =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");

    assertThat(assigned.outcome()).isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_preseeded_actor_assignment_operations operation "
                    + "JOIN entity_tenant_identities tenant "
                    + "ON tenant.canonical_tenant_uuid = operation.tenant_uuid "
                    + "WHERE operation.assignment_uuid = ? AND operation.tenant_uuid = ?",
                Integer.class,
                assignmentUuid,
                tenantUuid))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM characters actor "
                    + "JOIN entity_tenant_identities tenant "
                    + "ON tenant.entity_tenant_row_id = actor.tenant_id "
                    + "WHERE actor.character_uuid = ? AND tenant.canonical_tenant_uuid = ?",
                Integer.class,
                assigned.characterUuid(),
                tenantUuid))
        .isEqualTo(1);
  }

  @Test
  void exactRetryReturnsSamePersistedActorAndChangedIntentConflictsBeforeAllocation() {
    PreseededActorAssignmentResult first =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");
    PreseededActorAssignmentResult retry =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");
    PreseededActorAssignmentResult changedIntent =
        assign(
            assignmentUuid,
            accountUuid,
            5L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");

    assertThat(first.outcome()).isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
    assertThat(retry).isEqualTo(first);
    assertThat(retry.characterUuid()).isEqualTo(first.characterUuid());
    assertConflictWithoutActorDisclosure(changedIntent);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM characters WHERE character_uuid = ? "
                    + "AND account_uuid = ? AND tenant_uuid = ? "
                    + "AND playable_state_namespace_id = ? AND actor_identity_status = 'OWNER_RESOLVED'",
                Integer.class,
                first.characterUuid(),
                accountUuid,
                tenantUuid,
                namespaceUuid))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_preseeded_actor_assignment_operations "
                    + "WHERE assignment_uuid = ?",
                Integer.class,
                assignmentUuid))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM characters c "
                    + "JOIN entity_tenant_identities t "
                    + "ON c.tenant_id = t.entity_tenant_row_id "
                    + "WHERE c.character_uuid = ? AND t.canonical_tenant_uuid = ?",
                Integer.class,
                first.characterUuid(),
                tenantUuid))
        .isEqualTo(1);
  }

  @Test
  void committedReceiptIsExactReplayStableAndDeniedForChangedOrQuarantinedActor() {
    PreseededActorAssignmentResult assigned =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");
    var evidence =
        evidence(assignmentUuid, accountUuid, 4L, PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED);
    var expectedTarget =
        new PreseededActorAssignmentExpectedTarget(
            tenantUuid,
            realmUuid,
            "world",
            "realm",
            "game-instance",
            4L,
            UUID.fromString("17000000-0000-4000-8000-000000000017"),
            "2".repeat(64),
            namespaceUuid,
            "release-bundle/test",
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED);
    var exactRequest =
        new PreseededActorAssignmentReceiptRequest(
            assignmentUuid,
            accountUuid,
            assigned.characterUuid(),
            assigned.intentDigest(),
            expectedTarget);

    var receipt =
        characterRepository.readPreseededActorAssignmentReceipt(exactRequest).orElseThrow();
    assertThat(characterRepository.readPreseededActorAssignmentReceipt(exactRequest))
        .contains(receipt);
    assertThat(receipt.assignmentUuid()).isEqualTo(assignmentUuid);
    assertThat(receipt.canonicalAccountUuid()).isEqualTo(accountUuid);
    assertThat(receipt.characterUuid()).isEqualTo(assigned.characterUuid());
    assertThat(receipt.intentDigest()).isEqualTo(assigned.intentDigest());
    assertThat(receipt.target()).isEqualTo(expectedTarget);
    assertThat(receipt.accountPurpose())
        .isEqualTo(PreseededActorAssignmentOwnerEvidence.AccountPurpose.PRESEEDED_ACTOR_STAGING);
    assertThat(receipt.accountCurrentness())
        .isEqualTo(
            PreseededActorAssignmentOwnerEvidence.AccountCurrentness.CURRENT_AT_REVALIDATION);
    assertThat(receipt.accountIdentitySchemaVersion()).isEqualTo(1);
    assertThat(receipt.accountIdentityTargetNamespace()).isEqualTo("dev");
    assertThat(receipt.sourceAccountRowId()).isEqualTo(23L);
    assertThat(receipt.accountUuidProvenance()).isEqualTo("ACCOUNT_DATABASE_INSERT");
    assertThat(receipt.eligibility())
        .isEqualTo(PreseededActorAssignmentOwnerEvidence.Eligibility.ELIGIBLE);
    assertThat(receipt.eligibleAtRevalidation()).isTrue();
    assertThat(receipt.publishedReleaseBundleRef()).isEqualTo("release-bundle/test");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT canonical_version_uuid FROM entity_preseeded_actor_assignment_operations "
                    + "WHERE assignment_uuid = ?",
                UUID.class,
                assignmentUuid))
        .isEqualTo(expectedTarget.canonicalVersionUuid());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT publication_evidence_format FROM entity_preseeded_actor_assignment_operations "
                    + "WHERE assignment_uuid = ?",
                String.class,
                assignmentUuid))
        .isEqualTo("CANONICAL_UUID");
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "UPDATE entity_preseeded_actor_assignment_operations "
                    + "SET canonical_version_uuid = ? WHERE assignment_uuid = ?",
                UUID.randomUUID(),
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);

    assertThat(
            characterRepository.readPreseededActorAssignmentReceipt(
                new PreseededActorAssignmentReceiptRequest(
                    assignmentUuid,
                    accountUuid,
                    assigned.characterUuid(),
                    "f".repeat(64),
                    expectedTarget)))
        .isEmpty();
    assertThat(
            characterRepository.readPreseededActorAssignmentReceipt(
                new PreseededActorAssignmentReceiptRequest(
                    assignmentUuid,
                    secondAccountUuid,
                    assigned.characterUuid(),
                    assigned.intentDigest(),
                    expectedTarget)))
        .isEmpty();
    assertThat(
            characterRepository.readPreseededActorAssignmentReceipt(
                new PreseededActorAssignmentReceiptRequest(
                    assignmentUuid,
                    accountUuid,
                    UUID.randomUUID(),
                    assigned.intentDigest(),
                    expectedTarget)))
        .isEmpty();

    jdbcTemplate.update(
        "UPDATE characters SET account_id = 24 WHERE character_uuid = ?", assigned.characterUuid());
    assertThat(characterRepository.readPreseededActorAssignmentReceipt(exactRequest)).isEmpty();
    jdbcTemplate.update(
        "UPDATE characters SET account_id = 23 WHERE character_uuid = ?", assigned.characterUuid());

    jdbcTemplate.update(
        "UPDATE characters SET actor_identity_status = 'QUARANTINED', "
            + "actor_identity_quarantine_reason = 'OWNER_PROVENANCE_MISSING' "
            + "WHERE character_uuid = ?",
        assigned.characterUuid());
    assertThat(characterRepository.readPreseededActorAssignmentReceipt(exactRequest)).isEmpty();

    PreseededActorAssignmentOwnerEvidence changedReleaseRef =
        withPublishedReleaseBundleRef(evidence, "release-bundle/changed");
    PreseededActorAssignmentRequest replayRequest = assignmentRequest(changedReleaseRef);
    PreseededActorAssignmentResult changedRelease =
        characterRepository.assignPreseededActor(
            replayRequest,
            changedReleaseRef,
            accountIdentity(assignmentUuid, accountUuid),
            replayRequest.mutationIntentDigest());
    assertConflictWithoutActorDisclosure(changedRelease);
  }

  @Test
  void reservedAuthoredTenantKeyDoesNotBlockOwnerResolvedCharacterAssignment() throws Exception {
    for (boolean captureEmptyRosterBeforeSource : List.of(true, false)) {
      String schema = "pc_" + UUID.randomUUID().toString().replace("-", "");
      try {
        migrationFlyway(schema).load().migrate();
        DSLContext isolatedDsl = DSL.using(dataSource(schema), SQLDialect.POSTGRES);
        EntityEmptySelectedSourceIntakeRepository sourceRepository =
            new EntityEmptySelectedSourceIntakeRepository(isolatedDsl);
        var sourceFixture = EntityEmptySelectedSourceIntakePostgresFixture.create("1");
        tenantUuid = sourceFixture.authorization().tenantId();
        var owner =
            evidence(
                assignmentUuid,
                accountUuid,
                4L,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
                sourceFixture.authorization().versionId());

        if (captureEmptyRosterBeforeSource) {
          assertEmptyCanonicalRosterCreatedTenantMapping(isolatedDsl, owner, schema);
        }

        var sourceReceipt =
            sourceRepository.retainFresh(
                sourceFixture.inputs(),
                EntityEmptySelectedSourceIntakeReceipt.requestDigest(
                    sourceFixture.authorization().targetNamespace(),
                    sourceFixture.authorization(),
                    sourceFixture.freezeEvidence()));
        assertThat(sourceReceipt.localTenantKey()).isEqualTo(1L);

        if (!captureEmptyRosterBeforeSource) {
          assertEmptyCanonicalRosterCreatedTenantMapping(isolatedDsl, owner, schema);
        }

        Long entityTenantRowId =
            isolatedDsl
                .fetchSingle(
                    "SELECT entity_tenant_row_id FROM entity_tenant_identities "
                        + "WHERE canonical_tenant_uuid = ?",
                    owner.canonicalTenantUuid())
                .get(0, Long.class);
        assertThat(entityTenantRowId).isEqualTo(sourceReceipt.localTenantKey());
        byte[] receiptBytes = sourceReceipt.canonicalBytes();

        PreseededActorAssignmentRequest request = assignmentRequest(owner, "Reserved-Key Actor");
        PreseededActorAssignmentResult assigned =
            isolatedDsl.transactionResult(configuration ->
                new CharacterRepository(DSL.using(configuration))
                    .assignPreseededActor(
                        request,
                        owner,
                        accountIdentity(assignmentUuid, accountUuid),
                        request.mutationIntentDigest()));
        assertThat(assigned.outcome()).isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
        assertThat(assigned.characterUuid()).isNotNull();

        assertThatThrownBy(() ->
                isolatedDsl.execute(
                    "INSERT INTO characters (account_id, name, tenant_id) "
                        + "VALUES (23, 'Legacy Reserved-Key Actor', ?)",
                    sourceReceipt.localTenantKey()))
            .isInstanceOf(org.jooq.exception.DataAccessException.class)
            .hasMessageContaining("reserved by an immutable empty-source receipt");
        assertThatThrownBy(() ->
                isolatedDsl.execute(
                    "UPDATE characters SET account_uuid = NULL, tenant_uuid = NULL, "
                        + "playable_state_namespace_id = NULL, playable_state_scope = NULL, "
                        + "actor_identity_status = 'QUARANTINED', "
                        + "actor_identity_quarantine_reason = 'OWNER_PROVENANCE_MISSING' "
                        + "WHERE character_uuid = ?",
                    assigned.characterUuid()))
            .isInstanceOf(org.jooq.exception.DataAccessException.class)
            .hasMessageContaining("reserved by an immutable empty-source receipt");

        var retainedSourceReceipt =
            sourceRepository
                .read(sourceReceipt.targetNamespace(), sourceReceipt.intakeRequestId())
                .orElseThrow();
        assertThat(retainedSourceReceipt.canonicalBytes()).containsExactly(receiptBytes);
        assertThat(retainedSourceReceipt.receiptDigest()).isEqualTo(sourceReceipt.receiptDigest());
      } finally {
        String checkedSchema = schema.replaceAll("[^a-zA-Z0-9_]", "");
        DSL.using(dataSource(null), SQLDialect.POSTGRES)
            .execute("DROP SCHEMA IF EXISTS \"" + checkedSchema + "\" CASCADE");
      }
    }
  }

  @Test
  void selectedAssignmentReadRequiresExactOwnerTargetAndCurrentActorProvenance() {
    PreseededActorAssignmentResult assigned =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Selected Actor");
    var ownerEvidence =
        evidence(assignmentUuid, accountUuid, 4L, PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED);
    var expectedTarget = assignmentRequest(ownerEvidence).expectedTarget();

    var receipt =
        characterRepository
            .readSelectedPreseededActorAssignmentReceipt(
                accountUuid,
                assigned.characterUuid(),
                expectedTarget,
                ownerEvidence.publishedOwnerProofDigest())
            .orElseThrow();
    assertThat(receipt.assignmentUuid()).isEqualTo(assignmentUuid);
    assertThat(receipt.canonicalAccountUuid()).isEqualTo(accountUuid);
    assertThat(receipt.characterUuid()).isEqualTo(assigned.characterUuid());
    assertThat(receipt.intentDigest()).isEqualTo(assigned.intentDigest());

    assertThat(
            characterRepository.readSelectedPreseededActorAssignmentReceipt(
                secondAccountUuid,
                assigned.characterUuid(),
                expectedTarget,
                ownerEvidence.publishedOwnerProofDigest()))
        .isEmpty();
    assertThat(
            characterRepository.readSelectedPreseededActorAssignmentReceipt(
                accountUuid,
                UUID.randomUUID(),
                expectedTarget,
                ownerEvidence.publishedOwnerProofDigest()))
        .isEmpty();
    assertThat(
            characterRepository.readSelectedPreseededActorAssignmentReceipt(
                accountUuid,
                assigned.characterUuid(),
                new PreseededActorAssignmentExpectedTarget(
                    tenantUuid,
                    realmUuid,
                    "world",
                    "realm",
                    "game-instance",
                    5L,
                    expectedTarget.canonicalVersionUuid(),
                    expectedTarget.frozenPolicyDigest(),
                    namespaceUuid,
                    expectedTarget.publishedReleaseBundleRef(),
                    PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED),
                ownerEvidence.publishedOwnerProofDigest()))
        .isEmpty();
    assertThat(
            characterRepository.readSelectedPreseededActorAssignmentReceipt(
                accountUuid,
                assigned.characterUuid(),
                new PreseededActorAssignmentExpectedTarget(
                    tenantUuid,
                    realmUuid,
                    "world",
                    "realm",
                    "game-instance",
                    4L,
                    expectedTarget.canonicalVersionUuid(),
                    expectedTarget.frozenPolicyDigest(),
                    namespaceUuid,
                    expectedTarget.publishedReleaseBundleRef(),
                    PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED),
                ownerEvidence.publishedOwnerProofDigest()))
        .isEmpty();
    assertThat(
            characterRepository.readSelectedPreseededActorAssignmentReceipt(
                accountUuid, assigned.characterUuid(), expectedTarget, "f".repeat(64)))
        .isEmpty();

    jdbcTemplate.update(
        "UPDATE characters SET account_uuid = ? WHERE character_uuid = ?",
        secondAccountUuid,
        assigned.characterUuid());
    assertThat(
            characterRepository.readSelectedPreseededActorAssignmentReceipt(
                accountUuid,
                assigned.characterUuid(),
                expectedTarget,
                ownerEvidence.publishedOwnerProofDigest()))
        .isEmpty();
    jdbcTemplate.update(
        "UPDATE characters SET account_uuid = ? WHERE character_uuid = ?",
        accountUuid,
        assigned.characterUuid());
    jdbcTemplate.update(
        "UPDATE characters SET actor_identity_status = 'QUARANTINED', "
            + "actor_identity_quarantine_reason = 'OWNER_PROVENANCE_MISSING' "
            + "WHERE character_uuid = ?",
        assigned.characterUuid());
    assertThat(
            characterRepository.readSelectedPreseededActorAssignmentReceipt(
                accountUuid,
                assigned.characterUuid(),
                expectedTarget,
                ownerEvidence.publishedOwnerProofDigest()))
        .isEmpty();
  }

  @Test
  void sameAssignmentUuidConflictsForChangedAccountScopeOrPayloadWithoutReturningActor() {
    PreseededActorAssignmentResult original =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");
    PreseededActorAssignmentResult changedAccount =
        assign(
            assignmentUuid,
            secondAccountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");
    PreseededActorAssignmentResult changedScope =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED,
            "Assigned Actor");
    PreseededActorAssignmentResult changedPayload =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Renamed Actor");

    assertThat(original.outcome()).isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
    assertConflictWithoutActorDisclosure(changedAccount);
    assertConflictWithoutActorDisclosure(changedScope);
    assertConflictWithoutActorDisclosure(changedPayload);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM characters WHERE actor_identity_status = 'OWNER_RESOLVED' "
                    + "AND tenant_uuid = ?",
                Integer.class,
                tenantUuid))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_preseeded_actor_assignment_operations "
                    + "WHERE assignment_uuid = ? AND status = 'ASSIGNED'",
                Integer.class,
                assignmentUuid))
        .isEqualTo(1);
  }

  @Test
  void separateAuthorizedAssignmentsCanCreateMultipleActorsEvenWithSameDisplayName() {
    PreseededActorAssignmentResult first =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");
    PreseededActorAssignmentResult second =
        assign(
            secondAssignmentUuid,
            secondAccountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");

    assertThat(first.outcome()).isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
    assertThat(second.outcome()).isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
    assertThat(second.characterUuid()).isNotEqualTo(first.characterUuid());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM characters WHERE tenant_uuid = ? "
                    + "AND playable_state_namespace_id = ? AND account_uuid = ? "
                    + "AND name = 'Assigned Actor' AND actor_identity_status = 'OWNER_RESOLVED'",
                Integer.class,
                tenantUuid,
                namespaceUuid,
                accountUuid))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM characters WHERE tenant_uuid = ? "
                    + "AND playable_state_namespace_id = ? AND account_uuid = ? "
                    + "AND name = 'Assigned Actor' AND actor_identity_status = 'OWNER_RESOLVED'",
                Integer.class,
                tenantUuid,
                namespaceUuid,
                secondAccountUuid))
        .isEqualTo(1);
  }

  @Test
  void runtimeProjectionUpgradeRetainsAssignedReceiptWithoutHistoricalBackfill() throws Exception {
    var scope = PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
    var assigned = assign(assignmentUuid, accountUuid, 4L, scope, "Assigned Actor");
    var request = assignmentRequest(evidence(assignmentUuid, accountUuid, 4L, scope));
    var selector =
        new PreseededActorAssignmentReceiptRequest(
            assignmentUuid,
            accountUuid,
            assigned.characterUuid(),
            assigned.intentDigest(),
            request.expectedTarget());
    var originalReceipt =
        characterRepository.readPreseededActorAssignmentReceipt(selector).orElseThrow();
    String sourceSchema = jdbcTemplate.queryForObject("SELECT current_schema()", String.class);
    assertThat(sourceSchema).matches("[a-zA-Z_][a-zA-Z0-9_]*");
    String schema = "rp_" + UUID.randomUUID().toString().replace("-", "");
    migrationFlyway(schema).target(MigrationVersion.fromVersion("1021")).load().migrate();
    // Retained-state fixture: copy actual owner-produced rows into the prior schema. This is
    // historical migration input, never projection allocation or new-target authority.
    try (Connection connection = connectToSchema(schema)) {
      connection.setAutoCommit(false);
      var retained = DSL.using(connection, SQLDialect.POSTGRES);
      for (var table :
          List.of(
              Map.entry("entity_tenant_identities", "canonical_tenant_uuid"),
              Map.entry("entity_playable_state_namespace_scopes", "tenant_uuid"),
              Map.entry("characters", "tenant_uuid"),
              Map.entry("entity_preseeded_actor_assignment_operations", "tenant_uuid"))) {
        String columns =
            retained
                .fetchSingle(
                    "SELECT string_agg(quote_ident(column_name), ',' ORDER BY ordinal_position) "
                        + "FROM information_schema.columns WHERE table_schema = current_schema() "
                        + "AND table_name = ?",
                    table.getKey())
                .get(0, String.class);
        retained.execute(
            "INSERT INTO "
                + table.getKey()
                + " ("
                + columns
                + ") SELECT "
                + columns
                + " FROM \""
                + sourceSchema
                + "\"."
                + table.getKey()
                + " WHERE "
                + table.getValue()
                + " = ?",
            tenantUuid);
      }
      connection.commit();
    }
    String retainedAssignment;
    try (Connection connection = connectToSchema(schema)) {
      retainedAssignment =
          DSL.using(connection, SQLDialect.POSTGRES)
              .fetchSingle(
                  "SELECT to_jsonb(a)::text AS image FROM entity_preseeded_actor_assignment_operations a WHERE assignment_uuid = ?",
                  assignmentUuid)
              .get("image", String.class);
    }
    var originalHistory = appliedMigrationHistory(schema);
    migrationFlyway(schema).load().migrate();
    assertThat(appliedMigrationHistory(schema).subList(0, originalHistory.size()))
        .containsExactlyElementsOf(originalHistory);
    try (Connection connection = connectToSchema(schema)) {
      var dsl = DSL.using(connection, SQLDialect.POSTGRES);
      assertThat(
              dsl.fetchSingle(
                      "SELECT (to_jsonb(a) - 'fixture_source_bytes' - 'fixture_owner_proof_digest' - 'original_grant_digest' - 'original_grant_valid_before_epoch_millis')::text AS image FROM entity_preseeded_actor_assignment_operations a WHERE assignment_uuid = ?",
                      assignmentUuid)
                  .get("image", String.class))
          .isEqualTo(retainedAssignment);
      var restarted = new CharacterRepository(dsl);
      assertThat(restarted.readPreseededActorAssignmentReceipt(selector)).contains(originalReceipt);
      assertThat(restarted.readPreseededActorRuntimeReference(selector)).isEmpty();
      assertThat(restarted.readPreseededActorRuntimeReference(selector)).isEmpty();
      assertThat(
              dsl.fetchSingle(
                      "SELECT count(*) AS count FROM entity_preseeded_actor_runtime_projections")
                  .get("count", Long.class))
          .isZero();
    }
  }

  @Test
  void runtimeProjectionSurvivesLostReplyRepositoryRestartAndRejectsChangedSelectors()
      throws Exception {
    // Controlled owner evidence exercises real PostgreSQL storage; this is not production
    // authority.
    var scope = PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
    var target = evidence(assignmentUuid, accountUuid, 4L, scope);
    var request = assignmentRequest(target);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_preseeded_actor_runtime_projections WHERE tenant_uuid = ?",
                Integer.class,
                tenantUuid))
        .isZero();
    var assigned = assign(assignmentUuid, accountUuid, 4L, scope, "Assigned Actor");
    var selector =
        new PreseededActorAssignmentReceiptRequest(
            assignmentUuid,
            accountUuid,
            assigned.characterUuid(),
            assigned.intentDigest(),
            request.expectedTarget());
    var originalReceipt =
        characterRepository.readPreseededActorAssignmentReceipt(selector).orElseThrow();
    var original = characterRepository.readPreseededActorRuntimeReference(selector).orElseThrow();
    assertThat(original.runtimeEntityId().value()).isPositive();
    assertThat(original.projectionGeneration()).isEqualTo(1);
    assertThat(original.projectionFence()).isEqualTo(1);
    assertThat(original.assignmentReceipt()).isEqualTo(originalReceipt);
    // Lost assignment reply is recovered through exact replay without another allocation.
    assertThat(assign(assignmentUuid, accountUuid, 4L, scope, "Assigned Actor"))
        .isEqualTo(assigned);
    try (Connection connection =
        DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
      connection.setSchema(jdbcTemplate.queryForObject("SELECT current_schema()", String.class));
      var restarted = new CharacterRepository(DSL.using(connection, SQLDialect.POSTGRES));
      assertThat(restarted.readPreseededActorRuntimeReference(selector)).contains(original);
    }
    assertThat(
            characterRepository.readPreseededActorRuntimeReference(
                new PreseededActorAssignmentReceiptRequest(
                    UUID.randomUUID(),
                    accountUuid,
                    assigned.characterUuid(),
                    assigned.intentDigest(),
                    request.expectedTarget())))
        .isEmpty();
    var t = request.expectedTarget();
    var replacement =
        new PreseededActorAssignmentExpectedTarget(
            t.canonicalTenantUuid(),
            t.realmUuid(),
            t.worldSlug(),
            t.realmSlug(),
            "replacement-instance",
            t.catalogRevision(),
            t.canonicalVersionUuid(),
            t.frozenPolicyDigest(),
            t.playableStateNamespaceId(),
            t.publishedReleaseBundleRef(),
            t.playableStateScope());
    assertThat(
            characterRepository.readPreseededActorRuntimeReference(
                new PreseededActorAssignmentReceiptRequest(
                    assignmentUuid,
                    accountUuid,
                    assigned.characterUuid(),
                    assigned.intentDigest(),
                    replacement)))
        .isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_preseeded_actor_runtime_projections WHERE tenant_uuid = ?",
                Integer.class,
                tenantUuid))
        .isEqualTo(1);
    assertThat(characterRepository.readPreseededActorAssignmentReceipt(selector))
        .contains(originalReceipt);
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "UPDATE entity_preseeded_actor_runtime_projections SET projection_fence = projection_fence + 1 WHERE assignment_uuid = ?",
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "DELETE FROM entity_preseeded_actor_runtime_projections WHERE assignment_uuid = ?",
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);
    // Stale durable character authority must invalidate the retained runtime projection read.
    jdbcTemplate.update(
        "UPDATE characters SET actor_identity_status = 'QUARANTINED', "
            + "actor_identity_quarantine_reason = 'runtime projection negative fixture' WHERE character_uuid = ?",
        assigned.characterUuid());
    assertThat(characterRepository.readPreseededActorRuntimeReference(selector)).isEmpty();
  }

  @Test
  void concurrentFreshAssignmentAllocationsAreUniqueAndDuplicateOperationsAllocateOnce()
      throws Exception {
    var scope = PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
    CountDownLatch ready = new CountDownLatch(4);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      List<Future<PreseededActorAssignmentResult>> futures = new ArrayList<>();
      // Two identical operations race, alongside two independent accounts in the same runtime.
      for (int index = 0; index < 4; index++) {
        UUID operation = index < 2 ? assignmentUuid : UUID.randomUUID();
        UUID account = index < 2 ? accountUuid : UUID.randomUUID();
        futures.add(
            executor.submit(() -> {
              ready.countDown();
              if (!start.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Runtime projection race did not start");
              }
              return assign(operation, account, 4L, scope, "Assigned Actor");
            }));
      }
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      var first = futures.get(0).get(20, TimeUnit.SECONDS);
      assertThat(futures.get(1).get(20, TimeUnit.SECONDS)).isEqualTo(first);
      for (int index = 2; index < 4; index++) {
        assertThat(futures.get(index).get(20, TimeUnit.SECONDS).outcome())
            .isEqualTo(PreseededActorAssignmentResult.Outcome.ASSIGNED);
      }
      var ids =
          jdbcTemplate.queryForList(
              "SELECT runtime_entity_id FROM entity_preseeded_actor_runtime_projections WHERE tenant_uuid = ?",
              Long.class,
              tenantUuid);
      assertThat(ids)
          .hasSize(3)
          .doesNotHaveDuplicates()
          .allSatisfy(id -> assertThat(id).isPositive());
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void distinctConcurrentAssignmentsPersistOneWinnerAndOneReplayableConflict() throws Exception {
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<PreseededActorAssignmentResult> first =
          executor.submit(() -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) {
              throw new IllegalStateException("Assignment race did not start");
            }
            return assign(
                assignmentUuid,
                accountUuid,
                4L,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
                "Concurrent Actor");
          });
      Future<PreseededActorAssignmentResult> second =
          executor.submit(() -> {
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) {
              throw new IllegalStateException("Assignment race did not start");
            }
            return assign(
                secondAssignmentUuid,
                accountUuid,
                4L,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
                "Concurrent Actor");
          });

      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      List<PreseededActorAssignmentResult> results =
          List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
      PreseededActorAssignmentResult winner =
          results.stream()
              .filter(result -> result.outcome() == PreseededActorAssignmentResult.Outcome.ASSIGNED)
              .findFirst()
              .orElseThrow();
      PreseededActorAssignmentResult loser =
          results.stream()
              .filter(result ->
                  result.outcome() == PreseededActorAssignmentResult.Outcome.IDEMPOTENCY_CONFLICT)
              .findFirst()
              .orElseThrow();

      assertThat(winner.characterUuid()).isNotNull();
      assertThat(loser.characterUuid()).isNull();
      assertThat(
              assign(
                  loser.assignmentUuid(),
                  accountUuid,
                  4L,
                  PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
                  "Concurrent Actor"))
          .isEqualTo(loser);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM entity_preseeded_actor_assignment_operations "
                      + "WHERE assignment_uuid = ? AND status = 'IDEMPOTENCY_CONFLICT' "
                      + "AND character_uuid IS NULL "
                      + "AND completed_at IS NOT NULL",
                  Integer.class,
                  loser.assignmentUuid()))
          .isEqualTo(1);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM characters WHERE tenant_uuid = ? "
                      + "AND playable_state_namespace_id = ? AND account_uuid = ? "
                      + "AND actor_identity_status = 'OWNER_RESOLVED'",
                  Integer.class,
                  tenantUuid,
                  namespaceUuid,
                  accountUuid))
          .isEqualTo(1);
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void conflictingNamespaceScopeProofRollsBackGuardAndDoesNotPromoteOrAllocateActor() {
    jdbcTemplate.update(
        "INSERT INTO entity_playable_state_namespace_scopes "
            + "(tenant_uuid, playable_state_namespace_id, playable_state_scope) "
            + "VALUES (?, ?, ?)",
        tenantUuid,
        namespaceUuid,
        PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED.name());

    assertThatThrownBy(() ->
            assign(
                assignmentUuid,
                accountUuid,
                4L,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
                "Assigned Actor"))
        .isInstanceOf(RuntimeException.class);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM characters WHERE tenant_uuid = ?", Integer.class, tenantUuid))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM entity_preseeded_actor_assignment_operations "
                    + "WHERE assignment_uuid = ?",
                Integer.class,
                assignmentUuid))
        .isZero();
  }

  @Test
  void assignmentReplayAndOwnerMappingsRejectDeleteAndTruncate() {
    PreseededActorAssignmentResult assigned =
        assign(
            assignmentUuid,
            accountUuid,
            4L,
            PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
            "Assigned Actor");

    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "DELETE FROM entity_preseeded_actor_assignment_operations "
                    + "WHERE assignment_uuid = ?",
                assignmentUuid))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() ->
            jdbcTemplate.update(
                "DELETE FROM entity_tenant_identities WHERE canonical_tenant_uuid = ?", tenantUuid))
        .isInstanceOf(DataAccessException.class);

    assertThatThrownBy(() ->
            jdbcTemplate.execute(
                "TRUNCATE TABLE entity_preseeded_actor_assignment_operations CASCADE"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() -> jdbcTemplate.execute("TRUNCATE TABLE entity_tenant_identities"))
        .isInstanceOf(DataAccessException.class);

    assertThat(
            assign(
                assignmentUuid,
                accountUuid,
                4L,
                PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED,
                "Assigned Actor"))
        .isEqualTo(assigned);
  }

  private PreseededActorAssignmentResult assign(
      UUID operationUuid,
      UUID actorAccountUuid,
      long catalogRevision,
      PlayableStateScope scope,
      String displayName) {
    PreseededActorAssignmentOwnerEvidence target =
        evidence(operationUuid, actorAccountUuid, catalogRevision, scope);
    PreseededActorAssignmentRequest request = assignmentRequest(target, displayName);
    return characterRepository.assignPreseededActor(
        request,
        target,
        accountIdentity(operationUuid, actorAccountUuid),
        request.mutationIntentDigest());
  }

  private void assertEmptyCanonicalRosterCreatedTenantMapping(
      DSLContext isolatedDsl, PreseededActorAssignmentOwnerEvidence owner, String schema) {
    UUID gameInstanceUuid = UUID.randomUUID();
    CanonicalGameplayRosterTarget target =
        new CanonicalGameplayRosterTarget(
            owner.canonicalTenantUuid(),
            owner.realmUuid(),
            owner.worldSlug(),
            owner.realmSlug(),
            gameInstanceUuid,
            owner.catalogRevision(),
            1L,
            1L,
            owner.canonicalVersionUuid(),
            owner.frozenPolicyDigest(),
            owner.publishedReleaseBundleRef(),
            "5".repeat(64),
            owner.publishedOwnerProofDigest(),
            owner.playableStateNamespaceId(),
            owner.playableStateScope(),
            CanonicalGameplayRosterEntryPolicy.PRESEEDED_ONLY);
    UUID requestUuid = UUID.randomUUID();
    CanonicalGameplayRosterReadRequest request =
        new CanonicalGameplayRosterReadRequest(
            requestUuid,
            owner.canonicalAccountUuid(),
            target,
            new CanonicalGameplayRosterExecutionContext(
                owner.canonicalAccountUuid(),
                target.tenantUuid(),
                target.playableStateNamespaceId(),
                target.gameInstanceUuid(),
                null,
                UUID.randomUUID(),
                target.realmUuid(),
                requestUuid,
                target.playableStateScope()));
    var ownerDataSource = dataSource(schema);
    var ownerDsl =
        DSL.using(
            new org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy(
                ownerDataSource),
            SQLDialect.POSTGRES);
    var ownerTransaction =
        new TransactionTemplate(
            new org.springframework.jdbc.datasource.DataSourceTransactionManager(ownerDataSource));
    var snapshot =
        ownerTransaction.execute(ignored ->
            new CharacterRepository(ownerDsl)
                .captureCanonicalGameplayRosterSnapshot(
                    request,
                    new CanonicalGameplayRosterOwnerEvidence(
                        requestUuid, owner.canonicalAccountUuid(), target, Instant.now())));
    assertThat(snapshot.actors()).isEmpty();
    Long mappedTenantRowId =
        isolatedDsl
            .fetchSingle(
                "SELECT entity_tenant_row_id FROM entity_tenant_identities "
                    + "WHERE canonical_tenant_uuid = ?",
                owner.canonicalTenantUuid())
            .get(0, Long.class);
    assertThat(mappedTenantRowId).isEqualTo(1L);
  }

  private PreseededActorAssignmentRequest assignmentRequest(
      PreseededActorAssignmentOwnerEvidence target) {
    return assignmentRequest(target, "Assigned Actor");
  }

  private PreseededActorAssignmentRequest assignmentRequest(
      PreseededActorAssignmentOwnerEvidence target, String displayName) {
    return new PreseededActorAssignmentRequest(
        target.assignmentUuid(),
        target.canonicalAccountUuid(),
        new PreseededActorCorePayload(PreseededActorCorePayload.ActorKind.PLAYER, displayName),
        new PreseededActorAssignmentExpectedTarget(
            target.canonicalTenantUuid(),
            target.realmUuid(),
            target.worldSlug(),
            target.realmSlug(),
            "game-instance",
            target.catalogRevision(),
            target.canonicalVersionUuid(),
            target.frozenPolicyDigest(),
            target.playableStateNamespaceId(),
            target.publishedReleaseBundleRef(),
            target.playableStateScope()));
  }

  private static PreseededActorAssignmentOwnerEvidence withPublishedReleaseBundleRef(
      PreseededActorAssignmentOwnerEvidence evidence, String releaseRef) {
    return new PreseededActorAssignmentOwnerEvidence(
        evidence.assignmentUuid(),
        evidence.canonicalAccountUuid(),
        evidence.eligibility(),
        evidence.eligibilityEvaluatedAt(),
        evidence.membershipAuthorityGeneration(),
        evidence.eligibilityEvidenceDigest(),
        evidence.canonicalTenantUuid(),
        evidence.realmUuid(),
        evidence.worldSlug(),
        evidence.realmSlug(),
        "game-instance",
        evidence.catalogRevision(),
        evidence.canonicalVersionUuid(),
        evidence.frozenPolicyDigest(),
        evidence.playableStateNamespaceId(),
        evidence.playableStateScope(),
        evidence.entryPolicy(),
        evidence.accountPurpose(),
        evidence.accountCurrentness(),
        evidence.accountAuthoritySnapshotDigest(),
        evidence.publishedOwnerProofDigest(),
        releaseRef);
  }

  private PreseededActorAssignmentOwnerEvidence evidence(
      UUID operationUuid, UUID actorAccountUuid, long catalogRevision, PlayableStateScope scope) {
    return evidence(
        operationUuid,
        actorAccountUuid,
        catalogRevision,
        scope,
        UUID.fromString("17000000-0000-4000-8000-000000000017"));
  }

  private PreseededActorAssignmentOwnerEvidence evidence(
      UUID operationUuid,
      UUID actorAccountUuid,
      long catalogRevision,
      PlayableStateScope scope,
      UUID canonicalVersionUuid) {
    return new PreseededActorAssignmentOwnerEvidence(
        operationUuid,
        actorAccountUuid,
        PreseededActorAssignmentOwnerEvidence.Eligibility.ELIGIBLE,
        Instant.parse("2026-10-04T00:00:00Z"),
        9L,
        "1".repeat(64),
        tenantUuid,
        realmUuid,
        "world",
        "realm",
        "game-instance",
        catalogRevision,
        canonicalVersionUuid,
        "2".repeat(64),
        namespaceUuid,
        scope,
        PreseededActorAssignmentOwnerEvidence.PublishedEntryPolicy.PRESEEDED_ONLY,
        PreseededActorAssignmentOwnerEvidence.AccountPurpose.PRESEEDED_ACTOR_STAGING,
        PreseededActorAssignmentOwnerEvidence.AccountCurrentness.CURRENT_AT_REVALIDATION,
        "3".repeat(64),
        "4".repeat(64),
        "release-bundle/test");
  }

  private RuntimeAccountIdentityEvidence accountIdentity(UUID requestUuid, UUID actorAccountUuid) {
    return new RuntimeAccountIdentityEvidence(
        1,
        "dev",
        requestUuid,
        actorAccountUuid,
        actorAccountUuid.equals(accountUuid) ? 23L : 24L,
        "ACCOUNT_DATABASE_INSERT");
  }

  private void assertConflictWithoutActorDisclosure(PreseededActorAssignmentResult result) {
    assertThat(result.outcome())
        .isEqualTo(PreseededActorAssignmentResult.Outcome.IDEMPOTENCY_CONFLICT);
    assertThat(result.characterUuid()).isNull();
  }

  private FluentConfiguration migrationFlyway(String schema) {
    assertThat(("flyway_schema_history_" + schema + "_s_idx").length()).isLessThanOrEqualTo(63);
    FluentConfiguration configuration =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .schemas(schema)
            .defaultSchema(schema)
            .locations("classpath:db/migration", "classpath:db/migration/saga")
            .table("flyway_schema_history_" + schema)
            .outOfOrder(false)
            .placeholders(Map.of("serviceSchema", schema));
    configuration
        .getConfigurationExtension(PostgreSQLConfigurationExtension.class)
        .setTransactionalLock(false);
    return configuration;
  }

  private DriverManagerDataSource dataSource(String schemaName) {
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName(postgres.getDriverClassName());
    String baseUrl = postgres.getJdbcUrl();
    dataSource.setUrl(
        schemaName == null
            ? baseUrl
            : baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + schemaName);
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    return dataSource;
  }

  private List<AppliedMigration> appliedMigrationHistory(String schema) throws SQLException {
    List<AppliedMigration> migrations = new ArrayList<>();
    try (Connection connection = connectToSchema(schema);
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT installed_rank, version, script, checksum, success FROM flyway_schema_history_"
                    + schema
                    + " WHERE version IS NOT NULL ORDER BY installed_rank")) {
      while (rows.next()) {
        migrations.add(
            new AppliedMigration(
                rows.getInt(1),
                rows.getString(2),
                rows.getString(3),
                rows.getObject(4, Integer.class),
                rows.getBoolean(5)));
      }
    }
    return migrations;
  }

  private record AppliedMigration(
      int installedRank, String version, String script, Integer checksum, boolean success) {}

  private Connection connectToSchema(String schema) throws SQLException {
    Connection connection =
        DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    try (Statement statement = connection.createStatement()) {
      statement.execute("SET search_path TO " + schema);
      return connection;
    } catch (SQLException failure) {
      connection.close();
      throw failure;
    }
  }
}
