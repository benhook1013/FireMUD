package net.firedevops.firemud.worldmanagement.tenant;

import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.HISTORY;
import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.migration;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.util.JsonFormat;
import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.AffectedUnit;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.Owner;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateEvidence;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationBinding;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionBinding;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.v1.WorldDesignMutationRevision;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.tenant.WorldDesignPublicationFenceEvidence.OwnerBinding;
import net.firedevops.firemud.worldmanagement.v1.EntityTemplateReferenceType;
import net.firedevops.firemud.worldmanagement.v1.GenerationRuleDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.RegionDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.RoomDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.RoomExitDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignAggregateType;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignMutationOperation;
import net.firedevops.firemud.worldmanagement.v1.WorldDesignScopeType;
import net.firedevops.firemud.worldmanagement.v1.WorldEntitySpawnBindingDesignMutation;
import net.firedevops.firemud.worldmanagement.v1.ZoneDesignMutation;
import org.jooq.ConnectionProvider;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/** Historical schema-1 associations for V1/V2 preparations; foreign authority is stipulated. */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class WorldV1PreparationHistoryPostgresIntegrationTest {
  private static final String NAMESPACE = "world-v1-history";
  private static final long GAME_DESIGN_VERSION = 42L;

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @ParameterizedTest
  @CsvSource({"false", "true"})
  @org.junit.jupiter.api.Timeout(120)
  void frozenHistoryDeadlineAndCancellationReleaseActualPostgresQueryWithoutRuntimeWrites(
      boolean explicitCancellation) throws Exception {
    String schema = "world_frozen_deadline_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    migration(source, schema, "1025").migrate();
    var sql = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var write = new TransactionTemplate(new DataSourceTransactionManager(source));
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    // Retain a genuine guarded graph at its supported predecessor, then exercise today's reader
    // against today's schema. No forged frozen row or new publication authority is introduced.
    var history = frozenHistory(sql, write);
    migration(source, schema, null).migrate();
    var request = history.frozen().request().freeze();
    var queries = originalQueries(sql, true);
    queries.putAll(
        originalQueries(
            sql,
            List.of(
                "world_private_fresh_operation",
                "world_private_instance_association",
                "world_private_fresh_terminal",
                "world_private_fresh_execution_manifest")));
    var before = rows(sql, queries);
    assertThat(sql.fetchCount(DSL.table("world_instance"))).isZero();
    assertThat(sql.fetchCount(DSL.table("world_private_fresh_operation"))).isZero();

    try (var pool = new HikariDataSource();
        var blocker = source.getConnection();
        var callers = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        var timer = Executors.newSingleThreadScheduledExecutor()) {
      pool.setJdbcUrl(postgres.getJdbcUrl());
      pool.setUsername(postgres.getUsername());
      pool.setPassword(postgres.getPassword());
      pool.setSchema(schema);
      pool.setMinimumIdle(0);
      pool.setMaximumPoolSize(1);
      int backend;
      try (var connection = pool.getConnection()) {
        backend =
            DSL.using(connection).fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      }
      var pooled = DSL.using(pool, SQLDialect.POSTGRES);
      var delegate = pooled.configuration().connectionProvider();
      var fence =
          new WorldDesignPublicationFenceRepository(
              pooled, new WorldAuthoredSourceIntakeRepository(pooled));
      var topology = new WorldDraftTopologyCommitRepository(pooled, fence, new ObjectMapper());
      var digest =
          new net.firedevops.firemud.worldmanagement.service.impl.WorldDraftDesignDigestServiceImpl(
              new net.firedevops.firemud.worldmanagement.repository.RegionRepository(pooled),
              new net.firedevops.firemud.worldmanagement.repository.ZoneRepository(pooled),
              new net.firedevops.firemud.worldmanagement.repository.RoomRepository(pooled),
              new net.firedevops.firemud.worldmanagement.repository.RoomExitRepository(pooled),
              new net.firedevops.firemud.worldmanagement.repository.GenerationRuleRepository(
                  pooled),
              new net.firedevops.firemud.worldmanagement.repository
                  .WorldEntitySpawnBindingRepository(pooled));
      var reader =
          new WorldCanonicalFrozenTopologyRepository(
              pooled, new WorldAuthoredGraphSnapshotRepository(pooled), topology, digest);
      assertThat(reader.readCommitted(request).orElseThrow().resultBytes())
          .containsExactly(history.frozen().resultBytes());
      // The unbounded historical API above has returned its connection. Observe only this read.
      var readReleased = new CountDownLatch(1);
      var boundedDsl =
          DSL.using(
              pooled
                  .configuration()
                  .derive(
                      new ConnectionProvider() {
                        @Override
                        public java.sql.Connection acquire() {
                          return delegate.acquire();
                        }

                        @Override
                        public void release(java.sql.Connection connection) {
                          delegate.release(connection);
                          readReleased.countDown();
                        }
                      }));
      var boundedReader =
          new WorldCanonicalFrozenTopologyRepository(
              boundedDsl, new WorldAuthoredGraphSnapshotRepository(pooled), topology, digest);
      blocker.setAutoCommit(false);
      try (var lock = blocker.createStatement()) {
        lock.execute(
            "LOCK TABLE " + schema + ".world_canonical_frozen_topology IN ACCESS EXCLUSIVE MODE");
      }
      try (var context =
          explicitCancellation
              ? Context.current().withCancellation()
              : Context.current().withDeadlineAfter(3, TimeUnit.SECONDS, timer)) {
        var pending =
            callers.submit(() ->
                context.call(() ->
                    boundedReader.readCommitted(request, Deadline.after(30, TimeUnit.SECONDS))));
        try {
          var lockBudget = Deadline.after(2, TimeUnit.SECONDS);
          while (!"Lock"
              .equals(
                  sql.fetchSingle(
                          "SELECT wait_event_type FROM pg_stat_activity WHERE pid=?", backend)
                      .get(0, String.class))) {
            if (lockBudget.isExpired())
              throw new AssertionError(
                  "Frozen topology query never waited on the actual PostgreSQL lock");
            Thread.sleep(10);
          }
          if (explicitCancellation) context.cancel(null);
          assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
              .isInstanceOfSatisfying(
                  ExecutionException.class,
                  failure ->
                      assertThat(failure.getCause())
                          .isInstanceOfSatisfying(
                              StatusRuntimeException.class,
                              refusal -> {
                                if (explicitCancellation) {
                                  assertThat(refusal.getStatus().getCode())
                                      .isEqualTo(Status.Code.CANCELLED);
                                } else {
                                  assertThat(refusal.getStatus().getCode())
                                      .isIn(Status.Code.CANCELLED, Status.Code.DEADLINE_EXCEEDED);
                                }
                              }));
          // The table lock remains held. Returning the only pool connection proves the driver
          // stopped its blocked statement rather than merely abandoning the caller's future.
          assertThat(readReleased.await(5, TimeUnit.SECONDS)).isTrue();
          try (var reused = pool.getConnection()) {
            var probe = DSL.using(reused);
            assertThat(probe.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class))
                .isEqualTo(backend);
            assertThat(probe.fetchSingle("SELECT 1").get(0, Integer.class)).isEqualTo(1);
          }
        } finally {
          context.cancel(null);
          blocker.rollback();
        }
      }
      assertThat(
              reader
                  .readCommitted(request, Deadline.after(5, TimeUnit.SECONDS))
                  .orElseThrow()
                  .resultBytes())
          .containsExactly(history.frozen().resultBytes());
      assertThat(rows(sql, queries)).isEqualTo(before);
    }
  }

  /** Original V1025 evolved twelve-field carrier; no Account protection is invented. */
  @org.junit.jupiter.api.Test
  void unqualifiedFrozenHistoryCannotGainAccountOrderOrCompleteInventory() throws Exception {
    String schema = "world_unqualified_history_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    migration(source, schema, "1025").migrate();
    var sql = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    var write = new TransactionTemplate(new DataSourceTransactionManager(source));
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    var fixture = frozenHistory(sql, write);
    var queries =
        originalQueries(
            sql,
            List.of(
                "world_authored_source_intake",
                "world_authored_version_identity",
                "world_topology_draft_commit",
                "world_draft_graph_application",
                "world_draft_start_location_receipt",
                "world_canonical_frozen_topology",
                "world_design_publication_fence_owner",
                "world_design_publication_fence_attempt",
                "world_authored_topology_identity",
                "world_design_aggregate_epoch",
                "world_design_scope_epoch",
                "world_design_revision_ledger",
                "region",
                "zone",
                "room",
                "room_exit",
                "generation_rule",
                "world_entity_spawn_binding"));
    var before = rows(sql, queries);
    assertThat(before).hasSize(18);
    for (String table :
        List.of(
            "world_authored_source_intake",
            "world_authored_version_identity",
            "world_topology_draft_commit",
            "world_draft_graph_application",
            "world_draft_start_location_receipt",
            "world_canonical_frozen_topology",
            "world_design_publication_fence_owner",
            "world_design_publication_fence_attempt",
            "region",
            "zone",
            "room",
            "room_exit")) {
      assertThat(before.get(table)).as(table).isNotEmpty();
    }
    assertThat(before.get("generation_rule")).isEmpty();
    assertThat(before.get("world_entity_spawn_binding")).isEmpty();
    var priorHistory = history(sql);
    for (String target : new String[] {"1026", "1028", "1035", null}) {
      var upgrade = migration(source, schema, target);
      upgrade.migrate();
      upgrade.validate();
      assertThat(rows(sql, queries)).isEqualTo(before);
      assertThat(history(sql)).containsAll(priorHistory);
      priorHistory = history(sql);
      assertUnqualifiedFreeze(sql, fixture);
      if (target == null || !target.equals("1026")) {
        var account =
            isolatedPublicationAccountBinding(
                application(fixture.plan()).operation().accountBindingBytes(),
                fixture.selection(),
                fixture.attempt().request().publicationRequestId());
        assertThatThrownBy(() ->
                new WorldSelectedPublicationArtifactInventoryRepository(sql)
                    .readCommitted(fixture.attempt(), account))
            .isInstanceOf(WorldDesignPublicationFenceRepository.ConflictException.class)
            .hasMessage("Exact frozen World publication has no complete artifact inventory");
        assertThat(sql.fetchCount(DSL.table("world_selected_publication_artifact_inventory")))
            .isZero();
      }
      assertThat(rows(sql, queries)).isEqualTo(before);
    }
    var account =
        isolatedPublicationAccountBinding(
            application(fixture.plan()).operation().accountBindingBytes(),
            fixture.selection(),
            fixture.attempt().request().publicationRequestId());
    // A plausible distinct Account order supplied now is not the missing original order.
    // Keep all installed triggers enabled and attempt the forbidden late attachment directly.
    assertThatThrownBy(() ->
            write.executeWithoutResult(ignored ->
                sql.execute(
                    "INSERT INTO world_design_publication_account_binding "
                        + "(publication_fence,account_operation_id,account_fence_id,account_binding_bytes,account_binding_digest) "
                        + "VALUES (?,?,?,?,?)",
                    fixture.attempt().publicationFence(),
                    account.operationId(),
                    account.fenceId(),
                    account.canonicalBytes(),
                    DraftAuthorizationFenceBinding.digest(account.canonicalBytes()))))
        .isInstanceOf(DataAccessException.class);
    assertUnqualifiedFreeze(sql, fixture);
    assertThat(rows(sql, queries)).isEqualTo(before);
    assertThat(sql.fetchCount(DSL.table("world_design_publication_terminal"))).isZero();
    assertThat(sql.fetchCount(DSL.table("world_instance"))).isZero();
    assertThat(sql.fetchValue("SHOW session_replication_role", String.class)).isEqualTo("origin");
  }

  private static void assertUnqualifiedFreeze(DSLContext sql, FrozenHistoryFixture fixture) {
    assertThat(
            sql.fetchSingle(
                    "SELECT attempt_created_full_xid IS NULL FROM world_design_publication_fence_attempt")
                .get(0, Boolean.class))
        .isTrue();
    assertThat(sql.fetchCount(DSL.table("world_design_publication_account_binding"))).isZero();
    assertThat(
            sql.fetchSingle(
                "SELECT owner_freeze_phase,current_publication_fence FROM world_design_publication_fence_owner"))
        .satisfies(row -> {
          assertThat(row.get("owner_freeze_phase", String.class)).isEqualTo("FROZEN");
          assertThat(row.get("current_publication_fence", UUID.class))
              .isEqualTo(fixture.attempt().publicationFence());
        });
  }

  private static FrozenHistoryFixture frozenHistory(DSLContext sql, TransactionTemplate write)
      throws Exception {
    var intake = new WorldAuthoredSourceIntakeRepository(sql);
    Fixture f = fixture(sql, write, intake);
    var plan = historicalPlan(f);
    assertThat(plan.graph().freshGraphDeclaration()).isPresent();
    assertThat(plan.graph().freshGraphDeclaration().orElseThrow().inboundSourceClosure()).isEmpty();
    var mapper = new ObjectMapper();
    var fence = new WorldDesignPublicationFenceRepository(sql, intake);
    var topology = new WorldDraftTopologyCommitRepository(sql, fence, mapper);
    var app = application(plan);
    write.executeWithoutResult(ignored -> {
      assertThat(sql.fetchValue("SHOW session_replication_role", String.class)).isEqualTo("origin");
      var stored = topology.store(plan);
      var applied = WorldDraftGraphAppliedResult.create(app, stored.graphBytes());
      new WorldDraftStartLocationReceiptRepository(sql)
          .store(
              applied.startLocationReceipt().orElseThrow(), app.operation().accountBindingBytes());
      var operation = app.operation();
      sql.execute(
          "INSERT INTO world_draft_graph_application (operation_id,request_id,commit_id,authorization_fence_id,operation_bytes,account_binding_bytes,account_binding_digest,result_bytes,result_digest) VALUES (?,?,?,?,?,?,?,?,?)",
          operation.operationId(),
          operation.requestId(),
          operation.commitId(),
          operation.authorizationFenceId(),
          operation.canonicalBytes(),
          operation.accountBindingBytes(),
          operation.accountBindingDigest(),
          applied.canonicalBytes(),
          applied.digest());
    });
    var digestService =
        new net.firedevops.firemud.worldmanagement.service.impl.WorldDraftDesignDigestServiceImpl(
            new net.firedevops.firemud.worldmanagement.repository.RegionRepository(sql),
            new net.firedevops.firemud.worldmanagement.repository.ZoneRepository(sql),
            new net.firedevops.firemud.worldmanagement.repository.RoomRepository(sql),
            new net.firedevops.firemud.worldmanagement.repository.RoomExitRepository(sql),
            new net.firedevops.firemud.worldmanagement.repository.GenerationRuleRepository(sql),
            new net.firedevops.firemud.worldmanagement.repository.WorldEntitySpawnBindingRepository(
                sql));
    var owner = f.owner();
    String publication = "historical-freeze-" + UUID.randomUUID();
    var selection = publicationSelection(plan, publication, 1L);
    var freeze =
        new WorldDesignPublicationFenceEvidence(
            NAMESPACE,
            owner.canonicalTenantId(),
            owner.canonicalVersionId(),
            owner.versionIdentityOperationId(),
            GAME_DESIGN_VERSION,
            owner.intakeRequestId(),
            owner.intakeOperationId(),
            owner.intakeRequestDigest(),
            owner.sourceOperationId(),
            owner.sourceEvidenceDigest(),
            owner.intakeReceiptDigest(),
            publication,
            selection.digest().substring("sha256:".length()),
            1L,
            net.firedevops.firemud.common.publication.PublicationDigestRequestBinding.full(
                    owner.canonicalTenantId().toString(),
                    Long.toString(GAME_DESIGN_VERSION),
                    publication)
                .derivedWorkflowIdentity());
    var attempt =
        Objects.requireNonNull(
            write.execute(ignored ->
                fence.claimFreeze(
                    freeze,
                    () -> {
                      var digest =
                          digestService.getDraftDesignDigest(
                              Long.toString(f.intake().localTenantKey()),
                              Long.toString(f.version().localVersionKey()));
                      return new WorldDesignPublicationFenceEvidence.Checkpoint(
                          plan.binding().commitId().toString(), digest.contentDigest(), 3);
                    })));
    var tuples =
        plan.binding().affectedUnits(Owner.WORLD_MANAGEMENT).stream()
            .map(unit ->
                new WorldAuthoredGraphSnapshot.OwnedAffectedTuple(
                    unit.owner().name(),
                    unit.aggregateType(),
                    unit.aggregateId(),
                    unit.scopeType(),
                    unit.scopeId(),
                    unit.expectedEpoch()))
            .toList();
    var captureRequest =
        new WorldAuthoredGraphSnapshot.CaptureRequest(
            NAMESPACE,
            owner.canonicalTenantId(),
            owner.canonicalVersionId(),
            owner.intakeRequestId(),
            attempt.publicationFence(),
            publication,
            freeze.requestDigest(),
            1L,
            freeze.publishWorkflowId(),
            plan.binding().commitId().toString(),
            attempt.checkpoint().contentDigest(),
            3,
            tuples);
    var captures =
        new WorldCanonicalFrozenTopologyRepository(
            sql, new WorldAuthoredGraphSnapshotRepository(sql), topology, digestService);
    var frozen =
        Objects.requireNonNull(
            write.execute(ignored ->
                captures.capture(new WorldCanonicalFrozenTopology.Request(plan, captureRequest))));
    return new FrozenHistoryFixture(f, plan, selection, attempt, captures, frozen);
  }

  private record FrozenHistoryFixture(
      Fixture fixture,
      WorldDraftTopologyCommitPlan plan,
      AuthoredDraftPublishSelectionBinding selection,
      WorldDesignPublicationFenceEvidence.FrozenAttempt attempt,
      WorldCanonicalFrozenTopologyRepository captures,
      WorldCanonicalFrozenTopology frozen) {}

  private static AuthoredDraftPublishSelectionBinding publicationSelection(
      WorldDraftTopologyCommitPlan plan, String publicationRequest, long freezeEpoch) {
    var binding = plan.binding();
    var intent =
        new AuthoredDraftPublishSelectionBinding.PublishIntent(
            binding.target().canonicalTenantId(),
            binding.target().canonicalVersionId(),
            publicationRequest,
            Long.toString(freezeEpoch),
            "isolated-world-terminal-fixture",
            binding.requestId(),
            binding.commitId(),
            binding.digest());
    return AuthoredDraftPublishSelectionBinding.capture(
        intent,
        binding.target(),
        binding,
        new AuthoredDraftPublishSelectionBinding.VisibilityFence(
            binding.target(),
            binding.requestId(),
            binding.commitId(),
            binding.digest(),
            "[]",
            OffsetDateTime.parse("2026-01-01T00:00:00Z")));
  }

  private static AccountPublicationAuthorizationBinding isolatedPublicationAccountBinding(
      byte[] originalDraftAccountBinding,
      AuthoredDraftPublishSelectionBinding selection,
      String publicationRequestId) {
    var originalAccount = DraftAuthorizationFenceBinding.fromStored(originalDraftAccountBinding);
    String stableIdentity =
        selection.target().canonicalTenantId()
            + ":"
            + selection.target().canonicalVersionId()
            + ":"
            + publicationRequestId;
    // Fixture-only distinct Account order, retained before the first freeze; not producer proof.
    return new AccountPublicationAuthorizationBinding(
        UUID.nameUUIDFromBytes(
            (stableIdentity + "/account-operation").getBytes(StandardCharsets.UTF_8)),
        UUID.nameUUIDFromBytes(
            (stableIdentity + "/account-fence").getBytes(StandardCharsets.UTF_8)),
        new AccountPublicationAuthorizationBinding.PreallocationInput(
            originalAccount.actorAccountId(), selection),
        List.of(
            new DraftAuthorizationFenceBinding.SourceEvidence(
                DraftAuthorizationFenceBinding.SourceKind.ACCOUNT,
                originalAccount.actorAccountId().toString(),
                "1",
                "1",
                null,
                null,
                new byte[] {1})));
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static Map<String, String> originalQueries(DSLContext sql, boolean withSelector) {
    var tables =
        new ArrayList<>(
            List.of(
                "world_authored_source_intake",
                "world_authored_version_identity",
                "world_complete_launch_binding",
                "world_topology_draft_commit",
                "world_draft_graph_application",
                "world_draft_start_location_receipt",
                "world_canonical_frozen_topology",
                "world_instance",
                "world_canonical_instance_association",
                "region_instance",
                "zone_instance",
                "room_instance",
                "room_instance_exit",
                "world_canonical_instance_topology_identity",
                "world_canonical_instance_preparation"));
    if (withSelector) {
      tables.addAll(
          List.of(
              "world_canonical_preparation_start_location",
              "world_design_publication_fence_owner",
              "world_design_publication_fence_attempt",
              "world_design_publication_terminal"));
    }
    return originalQueries(sql, tables);
  }

  private static Map<String, String> originalQueries(DSLContext sql, List<String> tables) {
    var result = new LinkedHashMap<String, String>();
    for (String table : tables) {
      var columns =
          sql.fetch(
                  "SELECT column_name FROM information_schema.columns WHERE table_schema=current_schema() AND table_name=? ORDER BY ordinal_position",
                  table)
              .getValues(0, String.class);
      assertThat(columns).isNotEmpty();
      String fields =
          columns.stream()
              .map(column -> "r." + DSL.name(column))
              .collect(java.util.stream.Collectors.joining(","));
      result.put(
          table,
          "SELECT to_jsonb(projected)::text FROM (SELECT "
              + fields
              + ",r.xmin::text AS xmin FROM "
              + table
              + " r) projected ORDER BY to_jsonb(projected)::text");
    }
    return result;
  }

  private static Map<String, List<String>> rows(DSLContext sql, Map<String, String> queries) {
    var result = new LinkedHashMap<String, List<String>>();
    queries.forEach(
        (table, query) -> result.put(table, sql.fetch(query).getValues(0, String.class)));
    return result;
  }

  private static List<Map<String, Object>> history(DSLContext sql) {
    return sql.fetch("SELECT * FROM " + HISTORY + " ORDER BY installed_rank").intoMaps();
  }

  private static Fixture fixture(
      DSLContext dsl,
      TransactionTemplate write,
      WorldAuthoredSourceIntakeRepository intakeRepository) {
    UUID tenant = UUID.randomUUID();
    UUID registration = UUID.randomUUID();
    UUID operation = UUID.randomUUID();
    String suffix = UUID.randomUUID().toString().replace("-", "");
    String slug = "world-" + suffix;
    String tenantSlug = "tenant-" + suffix;
    String display = "Stipulated historical world";
    long row = 910071;
    String sourceTenant = "source-" + suffix.substring(0, 16);
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            NAMESPACE, registration, tenant, tenantSlug, slug, display);
    var source =
        new AuthoredWorldSourceEvidence(
            1,
            NAMESPACE,
            registration,
            operation,
            requestDigest,
            tenant,
            tenantSlug,
            slug,
            display,
            row,
            sourceTenant,
            "NEW_GAME_ROW",
            AuthoredWorldSourceDigest.evidenceDigest(
                NAMESPACE,
                registration,
                operation,
                requestDigest,
                tenant,
                tenantSlug,
                slug,
                display,
                row,
                sourceTenant,
                "NEW_GAME_ROW"));
    UUID request = UUID.randomUUID();
    var intake =
        Objects.requireNonNull(
            write.execute(ignored -> intakeRepository.acceptFresh(NAMESPACE, request, source)));
    return Objects.requireNonNull(
        write.execute(ignored -> {
          var stateRequest =
              new AuthoredWorldVersionStateEvidence.Request(
                  1,
                  NAMESPACE,
                  UUID.randomUUID(),
                  tenant,
                  slug,
                  operation,
                  source.evidenceDigest(),
                  GAME_DESIGN_VERSION);
          var version =
              new WorldAuthoredVersionIdentityRepository(dsl)
                  .acceptFresh(
                      intake,
                      AuthoredWorldVersionStateEvidence.create(
                          stateRequest,
                          source,
                          UUID.randomUUID(),
                          VersionLifecycleState.VERSION_LIFECYCLE_STATE_DRAFT,
                          1));
          var owner =
              new OwnerBinding(
                  NAMESPACE,
                  tenant,
                  version.canonicalVersionId(),
                  version.operationId(),
                  GAME_DESIGN_VERSION,
                  request,
                  intake.operationId(),
                  intake.requestDigest(),
                  operation,
                  source.evidenceDigest(),
                  intake.receiptDigest());
          return new Fixture(intake, owner, version);
        }));
  }

  private record Fixture(
      WorldAuthoredSourceIntakeReceipt intake,
      OwnerBinding owner,
      WorldAuthoredVersionIdentityReceipt version) {}

  private static WorldDraftTopologyCommitPlan historicalPlan(Fixture f) throws Exception {
    UUID logical = UUID.randomUUID();
    UUID secondRoom = UUID.randomUUID();
    UUID entity = UUID.randomUUID();
    UUID commit = UUID.randomUUID();
    List<WorldDesignMutationRevision> values = new ArrayList<>();
    values.add(
        mutation(
                commit,
                logical,
                logical,
                WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION)
            .setRegion(
                RegionDesignMutation.newBuilder()
                    .setName("region")
                    .setWeather("rain")
                    .setShardId(7)
                    .setGenerationSeed(9_007_199_254_740_999L)
                    .setGeneratorType("synthetic")
                    .setGeneratorParams("{\"seed\":1}"))
            .build());
    values.add(
        mutation(
                commit, logical, logical, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE)
            .setZone(
                ZoneDesignMutation.newBuilder().setName("zone").setRegionId(logical.toString()))
            .build());
    values.add(
        mutation(
                commit, logical, logical, WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM)
            .setRoom(
                RoomDesignMutation.newBuilder()
                    .setName("room")
                    .setZoneId(logical.toString())
                    .setDescription("description")
                    .setNameLocalizedVariantsJson("{\"en\":\"room\"}")
                    .setDescriptionLocalizedVariantsJson("{\"en\":\"description\"}"))
            .build());
    values.add(
        mutation(
                commit,
                secondRoom,
                logical,
                WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM)
            .setRoom(
                RoomDesignMutation.newBuilder().setName("second").setZoneId(logical.toString()))
            .build());
    values.add(
        mutation(
                commit,
                logical,
                logical,
                WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT)
            .setRoomExit(
                RoomExitDesignMutation.newBuilder()
                    .setFromRoomId(logical.toString())
                    .setToRoomId(secondRoom.toString())
                    .setDirection("NORTH"))
            .build());
    values.add(
        mutation(
                commit,
                logical,
                logical,
                WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_GENERATION_RULE)
            .setGenerationRule(
                GenerationRuleDesignMutation.newBuilder().setName("rule").setValue("seeded"))
            .build());
    values.add(
        mutation(
                commit,
                logical,
                logical,
                WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_WORLD_ENTITY_SPAWN_BINDING)
            .setWorldEntitySpawnBinding(
                WorldEntitySpawnBindingDesignMutation.newBuilder()
                    .setRoomId(logical.toString())
                    .setEntityTemplateType(
                        EntityTemplateReferenceType.ENTITY_TEMPLATE_REFERENCE_TYPE_NPC)
                    .setEntityTemplateId(entity.toString())
                    .setRespawnDelaySeconds(17))
            .build());
    values.removeIf(value -> value.hasGenerationRule() || value.hasWorldEntitySpawnBinding());
    var declaration =
        net.firedevops.firemud.worldmanagement.v1.WorldFreshGraphDeclaration.newBuilder()
            .setTenantId(f.owner().canonicalTenantId().toString())
            .setVersionId(f.owner().canonicalVersionId().toString())
            .setStartLocation(
                net.firedevops.firemud.worldmanagement.v1.RoomTemplateRef.newBuilder()
                    .setTenantId(f.owner().canonicalTenantId().toString())
                    .setVersionId(f.owner().canonicalVersionId().toString())
                    .setRoomTemplateId(logical.toString()));
    for (var family :
        List.of(
            WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_REGION,
            WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ZONE,
            WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM,
            WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_ROOM_EXIT,
            WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_GENERATION_RULE,
            WorldDesignAggregateType.WORLD_DESIGN_AGGREGATE_TYPE_WORLD_ENTITY_SPAWN_BINDING)) {
      declaration.addFamilyCounts(
          net.firedevops.firemud.worldmanagement.v1.WorldFreshGraphFamilyCount.newBuilder()
              .setFamily(family)
              .setCount(
                  Math.toIntExact(
                      values.stream()
                          .filter(value -> value.getAggregateType() == family)
                          .count())));
    }
    values.set(0, values.getFirst().toBuilder().setFreshGraphDeclaration(declaration).build());
    List<DraftCommitBinding.RevisionPayload> revisions = new ArrayList<>();
    List<AffectedUnit> units = new ArrayList<>();
    revisions.add(
        new DraftCommitBinding.RevisionPayload(
            "0",
            UUID.randomUUID(),
            Owner.ENTITY_MANAGEMENT,
            "synthetic opaque Entity input; existence and permission remain unverified"));
    units.add(
        new AffectedUnit(
            Owner.ENTITY_MANAGEMENT,
            "NPC",
            entity.toString(),
            "AGGREGATE",
            entity.toString(),
            "0"));
    revisions.add(
        new DraftCommitBinding.RevisionPayload(
            "1",
            UUID.randomUUID(),
            Owner.GAME_DESIGN_CONTROL_PLANE,
            "synthetic Game Design control-plane input"));
    units.add(
        new AffectedUnit(
            Owner.GAME_DESIGN_CONTROL_PLANE,
            "VERSION",
            f.owner().canonicalVersionId().toString(),
            "AGGREGATE",
            f.owner().canonicalVersionId().toString(),
            "0"));
    // Original input order deliberately places children before their parents.
    for (var m : values.reversed()) {
      revisions.add(
          new DraftCommitBinding.RevisionPayload(
              Integer.toString(revisions.size()),
              UUID.fromString(m.getLogicalRevisionId()),
              Owner.WORLD_MANAGEMENT,
              JsonFormat.printer().omittingInsignificantWhitespace().print(m)));
      String family = m.getAggregateType().name().replace("WORLD_DESIGN_AGGREGATE_TYPE_", "");
      units.add(
          new AffectedUnit(
              Owner.WORLD_MANAGEMENT,
              family,
              m.getAggregateId(),
              "AGGREGATE",
              m.getAggregateId(),
              "0"));
      units.add(
          new AffectedUnit(
              Owner.WORLD_MANAGEMENT,
              family,
              m.getAggregateId(),
              "REGION_SUBTREE",
              m.getScopeId(),
              "0"));
    }
    var s = f.intake().source();
    var target =
        new DraftCommitBinding.TargetProof(
            f.owner().canonicalTenantId(),
            f.owner().canonicalVersionId(),
            GAME_DESIGN_VERSION,
            s.sourceGameTenantKey(),
            s.sourceGameRowId(),
            s.sourceGameTenantKey(),
            s.provenanceKind());
    return WorldDraftTopologyCommitPlan.create(
        DraftCommitBinding.create(
            target, UUID.randomUUID(), commit, "retained-base", revisions, units),
        f.owner());
  }

  private static WorldDraftGraphApplication application(WorldDraftTopologyCommitPlan p) {
    var account =
        new net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding(
            UUID.randomUUID(),
            p.binding().requestId(),
            p.binding().commitId(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            p.binding().target().canonicalTenantId(),
            p.binding().target().canonicalVersionId(),
            p.binding().baseCommitId(),
            "0",
            p.binding().canonicalBytes(),
            p.binding().canonicalBytes(),
            p.binding().digest(),
            List.of(
                new net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding
                    .SourceEvidence(
                    net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding
                        .SourceKind.TENANT,
                    p.binding().target().canonicalTenantId().toString(),
                    null,
                    "1",
                    null,
                    null,
                    new byte[] {1, 2, 3})));
    return withAccount(p, account);
  }

  private static WorldDraftGraphApplication withAccount(
      WorldDraftTopologyCommitPlan p,
      net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding account) {
    var operation =
        new WorldDraftTerminalOperation(
            account.operationId(),
            account.requestId(),
            account.commitId(),
            account.fenceId(),
            account.tenantId(),
            account.versionId(),
            p.binding(),
            p.ownerBinding(),
            account.canonicalBytes());
    return new WorldDraftGraphApplication(operation, p);
  }

  private static WorldDesignMutationRevision.Builder mutation(
      UUID commit, UUID id, UUID scope, WorldDesignAggregateType type) {
    return WorldDesignMutationRevision.newBuilder()
        .setCommitId(commit.toString())
        .setLogicalRevisionId(UUID.randomUUID().toString())
        .setAggregateId(id.toString())
        .setAggregateType(type)
        .setOperation(WorldDesignMutationOperation.WORLD_DESIGN_MUTATION_OPERATION_UPSERT)
        .setScopeType(WorldDesignScopeType.WORLD_DESIGN_SCOPE_TYPE_REGION_SUBTREE)
        .setScopeId(scope.toString());
  }
}
