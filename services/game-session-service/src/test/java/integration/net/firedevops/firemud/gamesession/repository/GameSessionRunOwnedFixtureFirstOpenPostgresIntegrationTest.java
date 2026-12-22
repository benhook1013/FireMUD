package integration.net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidence;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidenceTestFixture;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionWorldProof;
import net.firedevops.firemud.gamesession.dto.StartSessionRequest;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerTestFixtures;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionIntentRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository.CanonicalInitialAdmissionReconciliationRequiredException;
import net.firedevops.firemud.gamesession.repository.FixtureBindingOpenBoundaryProbe;
import net.firedevops.firemud.gamesession.repository.GameInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalAdmissionPointerRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalInstanceLaunchRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalInstanceLaunchRepository.FixtureCanonicalInstanceLaunch;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalRealmCatalogRepository;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerEventRepository;
import net.firedevops.firemud.gamesession.repository.RunOwnedFixtureRuntimeCompletionRepository;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.awaitility.Awaitility;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL proof for the run-owned fixture first OPEN through the Game Session intent, attempt,
 * fixture runtime completion and pointer owners. The World hold identity and ACTIVE proof are
 * controlled test inputs; this does not claim a genuine World or Account producer.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class GameSessionRunOwnedFixtureFirstOpenPostgresIntegrationTest {
  private static final String NAMESPACE =
      RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE;
  private static final long SOURCE_GAME_ROW_ID = 919L;
  private static final String SOURCE_GAME_TENANT_KEY = "919";
  private static final long GAME_TEMPLATE_ID = 301L;
  private static final long OWNER_ACCOUNT_ID = 401L;
  private static final long ACTIVE_EPOCH = 2L;
  private static final String MIGRATION_LOCATION =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @BeforeAll
  static void awaitPostgresJdbcReady() {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(postgres);
  }

  @Test
  void commitsFixtureFirstOpenThroughExactOwnersWithoutAccountProtection() {
    Fixture f = fixture();
    var open = openFixture(f, true);
    var completion = open.completion();
    var request = open.request();
    var worldProof = open.worldProof();
    // A failed stop before World termination can restore the previously completed runtime.
    var instances = new GameInstanceRepository(f.dsl);
    f.transactions.executeWithoutResult(status -> {
      var running = instances.findById(open.runtimeInstanceId()).orElseThrow();
      assertThat(running.getStatus()).isEqualTo("RUNNING");
      running.setStatus("STOPPING");
      assertThat(instances.save(running).getRowVersion())
          .isEqualTo(completion.completedRunningRowVersion() + 1);
    });
    f.transactions.executeWithoutResult(status -> {
      var stopping = instances.findById(open.runtimeInstanceId()).orElseThrow();
      assertThat(stopping.getStatus()).isEqualTo("STOPPING");
      stopping.setStatus("RUNNING");
      assertThat(instances.save(stopping).getRowVersion())
          .isEqualTo(completion.completedRunningRowVersion() + 2);
    });
    assertThat(runtimeStatus(f, open.runtimeTenantId(), open.runtimeInstanceId()))
        .isEqualTo("RUNNING");
    assertThat(replayCompletion(f, request, worldProof)).isEqualTo(completion);
  }

  @Test
  void fixtureBindingBoundaryAcceptsTheCommittedOwnerSnapshot() {
    Fixture f = fixture();
    var open = openFixture(f, false);
    var target =
        new CanonicalPlayerRouteReadService(NAMESPACE, f.catalogs, f.admissions, f.launches)
            .readCurrentTarget(open.tenantId());
    assertThat(target.admissionPointerSnapshotDigest())
        .isEqualTo(open.snapshot().admissionPointerSnapshotDigest());
    f.transactions.executeWithoutResult(
        status -> FixtureBindingOpenBoundaryProbe.requireCurrent(f.dsl, target));
    assertThat(
            f.admissions.readCurrentOpenSnapshotForRealm(
                NAMESPACE, open.tenantId(), open.realmId()))
        .isEqualTo(open.snapshot());
  }

  @Test
  void fixtureBindingBoundaryWaitsOnRealmAdvisoryHeldByExactOpenReplay() throws Exception {
    Fixture f = fixture();
    var open = openFixture(f, false);
    var target =
        new CanonicalPlayerRouteReadService(NAMESPACE, f.catalogs, f.admissions, f.launches)
            .readCurrentTarget(open.tenantId());
    var waiter = new AtomicReference<CompletableFuture<String>>();
    try (var publisherConnection = f.dataSource.getConnection();
        var executor = Executors.newSingleThreadExecutor()) {
      // The dedicated session preserves the repository-owned transaction and scopes both bounds.
      var publicationDsl = DSL.using(publisherConnection, SQLDialect.POSTGRES);
      publicationDsl.execute("SET lock_timeout = '15s'");
      publicationDsl.execute("SET statement_timeout = '20s'");
      int publisherPid =
          publicationDsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      var publisher =
          FixtureBindingOpenBoundaryProbe.preparePublisher(f.dsl, publicationDsl, target);
      f.transactions.executeWithoutResult(status -> {
        // Real exact OPEN replay holds the realm advisory lock while the publisher waits.
        assertThat(f.admissions.commitFixture(open.request(), open.worldProof())).isFalse();
        int holderPid = f.dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
        waiter.set(CompletableFuture.supplyAsync(publisher, executor));
        Awaitility.await()
            .pollInSameThread()
            .atMost(Duration.ofSeconds(8))
            .until(() ->
                Boolean.TRUE.equals(
                    f.dsl
                        .fetchSingle(
                            "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE pid = ? "
                                + "AND locktype = 'advisory' AND NOT granted) "
                                + "AND ? = ANY(pg_blocking_pids(?))",
                            publisherPid,
                            holderPid,
                            publisherPid)
                        .get(0, Boolean.class)));
        assertThat(waiter.get().isDone()).isFalse();
      });
      assertThat(waiter.get().get(20, TimeUnit.SECONDS)).isEqualTo("PROVISIONAL");
    }
    assertThat(
            f.admissions.readCurrentOpenSnapshotForRealm(
                NAMESPACE, open.tenantId(), open.realmId()))
        .isEqualTo(open.snapshot());
  }

  @Test
  void retainsExactFixtureCompletionAcrossBindingSourceMigration() {
    // This separate schema pins the predecessor predicate and upgrades over the same owner rows.
    Fixture f = fixture("1073");
    var open = openFixture(f, false);
    var completion = open.completion();
    var snapshot = open.snapshot();
    var request = open.request();
    var worldProof = open.worldProof();
    String requestId = request.initialAdmissionRequestId();
    long completedVersion = completion.completedRunningRowVersion();
    String pointerSnapshotDigest = snapshot.admissionPointerSnapshotDigest();
    assertThat(hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion, 0L))
        .isTrue();
    // An older candidate runtime cannot use a completion from its future. Only the supplied
    // composite changes here; retained runtime/completion/pointer evidence is not rewritten.
    assertThat(
            hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion - 1, 0L))
        .isFalse();
    assertThat(hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion, 1L))
        .isFalse();

    // The runtime mutation guard permits a monotonic row-version advance without changing the
    // RUNNING identity. Completion remains historical provenance, not an equality fence.
    f.transactions.executeWithoutResult(status ->
        assertThat(
                f.dsl.execute(
                    "UPDATE game_instances SET row_version = row_version + 1 "
                        + "WHERE tenant_id = ? AND id = ? AND status = 'RUNNING' "
                        + "AND row_version = ?",
                    open.runtimeTenantId(),
                    open.runtimeInstanceId(),
                    completedVersion))
            .isEqualTo(1));
    assertThat(runtimeStatus(f, open.runtimeTenantId(), open.runtimeInstanceId()))
        .isEqualTo("RUNNING");
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT row_version FROM game_instances WHERE tenant_id = ? AND id = ?",
                    open.runtimeTenantId(),
                    open.runtimeInstanceId())
                .get(0, Long.class))
        .isEqualTo(completedVersion + 1);
    assertThat(
            hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion + 1, 0L))
        .isFalse();
    CanonicalGameplayIssuerTestFixtures.migrateSchema(
        f.dataSource, f.schema, MIGRATION_LOCATION, "1074");
    assertThat(replayCompletion(f, request, worldProof)).isEqualTo(completion);
    assertThat(
            f.admissions.readCurrentOpenSnapshotForRealm(
                NAMESPACE, open.tenantId(), open.realmId()))
        .isEqualTo(snapshot);
    var exactTarget =
        new CanonicalPlayerRouteReadService(NAMESPACE, f.catalogs, f.admissions, f.launches)
            .readCurrentTarget(open.tenantId());
    assertThat(FixtureBindingOpenBoundaryProbe.preparePublisher(f.dsl, exactTarget).get())
        .isEqualTo("PROVISIONAL");
    // The installed floor is inclusive and still rejects a completion from the candidate's future.
    assertThat(hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion, 0L))
        .isTrue();
    assertThat(
            hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion - 1, 0L))
        .isFalse();
    assertThat(
            hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion + 1, 0L))
        .isTrue();
    assertThat(
            hasFixtureBindingSource(f, requestId, pointerSnapshotDigest, completedVersion + 1, 1L))
        .isFalse();
  }

  /**
   * Calls the installed predicate with a complete owner-derived target, without inserting a
   * binding.
   */
  private static boolean hasFixtureBindingSource(
      Fixture f,
      String requestId,
      String pointerSnapshotDigest,
      long runtimeRowVersion,
      long pointerVersionOffset) {
    return f.dsl
        .fetchSingle(
            """
            SELECT gs_has_current_run_owned_fixture_binding_source(
                jsonb_populate_record(NULL::game_session_canonical_binding_transition,
                    jsonb_build_object(
                        'admission_target_namespace', attempt.target_namespace,
                        'admission_target_tenant_slug', catalog.tenant_slug,
                        'admission_target_tenant_id', attempt.canonical_tenant_id,
                        'admission_target_world_slug', attempt.world_slug,
                        'admission_target_world_display_name', catalog.source_world_display_name,
                        'admission_target_realm_id', attempt.realm_id,
                        'admission_target_realm_slug', catalog.realm_slug,
                        'admission_target_realm_display_name', catalog.realm_display_name,
                        'admission_target_game_session_tenant_id', attempt.game_session_tenant_id,
                        'admission_target_game_instance_id', attempt.game_instance_id,
                        'admission_target_playable_state_namespace_id', attempt.playable_state_namespace_id,
                        'admission_target_playable_state_scope', attempt.playable_state_scope,
                        'admission_target_canonical_game_instance_id', attempt.canonical_game_instance_id,
                        'admission_target_canonical_version_id', attempt.canonical_version_id,
                        'admission_target_runtime_version_id', attempt.runtime_version_id,
                        'admission_target_catalog_revision', attempt.expected_catalog_revision,
                        'admission_target_pointer_version', attempt.pointer_version + CAST(? AS bigint),
                        'admission_target_pointer_snapshot_digest', CAST(? AS text),
                        'admission_target_active_world_epoch', attempt.active_lifecycle_epoch,
                        'admission_target_initial_admission_request_id', attempt.initial_admission_request_id,
                        'admission_target_initial_admission_request_digest', attempt.request_digest,
                        'admission_target_origin_kind', attempt.origin_kind,
                        'admission_target_expected_prior_pointer_version', attempt.expected_prior_pointer_version,
                        'admission_target_hold_id', attempt.hold_id,
                        'admission_target_hold_fence', attempt.hold_fence,
                        'admission_target_hold_binding_digest', attempt.hold_binding_digest,
                        'admission_target_audit_event_id', attempt.audit_event_id,
                        'admission_target_owner_proof_digest', attempt.commit_proof_digest,
                        'admission_target_owner_proof_outcome', attempt.status,
                        'admission_target_positive_durable_abort', false,
                        'admission_target_terminal_at', attempt.terminal_at,
                        'admission_target_character_creation_policy', pointer.character_creation_policy)),
                launch,
                jsonb_populate_record(NULL::game_instances,
                    to_jsonb(runtime) || jsonb_build_object('row_version', CAST(? AS bigint))))
              FROM game_session_canonical_initial_admission_attempt attempt
              JOIN game_session_run_owned_fixture_runtime_completion completion
                ON completion.target_namespace = attempt.target_namespace
               AND completion.initial_admission_request_id = attempt.initial_admission_request_id
              JOIN gameplay_admission_pointer pointer ON pointer.id = attempt.pointer_id
              JOIN game_session_canonical_instance_launch launch
                ON launch.target_namespace = completion.target_namespace
               AND launch.game_instance_uuid = completion.canonical_game_instance_id
              JOIN game_instances runtime
                ON runtime.tenant_id = completion.game_session_tenant_id
               AND runtime.id = completion.game_instance_id
              JOIN game_session_canonical_realm_catalog catalog
                ON catalog.target_namespace = attempt.target_namespace
               AND catalog.canonical_tenant_id = attempt.canonical_tenant_id
               AND catalog.realm_id = attempt.realm_id
             WHERE attempt.target_namespace = ? AND attempt.initial_admission_request_id = ?
            """,
            pointerVersionOffset,
            pointerSnapshotDigest,
            runtimeRowVersion,
            NAMESPACE,
            requestId)
        .get(0, boolean.class);
  }

  @Test
  void retainsFixtureDrainAndCleanupEvidence() {
    openFixture(fixture(), true, true);
  }

  private static OpenFixture openFixture(Fixture f, boolean checkCurrentGuards) {
    return openFixture(f, checkCurrentGuards, false);
  }

  private static OpenFixture openFixture(
      Fixture f, boolean checkCurrentGuards, boolean checkDrain) {
    AuthoredWorldSourceEvidence source = source();
    RunOwnedInitialAdmissionLaunchEvidence evidence = launchEvidence(source);
    UUID fixtureOperationId = UUID.fromString(evidence.fixtureCapability().operationId());
    // The fixed fixture launch owner must establish the intake and tenant
    // association from the verified source on this fresh schema.
    FixtureCanonicalInstanceLaunch launch =
        f.instanceLaunches.createVerifiedFixtureStartingLaunch(evidence);
    var catalog = launch.catalog().snapshot();
    assertThat(catalog.sourceIntakeReceipt().source()).isEqualTo(source);
    assertThat(launch.catalog().association().sourceEvidence())
        .isEqualTo(evidence.creationEvidence());
    var association =
        f.launches
            .readForInitialAdmission(
                NAMESPACE, catalog.tenantId(), catalog.realmId(), launch.gameInstanceUuid())
            .orElseThrow()
            .association();
    assertThat(association.isRunOwnedFixture()).isTrue();
    String provenance = evidence.fixturePolicySeal().evidenceDigest();
    assertThat(association.attestationDigest()).isEqualTo(provenance);

    String requestId = "run-owned-fixture-" + fixtureOperationId;
    UUID canonicalVersionId = association.canonicalVersionId();
    String requestDigest =
        CanonicalInitialAdmissionRequest.computeRequestDigest(
            NAMESPACE,
            catalog.tenantId(),
            catalog.worldSlug(),
            catalog.realmId(),
            catalog.playableStateNamespaceId(),
            catalog.stateScope(),
            launch.gameInstanceUuid(),
            canonicalVersionId,
            ACTIVE_EPOCH,
            catalog.catalogRevision(),
            CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER,
            null,
            requestId);
    var holdRequest =
        new WorldCanonicalInitialAdmissionHold.Request(
            NAMESPACE,
            catalog.tenantId(),
            catalog.worldSlug(),
            catalog.realmId(),
            catalog.playableStateNamespaceId(),
            catalog.stateScope(),
            launch.gameInstanceUuid(),
            canonicalVersionId,
            ACTIVE_EPOCH,
            requestId,
            requestDigest,
            WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin.NO_PRIOR_POINTER,
            catalog.catalogRevision(),
            null);
    var lifecycleRequest =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            uuid(1201),
            NAMESPACE,
            catalog.tenantId(),
            catalog.worldSlug(),
            launch.gameInstanceUuid(),
            catalog.playableStateNamespaceId(),
            catalog.stateScope(),
            true,
            association.controlPlaneRequestId(),
            canonicalVersionId,
            association.descriptor().requestDigest(),
            association.descriptor().resultDigest(),
            association.attestationDigest());

    var intent =
        f.transactions.execute(
            status -> f.intents.reserveFixtureStarting(holdRequest, lifecycleRequest));
    assertThat(intent.sourceBinding().releaseAttestationDigest()).isEqualTo(provenance);
    var intentReplay =
        f.transactions.execute(
            status -> f.intents.reserveFixtureStarting(holdRequest, lifecycleRequest));
    assertThat(intentReplay.holdRequest().canonicalRequestBytes())
        .isEqualTo(intent.holdRequest().canonicalRequestBytes());
    assertThat(intentReplay.lifecycleRequest().canonicalBytes())
        .isEqualTo(lifecycleRequest.canonicalBytes());
    assertThat(intentReplay.sourceBinding()).isEqualTo(intent.sourceBinding());
    if (checkCurrentGuards) {
      assertThatThrownBy(() ->
              f.transactions.execute(
                  status -> f.intents.reserveHumanStarting(holdRequest, lifecycleRequest)))
          .isInstanceOf(IllegalStateException.class);
    }

    var hold =
        new WorldCanonicalInitialAdmissionHold.HoldIdentity(holdRequest, uuid(1301), uuid(1302));
    var attached =
        f.transactions.execute(status -> f.intents.attachFixtureStarting(holdRequest, hold));
    var attachReplay =
        f.transactions.execute(status -> f.intents.attachFixtureStarting(holdRequest, hold));
    assertThat(attachReplay.holdIdentity().canonicalBytes())
        .isEqualTo(attached.holdIdentity().canonicalBytes());

    var fenceInstances = new GameInstanceRepository(f.dsl);
    assertThat(
            flag(
                f,
                () -> {
                  fenceInstances
                      .findByTenantIdAndGameInstanceIdForUpdate(
                          association.gameSessionTenantId(), launch.gameInstanceId())
                      .orElseThrow();
                  return fenceInstances.hasPendingRunOwnedFixtureAdmission(
                      association.gameSessionTenantId(), launch.gameInstanceId());
                }))
        .isTrue();

    CanonicalInitialAdmissionRequest request = request(hold);
    CanonicalInitialAdmissionWorldProof worldProof = worldProof(request);
    assertThat(flag(f, () -> f.admissions.reserveFixtureStarting(request))).isTrue();
    assertThat(flag(f, () -> f.admissions.reserveFixtureStarting(request))).isFalse();
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT account_protection_id, fixture_provenance_digest, status,"
                        + " hold_binding_digest FROM"
                        + " game_session_canonical_initial_admission_attempt WHERE target_namespace"
                        + " = ? AND initial_admission_request_id = ?",
                    NAMESPACE,
                    requestId)
                .intoMap())
        .containsEntry("account_protection_id", null)
        .containsEntry("fixture_provenance_digest", provenance)
        .containsEntry("hold_binding_digest", hold.holdBindingDigest())
        .containsEntry("status", "PENDING");

    if (checkCurrentGuards) {
      // A raw STARTING -> RUNNING update without the retained fixture completion is refused.
      assertThatThrownBy(() ->
              f.transactions.executeWithoutResult(status ->
                  f.dsl.execute(
                      "UPDATE game_instances SET status = 'RUNNING', "
                          + "row_version = row_version + 1 WHERE tenant_id = ? AND id = ?",
                      association.gameSessionTenantId(),
                      launch.gameInstanceId())))
          .hasStackTraceContaining("requires its exact retained runtime completion");
      assertThat(runtimeStatus(f, association.gameSessionTenantId(), launch.gameInstanceId()))
          .isEqualTo("STARTING");
    }

    var completion =
        f.transactions.execute(status -> {
          String schema = f.dsl.fetchSingle("SELECT current_schema()").get(0, String.class);
          String role = "runtime_writer_" + UUID.randomUUID().toString().replace("-", "");
          f.dsl.execute("CREATE ROLE {0} NOLOGIN", DSL.name(role));
          f.dsl.execute("GRANT USAGE ON SCHEMA {0} TO {1}", DSL.name(schema), DSL.name(role));
          f.dsl.execute(
              "GRANT SELECT ON ALL TABLES IN SCHEMA {0} TO {1}", DSL.name(schema), DSL.name(role));
          f.dsl.execute(
              "GRANT UPDATE ON game_session_run_owned_fixture_runtime_completion,"
                  + " game_session_canonical_initial_admission_attempt,"
                  + " game_session_canonical_instance_launch, game_session_tenant_scope_reservation TO {0}",
              DSL.name(role));
          f.dsl.execute(
              "GRANT INSERT ON game_session_run_owned_fixture_runtime_completion TO {0}",
              DSL.name(role));
          f.dsl.execute(
              "GRANT UPDATE (status, row_version) ON game_instances TO {0}", DSL.name(role));
          f.dsl.execute("SET LOCAL ROLE {0}", DSL.name(role));
          assertThat(
                  f.dsl
                      .fetchSingle(
                          "SELECT has_any_column_privilege("
                              + "'game_session_canonical_binding_transition', 'UPDATE'),"
                              + " has_function_privilege("
                              + "'reject_runtime_row_mutation_during_lease_bound_binding()',"
                              + " 'EXECUTE')")
                      .intoArray())
              .containsExactly(false, false);
          return f.completions.complete(request, worldProof);
        });
    assertThat(completion.capturedStartingRowVersion()).isZero();
    assertThat(completion.completedRunningRowVersion()).isEqualTo(1L);
    assertThat(completion.fixtureProvenanceDigest()).isEqualTo(provenance);
    assertThat(replayCompletion(f, request, worldProof)).isEqualTo(completion);
    assertThat(runtimeStatus(f, association.gameSessionTenantId(), launch.gameInstanceId()))
        .isEqualTo("RUNNING");

    if (checkCurrentGuards) {
      assertThatThrownBy(() ->
              f.transactions.executeWithoutResult(status -> {
                // Simulate a writer that omits the final state change. The test trigger
                // leaves production guards enabled and reports one matched row to the writer.
                f.dsl.execute(
                    """
                    CREATE FUNCTION keep_test_fixture_intent_attached()
                    RETURNS TRIGGER LANGUAGE plpgsql AS $$
                    BEGIN
                      RETURN OLD;
                    END;
                    $$
                    """);
                f.dsl.execute(
                    """
                    CREATE TRIGGER zz_test_keep_fixture_intent_attached
                    BEFORE UPDATE ON game_session_canonical_initial_admission_intent
                    FOR EACH ROW WHEN (NEW.state = 'TERMINAL')
                    EXECUTE FUNCTION keep_test_fixture_intent_attached()
                    """);
                assertThat(f.admissions.commitFixture(request, worldProof)).isTrue();
              }))
          .hasStackTraceContaining("lacks matching atomic pointer/audit or fenced abort evidence");
      assertThat(f.admissions.read(NAMESPACE, requestId).orElseThrow().outcome())
          .isEqualTo(CanonicalInitialAdmissionOwnerProof.Outcome.PENDING);
      assertThat(f.dsl.fetchCount(DSL.table(DSL.name("gameplay_admission_pointer")))).isZero();
    }

    assertThat(flag(f, () -> f.admissions.commitFixture(request, worldProof))).isTrue();
    assertThat(flag(f, () -> f.admissions.commitFixture(request, worldProof))).isFalse();
    assertThat(flag(f, () -> f.admissions.reserveFixtureStarting(request))).isFalse();
    assertThat(replayCompletion(f, request, worldProof)).isEqualTo(completion);

    CanonicalInitialAdmissionOwnerProof proof =
        f.admissions.read(NAMESPACE, requestId).orElseThrow();
    assertThat(proof.outcome()).isEqualTo(CanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED);
    Record attempt =
        f.dsl.fetchSingle(
            "SELECT * FROM game_session_canonical_initial_admission_attempt "
                + "WHERE target_namespace = ? AND initial_admission_request_id = ?",
            NAMESPACE,
            requestId);
    assertThat(attempt.get("status", String.class)).isEqualTo("COMMITTED");
    assertThat(attempt.get("fixture_provenance_digest", String.class)).isEqualTo(provenance);
    assertThat(attempt.get("account_protection_evidence_bytes", byte[].class)).isNull();
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT state FROM game_session_canonical_initial_admission_intent "
                        + "WHERE target_namespace = ? AND initial_admission_request_id = ?",
                    NAMESPACE,
                    requestId)
                .get(0, String.class))
        .isEqualTo("TERMINAL");
    assertThat(
            f.dsl.fetchCount(
                DSL.table(DSL.name("gameplay_admission_pointer")),
                DSL.field(DSL.name("admission_state")).eq("OPEN")))
        .isEqualTo(1);

    var snapshot =
        f.admissions.readCurrentOpenSnapshotForRealm(
            NAMESPACE, catalog.tenantId(), catalog.realmId());
    assertThat(snapshot.ownerProof()).isEqualTo(proof);
    var routes =
        new CanonicalPlayerRouteReadService(NAMESPACE, f.catalogs, f.admissions, f.launches);
    var targets = routes.readVisiblePublicProductionTargets();
    assertThat(targets).hasSize(1);
    assertThat(targets.get(0).realmId()).isEqualTo(catalog.realmId());
    assertThat(targets.get(0).initialAdmissionRequestId()).isEqualTo(requestId);
    assertThat(targets.get(0).activeWorldEpoch()).isEqualTo(ACTIVE_EPOCH);

    if (checkDrain) {
      // A failed stop before World termination can restore the previously completed runtime.
      var instances = new GameInstanceRepository(f.dsl);
      f.transactions.executeWithoutResult(status -> {
        var running = instances.findById(launch.gameInstanceId()).orElseThrow();
        assertThat(running.getStatus()).isEqualTo("RUNNING");
        running.setStatus("STOPPING");
        assertThat(instances.save(running).getRowVersion())
            .isEqualTo(completion.completedRunningRowVersion() + 1);
      });
      f.transactions.executeWithoutResult(status -> {
        var stopping = instances.findById(launch.gameInstanceId()).orElseThrow();
        assertThat(stopping.getStatus()).isEqualTo("STOPPING");
        stopping.setStatus("RUNNING");
        assertThat(instances.save(stopping).getRowVersion())
            .isEqualTo(completion.completedRunningRowVersion() + 2);
      });
      assertThat(runtimeStatus(f, association.gameSessionTenantId(), launch.gameInstanceId()))
          .isEqualTo("RUNNING");
      assertThat(replayCompletion(f, request, worldProof)).isEqualTo(completion);

      String terminationRequestId = "fixture-termination";
      long runningVersion = completion.completedRunningRowVersion() + 2;
      long pointerVersion = targets.getFirst().pointerVersion();
      String beginDrain = "SELECT gs_begin_run_owned_fixture_draining(?, ?, ?, ?, ?, ?, ?, ?)";
      String readDrain = "SELECT gs_read_run_owned_fixture_draining(?, ?, ?, ?, ?, ?, ?, ?)";
      assertThatThrownBy(() ->
              f.dsl.fetchSingle(
                  beginDrain,
                  NAMESPACE,
                  catalog.tenantId(),
                  catalog.realmId(),
                  launch.gameInstanceUuid(),
                  ACTIVE_EPOCH,
                  runningVersion - 1,
                  pointerVersion,
                  terminationRequestId))
          .hasStackTraceContaining("exact completed RUNNING and OPEN compare-and-set");
      assertThatThrownBy(() ->
              f.dsl.fetchSingle(
                  beginDrain,
                  NAMESPACE,
                  catalog.tenantId(),
                  catalog.realmId(),
                  uuid(1401),
                  ACTIVE_EPOCH,
                  runningVersion,
                  pointerVersion,
                  terminationRequestId))
          .isInstanceOf(org.jooq.exception.DataAccessException.class);
      assertThatThrownBy(() ->
              f.dsl.fetchSingle(
                  beginDrain,
                  "other-namespace",
                  catalog.tenantId(),
                  catalog.realmId(),
                  launch.gameInstanceUuid(),
                  ACTIVE_EPOCH,
                  runningVersion,
                  pointerVersion,
                  terminationRequestId))
          .isInstanceOf(org.jooq.exception.DataAccessException.class);
      assertThatThrownBy(() ->
              f.dsl.execute("UPDATE gameplay_admission_pointer SET representation_version = 4"))
          .hasStackTraceContaining("Canonical OPEN pointer is immutable");

      Object[] exactDrain = {
        NAMESPACE,
        catalog.tenantId(),
        catalog.realmId(),
        launch.gameInstanceUuid(),
        ACTIVE_EPOCH,
        runningVersion,
        pointerVersion,
        terminationRequestId
      };
      f.transactions.executeWithoutResult(status -> {
        assertThat(f.dsl.fetchSingle(beginDrain, exactDrain).get(0, Boolean.class)).isTrue();
        assertThat(f.dsl.fetchSingle(readDrain, exactDrain).get(0, byte[].class)).isNull();
      });
      assertThat(runtimeStatus(f, association.gameSessionTenantId(), launch.gameInstanceId()))
          .isEqualTo("STOPPING");
      assertThat(f.dsl.fetchSingle(beginDrain, exactDrain).get(0, Boolean.class)).isFalse();
      byte[] receipt = f.dsl.fetchSingle(readDrain, exactDrain).get(0, byte[].class);
      assertThat(receipt)
          .isEqualTo(
              f.dsl
                  .fetchSingle(
                      """
                      SELECT convert_to(jsonb_build_object(
                          'schema','firemud.game-session-run-owned-fixture-draining/v1',
                          'namespace',?::varchar,'canonicalTenantId',?::uuid,
                          'canonicalGameInstanceId',?::uuid,'gameSessionTenantId',?::bigint,
                          'gameSessionGameInstanceId',?::bigint,'terminationRequestId',?::varchar,
                          'status','STOPPING','worldLifecycleEpoch',?::bigint,
                          'fixtureProvenanceDigest',?::varchar)::text,'UTF8')
                      """,
                      NAMESPACE,
                      catalog.tenantId(),
                      launch.gameInstanceUuid(),
                      association.gameSessionTenantId(),
                      launch.gameInstanceId(),
                      terminationRequestId,
                      ACTIVE_EPOCH,
                      provenance)
                  .get(0, byte[].class));
      assertThat(f.dsl.fetchSingle(readDrain, exactDrain).get(0, byte[].class)).isEqualTo(receipt);
      assertThatThrownBy(() ->
              f.dsl.fetchSingle(
                  beginDrain,
                  NAMESPACE,
                  catalog.tenantId(),
                  catalog.realmId(),
                  launch.gameInstanceUuid(),
                  ACTIVE_EPOCH,
                  runningVersion,
                  pointerVersion,
                  "second-termination"))
          .hasStackTraceContaining("conflicts with the retained operation");
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE game_instances SET status = 'RUNNING', row_version = row_version + 1 "
                      + "WHERE tenant_id = ? AND id = ?",
                  association.gameSessionTenantId(),
                  launch.gameInstanceId()))
          .hasStackTraceContaining("Frozen fixture drain cannot be changed or compensated");
      assertThat(f.dsl.fetchSingle("SELECT * FROM gameplay_admission_pointer").intoMap())
          .containsEntry("admission_state", "CLOSED")
          .containsEntry("pointer_version", pointerVersion + 1)
          .containsEntry("playable_state_namespace_id", catalog.playableStateNamespaceId())
          .containsEntry("game_instance_id", null)
          .containsEntry("canonical_game_instance_id", null);
      assertThat(routes.matchesCurrentTarget(targets.getFirst())).isFalse();
      assertThatThrownBy(() ->
              f.transactions.execute(status -> f.admissions.lockExactCurrentOpenSnapshot(snapshot)))
          .isInstanceOf(CanonicalInitialAdmissionReconciliationRequiredException.class);
      assertThat(f.admissions.read(NAMESPACE, requestId).orElseThrow()).isEqualTo(proof);
      byte[] worldSnapshot =
          f.dsl
              .fetchSingle(
                  """
                  WITH catalog AS (
                      SELECT catalog_epoch,catalog_digest FROM game_session_runtime_family_catalog_epoch
                      ORDER BY catalog_epoch DESC LIMIT 1
                  ), families AS (
                      SELECT jsonb_agg(jsonb_build_object('familyId',id,'catalogSourceId','gs-sql',
                          'replacementClass',CASE id WHEN 'game_instances' THEN 'S3' ELSE 'S1' END,
                          'cleanupContract',jsonb_build_object(
                              'operation','gs-cleanup-run-owned-first-open/v1',
                              'requestIdentity','world-runtime-termination-snapshot/v1',
                              'acknowledgement','gs-run-owned-first-open-cleanup-ack/v1',
                              'retention','gs-run-owned-first-open-retain-namespace-and-history/v1'))) AS entries
                      FROM unnest(ARRAY['game_instances','game_session_canonical_realm_catalog',
                          'gameplay_admission_pointer','gameplay_tenant_shared_playable_state_namespace']) id
                  )
                  SELECT convert_to(jsonb_build_object(
                      'schema','firemud.world-fixture-termination-owner-snapshot/v1',
                      'namespace',?::text,'canonicalTenantId',?::uuid,'canonicalGameInstanceId',?::uuid,
                      'playableStateNamespaceId',?::uuid,'playableStateScope','SHARED',
                      'lifecycleEpoch',?::bigint,'terminationRequestId',?::text,'registryRevision',1,
                      'artifactDigest',?::text,'requiredOwners',jsonb_build_array(jsonb_build_object(
                          'ownerId','game-session-service','containerKind','APPLICATION',
                          'workloadName','game-session-service','containerName','game-session-service',
                          'catalogSources',jsonb_build_array(jsonb_build_object('sourceId','gs-sql',
                              'contract','game-session-runtime-family-catalog/v1',
                              'epoch',catalog_epoch::text,'digest',catalog_digest)),'families',entries)))::text,'UTF8')
                  FROM catalog CROSS JOIN families
                  """,
                  NAMESPACE,
                  catalog.tenantId(),
                  launch.gameInstanceUuid(),
                  catalog.playableStateNamespaceId(),
                  ACTIVE_EPOCH + 1,
                  terminationRequestId,
                  "sha256:" + "d".repeat(64))
              .get(0, byte[].class);
      String acknowledgeCleanup =
          "SELECT gs_ack_run_owned_first_open_cleanup(?::varchar,?::uuid,?::bytea)";
      String readCleanup =
          "SELECT gs_read_run_owned_first_open_cleanup_ack(?::varchar,?::uuid,?::bytea)";
      Object[] cleanup = {NAMESPACE, launch.gameInstanceUuid(), worldSnapshot};
      assertThatThrownBy(() ->
              f.dsl.fetchSingle(
                  acknowledgeCleanup,
                  NAMESPACE,
                  launch.gameInstanceUuid(),
                  "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
          .hasStackTraceContaining("World termination snapshot conflicts");
      f.transactions.executeWithoutResult(status -> {
        assertThat(f.dsl.fetchSingle(acknowledgeCleanup, cleanup).get(0, Boolean.class)).isTrue();
        assertThat(f.dsl.fetchSingle(readCleanup, cleanup).get(0, byte[].class)).isNull();
      });
      byte[] cleanupReceipt = f.dsl.fetchSingle(readCleanup, cleanup).get(0, byte[].class);
      assertThat(cleanupReceipt).isNotEmpty();
      assertThat(f.dsl.fetchSingle(acknowledgeCleanup, cleanup).get(0, Boolean.class)).isFalse();
      assertThat(f.dsl.fetchSingle(readCleanup, cleanup).get(0, byte[].class))
          .isEqualTo(cleanupReceipt);
    }

    return new OpenFixture(
        request,
        worldProof,
        completion,
        snapshot,
        association.gameSessionTenantId(),
        launch.gameInstanceId(),
        catalog.tenantId(),
        catalog.realmId());
  }

  @Test
  void refusesOrdinaryScriptPinWhileFixtureIsStartingWithoutChangingRowOrRecordingReceipt() {
    Fixture f = fixture();
    var launch = f.instanceLaunches.createVerifiedFixtureStartingLaunch(launchEvidence(source()));
    var catalog = launch.catalog().snapshot();
    var association =
        f.launches
            .readForInitialAdmission(
                NAMESPACE, catalog.tenantId(), catalog.realmId(), launch.gameInstanceUuid())
            .orElseThrow()
            .association();
    long tenantId = association.gameSessionTenantId();
    long instanceId = launch.gameInstanceId();
    String rowQuery =
        "SELECT status, row_version, script_patch_version, script_pin_epoch "
            + "FROM game_instances WHERE tenant_id = ? AND id = ?";
    var before = f.dsl.fetchSingle(rowQuery, tenantId, instanceId).intoMap();
    assertThat(before).containsEntry("status", "STARTING").containsEntry("row_version", 0L);

    String requestId = "pin-during-fixture-start";
    var refused =
        new GameInstanceRepository(f.dsl)
            .applyScriptPin(
                tenantId,
                instanceId,
                "SET",
                "fixture-script-patch",
                requestId,
                "fixture-test-operator",
                "test ordinary script pin",
                "EXPECT_UNPINNED",
                null,
                association.descriptor().versionId());
    assertThat(refused.errorCode()).isEqualTo("SCRIPT_PIN_FIXTURE_STARTING");
    assertThat(refused.controlPlaneRequestId()).isEqualTo(requestId);
    assertThat(refused.resultingScriptPatchVersion()).isNull();
    assertThat(refused.resultingScriptPinEpoch()).isNull();
    assertThat(f.dsl.fetchSingle(rowQuery, tenantId, instanceId).intoMap()).isEqualTo(before);
    assertThat(
            f.dsl.fetchExists(
                DSL.selectOne()
                    .from(DSL.table(DSL.name("script_pin_operation")))
                    .where(
                        DSL.field(DSL.name("control_plane_request_id"), String.class)
                            .eq(requestId))))
        .isFalse();
  }

  private static boolean flag(Fixture f, java.util.function.Supplier<Boolean> owner) {
    Boolean result = f.transactions.execute(status -> owner.get());
    return Boolean.TRUE.equals(result);
  }

  private static RunOwnedFixtureRuntimeCompletionRepository.Completion replayCompletion(
      Fixture f,
      CanonicalInitialAdmissionRequest request,
      CanonicalInitialAdmissionWorldProof worldProof) {
    return f.transactions.execute(status -> f.completions.complete(request, worldProof));
  }

  private static String runtimeStatus(Fixture f, long tenantId, long gameInstanceId) {
    return f.dsl
        .fetchSingle(
            "SELECT status FROM game_instances WHERE tenant_id = ? AND id = ?",
            tenantId,
            gameInstanceId)
        .get(0, String.class);
  }

  private static CanonicalInitialAdmissionRequest request(
      WorldCanonicalInitialAdmissionHold.HoldIdentity hold) {
    var world = hold.request();
    return new CanonicalInitialAdmissionRequest(
        world.targetNamespace(),
        world.canonicalTenantId(),
        world.worldSlug(),
        world.realmId(),
        world.playableStateNamespaceId(),
        world.playableStateScope(),
        world.canonicalGameInstanceId(),
        world.canonicalVersionId(),
        world.activeLifecycleEpoch(),
        world.expectedCatalogRevision(),
        CanonicalInitialAdmissionRequest.OriginKind.valueOf(world.initialAdmissionOrigin().name()),
        world.expectedPriorPointerVersion(),
        world.initialAdmissionRequestId(),
        world.initialAdmissionRequestDigest(),
        hold.holdId(),
        hold.holdFence(),
        hold.holdBindingDigest());
  }

  /** Controlled World verifier output; no genuine World service is claimed by this test. */
  private static CanonicalInitialAdmissionWorldProof worldProof(
      CanonicalInitialAdmissionRequest request) {
    return new CanonicalInitialAdmissionWorldProof(
        request.initialAdmissionRequestId(),
        request.requestDigest(),
        request.targetNamespace(),
        request.canonicalTenantId(),
        request.worldSlug(),
        request.realmId(),
        request.playableStateNamespaceId(),
        request.playableStateScope(),
        request.canonicalGameInstanceId(),
        request.canonicalVersionId(),
        "ACTIVE",
        request.activeLifecycleEpoch(),
        request.originKind(),
        request.expectedCatalogRevision(),
        request.expectedPriorPointerVersion(),
        request.holdId(),
        request.holdFence(),
        request.holdBindingDigest());
  }

  private static AuthoredWorldSourceEvidence source() {
    UUID canonicalTenantId = uuid(1001);
    UUID registrationRequestId =
        UUID.fromString(RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId());
    UUID sourceOperationId = uuid(1002);
    String tenantSlug = "run-owned-fixture-tenant";
    String worldSlug = RunOwnedInitialAdmissionFixtureWireCodec.WORLD_SLUG;
    String displayName = RunOwnedInitialAdmissionFixtureWireCodec.WORLD_DISPLAY_NAME;
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            NAMESPACE,
            registrationRequestId,
            canonicalTenantId,
            tenantSlug,
            worldSlug,
            displayName);
    String evidenceDigest =
        AuthoredWorldSourceDigest.evidenceDigest(
            NAMESPACE,
            registrationRequestId,
            sourceOperationId,
            requestDigest,
            canonicalTenantId,
            tenantSlug,
            worldSlug,
            displayName,
            SOURCE_GAME_ROW_ID,
            SOURCE_GAME_TENANT_KEY,
            "NEW_GAME_ROW");
    return new AuthoredWorldSourceEvidence(
        1,
        NAMESPACE,
        registrationRequestId,
        sourceOperationId,
        requestDigest,
        canonicalTenantId,
        tenantSlug,
        worldSlug,
        displayName,
        SOURCE_GAME_ROW_ID,
        SOURCE_GAME_TENANT_KEY,
        "NEW_GAME_ROW",
        evidenceDigest);
  }

  private static RunOwnedInitialAdmissionLaunchEvidence launchEvidence(
      AuthoredWorldSourceEvidence source) {
    StartSessionRequest controlledCapabilityInput =
        new StartSessionRequest(
            Long.parseLong(source.sourceGameTenantKey()),
            GAME_TEMPLATE_ID,
            RunOwnedInitialAdmissionLaunchEvidenceTestFixture.operationId(),
            OWNER_ACCOUNT_ID);
    return RunOwnedInitialAdmissionLaunchEvidenceTestFixture.create(
        controlledCapabilityInput, source);
  }

  private static UUID uuid(int value) {
    return UUID.fromString(String.format("%08d-1111-4111-8111-111111111111", value));
  }

  private static Fixture fixture() {
    return fixture(null);
  }

  private static Fixture fixture(String migrationTarget) {
    String schema = "gs_fixture_first_open_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName("org.postgresql.Driver");
    dataSource.setUrl(postgres.getJdbcUrl());
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    dataSource.setSchema(schema);
    CanonicalGameplayIssuerTestFixtures.migrateSchema(
        dataSource, schema, MIGRATION_LOCATION, migrationTarget);

    DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    DSLContext dsl =
        DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    var catalogs =
        new GameSessionCanonicalRealmCatalogRepository(dsl, transactionManager, NAMESPACE);
    var launches = new CanonicalGameInstanceLaunchAssociationRepository(dsl, NAMESPACE);
    var pointers =
        new GameSessionCanonicalAdmissionPointerRepository(
            dsl, catalogs, new GameplayAdmissionPointerEventRepository(dsl));
    return new Fixture(
        dataSource,
        schema,
        dsl,
        transactions,
        catalogs,
        new GameSessionCanonicalInstanceLaunchRepository(
            dsl, transactionManager, NAMESPACE, catalogs),
        launches,
        new CanonicalInitialAdmissionIntentRepository(dsl, catalogs, launches),
        new CanonicalInitialAdmissionRepository(dsl, catalogs, pointers),
        new RunOwnedFixtureRuntimeCompletionRepository(dsl, launches));
  }

  private record OpenFixture(
      CanonicalInitialAdmissionRequest request,
      CanonicalInitialAdmissionWorldProof worldProof,
      RunOwnedFixtureRuntimeCompletionRepository.Completion completion,
      CanonicalInitialAdmissionRepository.CurrentOpenSnapshot snapshot,
      long runtimeTenantId,
      long runtimeInstanceId,
      UUID tenantId,
      UUID realmId) {}

  private record Fixture(
      DriverManagerDataSource dataSource,
      String schema,
      DSLContext dsl,
      TransactionTemplate transactions,
      GameSessionCanonicalRealmCatalogRepository catalogs,
      GameSessionCanonicalInstanceLaunchRepository instanceLaunches,
      CanonicalGameInstanceLaunchAssociationRepository launches,
      CanonicalInitialAdmissionIntentRepository intents,
      CanonicalInitialAdmissionRepository admissions,
      RunOwnedFixtureRuntimeCompletionRepository completions) {}
}
