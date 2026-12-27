package net.firedevops.firemud.gamedesign.draft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.world.WorldDraftStartLocationEvidence;
import net.firedevops.firemud.gamedesign.entity.Game;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperation;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationRepository;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.publication.IsolatedPublicationOperationFixtures;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Native storage proof of the complete publication operation and of migration history. Account,
 * World APPLIED/freeze and complete inventory input are explicitly stipulated external test data.
 * Real Game Design repositories write the Version, coordinator, selection and attempt; all database
 * guards remain enabled. This does not prove authenticated production or publication activation.
 * Qualification requires physical Docker execution with zero skips; unavailable Docker is unrun
 * proof.
 */
@Testcontainers(disabledWithoutDocker = true)
class SelectedPublicationStorageUpgradePostgresIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String V2 = "game-design-publication-operation/v2";

  @Test
  void actualDefaultLocationsFreshBootstrapAppliesFullCombinedHistoryAndEnabledGuards() {
    String schema = "gd_storage_fresh_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    var expectedMigrations = migrationExpectations(source, schema);
    flyway(source, schema, null).migrate();
    flyway(source, schema, null).validate();
    var dsl = DSL.using(source, SQLDialect.POSTGRES);
    assertThat(
            dsl.fetchSingle(
                    "SELECT count(*) FROM flyway_schema_history_game_design_service WHERE version IS NOT NULL AND success")
                .get(0, Long.class))
        .isEqualTo((long) expectedMigrations.versionedCount());
    assertThat(
            dsl.fetchSingle(
                    "SELECT max(version::int) FROM flyway_schema_history_game_design_service WHERE version ~ '^[0-9]+$'")
                .get(0, Integer.class))
        .isEqualTo(expectedMigrations.highestIntegerVersion());
    assertEnabledGuards(dsl, schema);
  }

  @Test
  void legacyAttemptDigestsAndRowsSurviveSelectedDigestWidthAndRevisionUpgrades() {
    String schema = "gd_legacy_attempts_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    flyway(source, schema, "50.3").migrate();
    var dsl = DSL.using(source, SQLDialect.POSTGRES);

    var requested = new Game();
    requested.setTenantId("retained-attempt-test");
    requested.setName("Historical publication attempts");
    var game = new GameRepository(dsl).save(requested);
    long versionId = insertHistoricalDraftVersion(dsl, game.getId());
    dsl.execute(
        """
        INSERT INTO publish_attempt
          (tenant_id, publish_workflow_id, publish_type, status, version_id,
           version_number, request_digest)
        VALUES (?, 'retained-pending', 'FULL_VERSION', 'PENDING', ?, 1, ?),
               (?, 'retained-success', 'FULL_VERSION', 'SUCCEEDED', ?, 1, ?),
               (?, 'retained-patch', 'SCRIPT_PATCH', 'FAILED', ?, 1, NULL)
        """,
        game.getTenantId(),
        versionId,
        "a".repeat(64),
        game.getTenantId(),
        versionId,
        "b".repeat(64),
        game.getTenantId(),
        versionId);

    String attemptImageQuery =
        """
        SELECT attempt.xmin::text, (to_jsonb(attempt) - 'revision')::text
          FROM publish_attempt attempt
         ORDER BY attempt.id
        """;
    var attemptImages = dsl.fetch(attemptImageQuery);
    assertThat(attemptImages).hasSize(3);
    int priorRank =
        dsl.fetchSingle("SELECT max(installed_rank) FROM flyway_schema_history_game_design_service")
            .get(0, int.class);
    String historyQuery =
        """
        SELECT to_jsonb(history)::text FROM flyway_schema_history_game_design_service history
         WHERE installed_rank <= ? ORDER BY installed_rank
        """;
    var history = dsl.fetch(historyQuery, priorRank);

    flyway(source, schema, "50.4").migrate();
    assertThat(dsl.fetch(attemptImageQuery)).isEqualTo(attemptImages);
    assertThat(
            dsl.fetchSingle(
                    "SELECT character_maximum_length FROM information_schema.columns "
                        + "WHERE table_schema = ? AND table_name = 'publish_attempt' AND column_name = 'request_digest'",
                    schema)
                .get(0, int.class))
        .isEqualTo(71);

    var latest = flyway(source, schema, null);
    latest.migrate();
    latest.validate();
    assertThat(dsl.fetch(attemptImageQuery)).isEqualTo(attemptImages);
    assertThat(dsl.fetch(historyQuery, priorRank)).isEqualTo(history);
    assertThat(
            dsl.fetch("SELECT revision FROM publish_attempt ORDER BY id").getValues(0, Long.class))
        .containsExactly(1L, 1L, 1L);
    assertThat(dsl.fetchCount(DSL.table("game_design_publication_operation"))).isZero();
    assertThat(dsl.fetchCount(DSL.table("game_design_draft_terminal_operation"))).isZero();
  }

  @Test
  void upgradedTemplateInsertWitnessUsesEpochSafeXidProjectionAndRejectsForgery() throws Exception {
    var fixture = fixture();
    assertEnabledGuards(fixture);

    assertThat(
            fixture
                .dsl()
                .fetchSingle("SELECT ('4294967297'::xid8)::xid::TEXT")
                .get(0, String.class))
        .isEqualTo("1");
    assertThatThrownBy(() -> fixture.dsl().fetchSingle("SELECT ('4294967297'::TEXT::XID)::TEXT"))
        .satisfies(failure -> {
          Throwable cause = failure;
          while (!(cause instanceof SQLException) && cause.getCause() != null)
            cause = cause.getCause();
          assertThat(cause).isInstanceOf(SQLException.class);
          assertThat(((SQLException) cause).getSQLState()).isEqualTo("22003");
        });

    Long templateId =
        fixture
            .dsl()
            .fetchSingle(
                "INSERT INTO game_templates (tenant_id, name, config) VALUES (?, ?, '{}'::JSONB) RETURNING id",
                fixture.operation().tenantKey(),
                "witness-" + UUID.randomUUID())
            .get(0, Long.class);
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT count(*) FROM game_design_template_config_source_row_insert WHERE template_id = ? AND creation_transaction_id ~ '^[1-9][0-9]*$'",
                    templateId)
                .get(0, Long.class))
        .isEqualTo(1L);

    deny(
        fixture,
        () ->
            fixture
                .dsl()
                .execute(
                    "INSERT INTO game_design_template_config_source_row_insert (template_id, creation_transaction_id) VALUES (?, pg_current_xact_id()::TEXT)",
                    templateId),
        "template insert witness requires actual row insert trigger");
    assertThat(
            fixture
                .dsl()
                .fetchSingle(
                    "SELECT count(*) FROM game_design_template_config_source_row_insert WHERE template_id = ?",
                    templateId)
                .get(0, Long.class))
        .isEqualTo(1L);
    assertEnabledGuards(fixture);
  }

  @Test
  void reservedOperationKeepsItsCompleteBytesAndCannotChange() throws Exception {
    var fixture = fixture();
    byte[] original = fixture.operation().canonicalBytes();
    var before = retainedRows(fixture);
    deny(
        fixture,
        () -> insertOperation(fixture, "sha256:" + "f".repeat(64), original),
        "publication operation does not bind exact selected attempt");
    deny(
        fixture,
        () ->
            fixture
                .dsl()
                .execute(
                    "UPDATE game_design_publication_operation SET request_bytes = ? WHERE publish_workflow_id = ?",
                    original,
                    fixture.operation().workflowId()),
        "publication operation identity or terminal outcome is immutable");
    assertThat(retainedRows(fixture)).isEqualTo(before);

    var stored = fixture.operations().read(fixture.operation().workflowId()).orElseThrow();
    assertThat(stored.outcome()).isEqualTo("PENDING");
    var decoded = GameDesignPublicationOperation.fromStored(stored.operation().canonicalBytes());
    assertThat(decoded.canonicalBytes()).containsExactly(original);
    assertThat(decoded.account().canonicalBytes())
        .containsExactly(fixture.operation().account().canonicalBytes());
    assertThat(decoded.world().canonicalBytes())
        .containsExactly(fixture.operation().world().canonicalBytes());
  }

  @Test
  void actualInventoryGuardRejectsMalformedFramesDigestUnknownFieldsAndExactBindingChanges()
      throws Exception {
    var fixture = fixture();
    byte[] inventory = canonical(inventory(fixture.operation()));
    byte[] valid = operationBytes(fixture.operation(), inventory);
    requireInventory(fixture, valid);
    var before = retainedRows(fixture);
    List<byte[]> malformed = new ArrayList<>();
    malformed.add(
        IsolatedPublicationOperationFixtures.historicalV1ForSelection(
                fixture.operation().account().input().selection(), fixture.operation().world())
            .canonicalBytes());
    malformed.add(Arrays.copyOf(valid, valid.length - 1));
    malformed.add(Arrays.copyOf(valid, valid.length + 1));
    malformed.add(
        framed(
            "game-design-publication-operation/v999",
            fixture.operation(),
            inventory,
            sha256(inventory)));
    malformed.add(framed(V2, fixture.operation(), inventory, "sha256:" + "0".repeat(64)));
    malformed.add(new byte[4 * 1024 * 1024 + 1]);
    var unknown = inventory(fixture.operation());
    unknown.put("undeclaredFamily", List.of());
    malformed.add(operationBytes(fixture.operation(), canonical(unknown)));
    var wrongAccount = inventory(fixture.operation());
    member(wrongAccount, "accountOrder").put("fenceId", UUID.randomUUID().toString());
    malformed.add(operationBytes(fixture.operation(), canonical(wrongAccount)));
    var wrongGraph = inventory(fixture.operation());
    member(wrongGraph, "sourceModel").put("graphDigest", "sha256:" + "1".repeat(64));
    malformed.add(operationBytes(fixture.operation(), canonical(wrongGraph)));
    var missingFamily = inventory(fixture.operation());
    member(missingFamily, "sourceModel").put("familyCounts", List.of());
    malformed.add(operationBytes(fixture.operation(), canonical(missingFamily)));
    byte[] duplicateMember =
        (new String(inventory, StandardCharsets.UTF_8).replaceFirst("\\{", "{\"schemaVersion\":1,"))
            .getBytes(StandardCharsets.UTF_8);
    malformed.add(operationBytes(fixture.operation(), duplicateMember));
    var otherAffectedSet = JSON.readValue(fixture.operation().world().canonicalBytes(), Map.class);
    member(otherAffectedSet, "request")
        .put("worldAffectedTuplesDigest", "sha256:" + "2".repeat(64));
    malformed.add(
        framed(
            V2,
            fixture.operation().account().canonicalBytes(),
            canonical(otherAffectedSet),
            inventory,
            sha256(inventory)));
    var receipt = fixture.operation().world().selectorReceipt();
    var otherRequest = JSON.readValue(fixture.operation().world().canonicalBytes(), Map.class);
    otherRequest.put(
        "selectorReceiptBytesBase64",
        java.util.Base64.getEncoder()
            .encodeToString(
                WorldDraftStartLocationEvidence.create(
                        receipt.targetNamespace(),
                        receipt.operationId(),
                        UUID.randomUUID(),
                        receipt.commitId(),
                        receipt.authorizationFenceId(),
                        receipt.accountBindingDigest(),
                        receipt.bindingDigest(),
                        receipt.startLocation(),
                        receipt.graphDigest())
                    .canonicalBytes()));
    malformed.add(
        framed(
            V2,
            fixture.operation().account().canonicalBytes(),
            canonical(otherRequest),
            inventory,
            sha256(inventory)));
    for (byte[] bytes : malformed) {
      deny(fixture, () -> requireInventory(fixture, bytes), null);
    }
    assertThat(retainedRows(fixture)).isEqualTo(before);
    assertEnabledGuards(fixture);
  }

  @Test
  void closureProfileRequiresExactSchemaPairAndExplicitEmptyInboundEnumeration() throws Exception {
    var fixture = fixture();
    var closure = inventory(fixture.operation());
    closure.put("schema", "world-selected-publication-artifact-inventory/v2");
    closure.put("schemaVersion", 2);
    member(closure, "checkpoint").put("digestSchemaVersion", 4);
    var model = member(closure, "sourceModel");
    model.put("modelId", "WORLD_LOGICAL_ROOM_EXIT_ADJACENCY_INBOUND_EMPTY_V1");
    model.put("graphSchemaVersion", 3);
    model.put("inboundSourceClosure", Map.of("schemaVersion", 1, "familyCounts", inboundCounts(0)));
    var world = JSON.readValue(fixture.operation().world().canonicalBytes(), Map.class);
    member(world, "request").put("digestSchemaVersion", 4);
    byte[] worldBytes = canonical(world);
    byte[] closureBytes =
        framed(
            V2,
            fixture.operation().account().canonicalBytes(),
            worldBytes,
            canonical(closure),
            sha256(canonical(closure)));
    requireInventory(fixture, closureBytes);

    var wrongProfile = copy(closure);
    member(wrongProfile, "sourceModel").put("graphSchemaVersion", 2);
    deny(
        fixture,
        () ->
            requireInventory(
                fixture,
                framed(
                    V2,
                    fixture.operation().account().canonicalBytes(),
                    worldBytes,
                    canonical(wrongProfile),
                    sha256(canonical(wrongProfile)))),
        null);
    var nonempty = copy(closure);
    member(nonempty, "sourceModel")
        .put("inboundSourceClosure", Map.of("schemaVersion", 1, "familyCounts", inboundCounts(1)));
    deny(
        fixture,
        () ->
            requireInventory(
                fixture,
                framed(
                    V2,
                    fixture.operation().account().canonicalBytes(),
                    worldBytes,
                    canonical(nonempty),
                    sha256(canonical(nonempty)))),
        null);
    var missing = copy(closure);
    member(missing, "sourceModel").remove("inboundSourceClosure");
    deny(
        fixture,
        () ->
            requireInventory(
                fixture,
                framed(
                    V2,
                    fixture.operation().account().canonicalBytes(),
                    worldBytes,
                    canonical(missing),
                    sha256(canonical(missing)))),
        null);
    deny(
        fixture,
        () -> requireInventory(fixture, operationBytes(fixture.operation(), canonical(closure))),
        null);
    assertEnabledGuards(fixture);
  }

  private Fixture fixture() throws Exception {
    String schema = "gd_storage_" + UUID.randomUUID().toString().replace("-", "");
    var dataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    dataSource.setSchema(schema);
    flyway(dataSource, schema, null).migrate();
    var write = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    var target =
        write.execute(status -> {
          var requested = new Game();
          requested.setTenantId("ISOLATED-" + UUID.randomUUID().toString().substring(0, 8));
          requested.setName("ISOLATED passive storage owner");
          var game = new GameRepository(dsl).save(requested);
          var version = new Version();
          version.setTenantId(game.getTenantId());
          version.setVersionNumber(1);
          var proof = target(new VersionRepository(dsl).save(version));
          new GameDesignSourceRepository(dsl).enrollFreshDraft(proof);
          return proof;
        });
    var operation =
        write.execute(status -> {
          try {
            return IsolatedPublicationOwnerSetup.retainFrozenSourceBacked(
                dsl, target, 1L, "ISOLATED passive storage input");
          } catch (Exception failure) {
            throw new IllegalStateException(failure);
          }
        });
    return new Fixture(schema, dsl, operation, new GameDesignPublicationOperationRepository(dsl));
  }

  private static TargetProof target(Version version) {
    return new TargetProof(
        version.getCanonicalTenantId(),
        version.getCanonicalVersionId(),
        version.getId(),
        version.getTenantId(),
        version.getIdentitySourceGameRowId(),
        version.getIdentitySourceGameTenantKey(),
        version.getIdentitySourceProvenanceKind());
  }

  private static long insertHistoricalDraftVersion(DSLContext dsl, long gameId) {
    return dsl.fetchSingle(
            """
            INSERT INTO version
              (tenant_id, canonical_version_id, canonical_tenant_id, identity_source_game_row_id,
               identity_source_game_tenant_key, identity_source_provenance_kind, version_number,
               version_state, version_state_epoch, is_script_only, created_at, updated_at)
            SELECT g.tenant_id, ?, g.canonical_tenant_id, g.id, g.tenant_id,
                   g.tenant_identity_provenance_kind, 1, 'DRAFT', 1, FALSE,
                   CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
              FROM game g WHERE g.id = ?
            RETURNING id
            """,
            UUID.randomUUID(),
            gameId)
        .get(0, long.class);
  }

  private Flyway flyway(DriverManagerDataSource source, String schema, String target) {
    return flyway(
        source,
        schema,
        target,
        "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize(),
        "filesystem:"
            + Path.of("../common-saga/src/main/resources/db/migration/saga")
                .toAbsolutePath()
                .normalize());
  }

  private Flyway flyway(
      DriverManagerDataSource source, String schema, String target, String... locations) {
    var builder =
        Flyway.configure()
            .dataSource(source)
            .schemas(schema)
            .defaultSchema(schema)
            .placeholders(Map.of("serviceSchema", schema))
            .locations(locations)
            .table("flyway_schema_history_game_design_service");
    if (target != null) builder.target(target);
    return builder.load();
  }

  private MigrationExpectations migrationExpectations(
      DriverManagerDataSource source, String schema) {
    var versionedMigrations =
        Arrays.stream(flyway(source, schema, null).info().all())
            .filter(migration -> migration.getVersion() != null)
            .toList();
    int highestIntegerVersion =
        versionedMigrations.stream()
            .map(migration -> migration.getVersion().getVersion())
            .filter(version -> version.matches("[0-9]+"))
            .mapToInt(Integer::parseInt)
            .max()
            .orElseThrow();
    return new MigrationExpectations(versionedMigrations.size(), highestIntegerVersion);
  }

  private Map<String, String> retainedRows(Fixture fixture) {
    var rows = new LinkedHashMap<String, String>();
    for (String table :
        List.of(
            "game",
            "version",
            "game_design_draft_commit",
            "game_design_draft_commit_owner_result",
            "game_design_draft_commit_visibility_fence",
            "game_design_authored_draft_publish_selection",
            "publish_attempt",
            "game_design_publication_operation")) {
      byte[] bytes = canonicalRow(fixture, table);
      rows.put(table, new String(bytes, StandardCharsets.UTF_8) + ":" + sha256(bytes));
    }
    return rows;
  }

  private byte[] canonicalRow(Fixture fixture, String table) {
    return fixture
        .dsl()
        .fetchSingle(
            "SELECT coalesce(jsonb_agg(to_jsonb(r) ORDER BY to_jsonb(r)::TEXT), '[]'::JSONB)::TEXT FROM "
                + table
                + " r")
        .get(0, String.class)
        .getBytes(StandardCharsets.UTF_8);
  }

  private void assertEnabledGuards(Fixture fixture) {
    assertEnabledGuards(fixture.dsl(), fixture.schema());
  }

  private void assertEnabledGuards(DSLContext dsl, String schema) {
    assertThat(
            dsl.fetchSingle(
                    "SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND NOT t.tgisinternal AND t.tgenabled <> 'O'",
                    schema)
                .get(0, Long.class))
        .isZero();
    assertThat(
            dsl.fetchSingle(
                    "SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND t.tgname IN ('game_design_publication_operation_guard','publication_terminal_extension_guard','publication_operation_commit_guard','realm_policy_capture_guard','command_source_capture_guard','ordinary_asset_capture_guard') AND t.tgenabled = 'O'",
                    schema)
                .get(0, Long.class))
        .isEqualTo(6L);
    assertThat(
            dsl.fetchSingle(
                    "SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND t.tgname IN ('command_capture_inventory_v2','policy_capture_inventory_v2','asset_capture_inventory_v2','a_published_policy_inventory_v2')",
                    schema)
                .get(0, Long.class))
        .isEqualTo(4L);
  }

  private void insertOperation(Fixture fixture, String selectionDigest, byte[] bytes) {
    var operation = fixture.operation();
    fixture
        .dsl()
        .execute(
            "INSERT INTO game_design_publication_operation (publish_workflow_id, tenant_id, version_id, selection_digest, request_bytes) VALUES (?, ?, ?, ?, ?)",
            operation.workflowId(),
            operation.tenantKey(),
            operation.versionId(),
            selectionDigest,
            bytes);
  }

  private void requireInventory(Fixture fixture, byte[] bytes) {
    fixture.dsl().fetch("SELECT require_selected_inventory_operation_v2(?::BYTEA)", bytes);
  }

  private void deny(Fixture fixture, Runnable write, String message) {
    assertThatThrownBy(write::run)
        .isInstanceOf(RuntimeException.class)
        .satisfies(failure -> {
          Throwable cause = failure;
          while (!(cause instanceof SQLException) && cause.getCause() != null)
            cause = cause.getCause();
          assertThat(cause).isInstanceOf(SQLException.class);
          assertThat(((SQLException) cause).getSQLState()).isEqualTo("23514");
          if (message != null) assertThat(cause.getMessage()).contains(message);
        });
  }

  /** Raw supplied external inventory, matching the published isolated fixture's closed profile. */
  private Map<String, Object> inventory(GameDesignPublicationOperation operation) throws Exception {
    var account = operation.account();
    var selection = account.input().selection();
    var commit = selection.selectedCommit();
    var world = operation.world();
    var request = world.request();
    var receipt = world.selectorReceipt();
    String fixtureId =
        UUID.nameUUIDFromBytes("ISOLATED World inventory input".getBytes(StandardCharsets.UTF_8))
            .toString();
    var result = new LinkedHashMap<String, Object>();
    result.put("schema", "world-selected-publication-artifact-inventory/v1");
    result.put("schemaVersion", 1);
    result.put("completeness", "COMPLETE");
    result.put(
        "ownerScope",
        Map.of(
            "targetNamespace",
            request.targetNamespace(),
            "canonicalTenantId",
            request.canonicalTenantId().toString(),
            "canonicalVersionId",
            request.canonicalVersionId().toString(),
            "versionIdentityOperationId",
            fixtureId,
            "intakeRequestId",
            request.intakeRequestId().toString(),
            "intakeOperationId",
            fixtureId,
            "intakeRequestDigest",
            receipt.accountBindingDigest(),
            "sourceOperationId",
            fixtureId,
            "sourceEvidenceDigest",
            sha256(world.selectorReceiptBytes()),
            "intakeReceiptDigest",
            sha256(world.selectorReceiptBytes())));
    result.put(
        "selectedApplication",
        Map.of(
            "applicationOperationId",
            receipt.operationId().toString(),
            "applicationRequestId",
            commit.requestId().toString(),
            "appliedCommitId",
            commit.commitId().toString(),
            "bindingDigest",
            commit.digest(),
            "appliedResultDigest",
            world.appliedResultDigest()));
    result.put(
        "accountOrder",
        Map.of(
            "operationId",
            account.operationId().toString(),
            "fenceId",
            account.fenceId().toString(),
            "actorAccountId",
            account.input().actorAccountId().toString(),
            "publicationRequestId",
            selection.intent().publishRequestId(),
            "selectionDigest",
            selection.digest(),
            "selectedCommitId",
            commit.commitId().toString(),
            "bindingDigest",
            sha256(account.canonicalBytes())));
    result.put(
        "freeze",
        Map.of(
            "publicationFence",
            request.publicationFence().toString(),
            "publicationRequestId",
            request.publicationRequestId(),
            "requestDigest",
            request.requestDigest(),
            "versionStateEpoch",
            Long.toString(request.versionStateEpoch()),
            "publishWorkflowId",
            request.publishWorkflowId()));
    result.put(
        "checkpoint",
        new LinkedHashMap<>(
            Map.of(
                "appliedCommitId",
                request.appliedCommitId(),
                "contentDigest",
                request.contentDigest(),
                "digestSchemaVersion",
                request.digestSchemaVersion())));
    var model = new LinkedHashMap<String, Object>();
    model.put("modelId", "WORLD_LOGICAL_ROOM_EXIT_ADJACENCY_V1");
    model.put("graphSchemaVersion", 2);
    model.put(
        "graphDigest",
        WorldDraftStartLocationEvidence.fromStored(world.selectorReceiptBytes()).graphDigest());
    model.put(
        "topologyResultDigest",
        sha256("ISOLATED topology result".getBytes(StandardCharsets.UTF_8)));
    model.put(
        "familyCounts",
        List.of(
            Map.of("family", "REGION", "rowCount", 1),
            Map.of("family", "ZONE", "rowCount", 1),
            Map.of("family", "ROOM", "rowCount", 1),
            Map.of("family", "ROOM_EXIT", "rowCount", 0),
            Map.of("family", "GENERATION_RULE", "rowCount", 0),
            Map.of("family", "WORLD_ENTITY_SPAWN_BINDING", "rowCount", 0)));
    model.put(
        "regionGeneratorInputs",
        List.of(Map.of("regionTemplateId", fixtureId, "generatorType", "", "generatorParams", "")));
    model.put("generationRuleFields", List.of("id", "name", "scopeType", "scopeId", "value"));
    model.put(
        "regionFields",
        List.of(
            "id",
            "shardId",
            "name",
            "weather",
            "generationSeed",
            "generatorType",
            "generatorParams",
            "spacingMultiplier"));
    model.put("zoneFields", List.of("id", "regionId", "name"));
    model.put(
        "roomFields",
        List.of(
            "id",
            "zoneId",
            "name",
            "description",
            "nameLocalizedVariantsJson",
            "descriptionLocalizedVariantsJson"));
    model.put("roomExitFields", List.of("id", "fromRoomId", "toRoomId", "direction", "cost"));
    model.put(
        "spawnBindingFields",
        List.of(
            "id",
            "roomId",
            "entityTemplateType",
            "entityReference.kind",
            "entityReference.tenantId",
            "entityReference.versionId",
            "entityReference.templateId",
            "spawnCount",
            "respawnDelaySeconds"));
    model.put("spawnBindingInputs", List.of());
    model.put("generationRuleInputCount", 0);
    model.put("spawnBindingCount", 0);
    model.put("worldAffectedTuplesDigest", selection.worldAffectedTuplesDigest());
    result.put("sourceModel", model);
    result.put(
        "artifactDecisions",
        List.of(
            Map.of(
                "artifactKind",
                "NAVMESH",
                "state",
                "NOT_REQUIRED",
                "rule",
                "ROOM_LOGICAL_TOPOLOGY_HAS_NO_SPATIAL_NAVMESH_INPUT"),
            Map.of(
                "artifactKind",
                "PATH_GRAPH",
                "state",
                "NOT_REQUIRED",
                "rule",
                "AUTHORED_ROOM_EXIT_EDGES_ARE_THE_SUPPORTED_TRAVERSAL_GRAPH")));
    return result;
  }

  private List<Map<String, Object>> inboundCounts(int firstCount) {
    var families =
        List.of(
            "WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ROOT",
            "WORLD_INBOUND_SOURCE_FAMILY_LOOT_REFERENCE_ATTACHMENT",
            "WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_SELECTION",
            "WORLD_INBOUND_SOURCE_FAMILY_BEHAVIOR_BINDING",
            "WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_HOOK",
            "WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_SCRIPT_REFERENCE",
            "WORLD_INBOUND_SOURCE_FAMILY_AUTOMATION_TARGET_BINDING");
    var counts = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < families.size(); i++)
      counts.add(Map.of("family", families.get(i), "count", i == 0 ? firstCount : 0));
    return counts;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> member(Map<?, ?> object, String key) {
    // Mutations create independent supplied negatives, never validate or synthesize owner truth.
    var value = (Map<String, Object>) object.get(key);
    if (!(value instanceof LinkedHashMap)) {
      value = new LinkedHashMap<>(value);
      ((Map<String, Object>) object).put(key, value);
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> copy(Map<String, Object> value) throws Exception {
    return JSON.readValue(canonical(value), Map.class);
  }

  private byte[] canonical(Object value) {
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot encode supplied inventory test data", failure);
    }
  }

  private byte[] operationBytes(GameDesignPublicationOperation operation, byte[] inventory) {
    return framed(V2, operation, inventory, sha256(inventory));
  }

  private byte[] framed(
      String schema, GameDesignPublicationOperation operation, byte[] inventory, String digest) {
    return framed(
        schema,
        operation.account().canonicalBytes(),
        operation.world().canonicalBytes(),
        inventory,
        digest);
  }

  private byte[] framed(
      String schema, byte[] account, byte[] world, byte[] inventory, String digest) {
    var out = new ByteArrayOutputStream();
    DraftAuthorizationFenceBinding.frame(out, schema);
    DraftAuthorizationFenceBinding.frame(out, account);
    DraftAuthorizationFenceBinding.frame(out, world);
    DraftAuthorizationFenceBinding.frame(out, inventory);
    DraftAuthorizationFenceBinding.frame(out, digest);
    return out.toByteArray();
  }

  private String sha256(byte[] bytes) {
    try {
      return "sha256:"
          + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private record Fixture(
      String schema,
      DSLContext dsl,
      GameDesignPublicationOperation operation,
      GameDesignPublicationOperationRepository operations) {}

  private record MigrationExpectations(int versionedCount, int highestIntegerVersion) {}
}
