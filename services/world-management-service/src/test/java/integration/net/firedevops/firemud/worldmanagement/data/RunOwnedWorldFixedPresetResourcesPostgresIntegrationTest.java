package net.firedevops.firemud.worldmanagement.data;

import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.HISTORY;
import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.PARENT_MIGRATIONS;
import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.migration;
import static net.firedevops.firemud.worldmanagement.WorldPostgresMigrationTestSupport.repositoryRoot;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.LongStream;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateEvidence;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProofCodec;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHoldState;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.WorldManagementServiceApplication;
import net.firedevops.firemud.worldmanagement.client.EntityManagementClient;
import net.firedevops.firemud.worldmanagement.client.GameDesignClient;
import net.firedevops.firemud.worldmanagement.client.GameSessionClient;
import net.firedevops.firemud.worldmanagement.client.GrpcGameSessionCanonicalInitialAdmissionOwnerClient;
import net.firedevops.firemud.worldmanagement.client.GrpcGameSessionInitialAdmissionBindProofClient;
import net.firedevops.firemud.worldmanagement.config.RunOwnedFixtureInitialAdmissionHoldConfiguration;
import net.firedevops.firemud.worldmanagement.config.WorldProperties;
import net.firedevops.firemud.worldmanagement.dto.PreparedWorldInstanceRequest;
import net.firedevops.firemud.worldmanagement.dto.WorldInstanceLifecycleSnapshotDto;
import net.firedevops.firemud.worldmanagement.repository.InitialAdmissionBindHoldRepository;
import net.firedevops.firemud.worldmanagement.repository.RoomInstanceExitRepository;
import net.firedevops.firemud.worldmanagement.repository.RoomInstanceRepository;
import net.firedevops.firemud.worldmanagement.repository.WorldInstanceRepository;
import net.firedevops.firemud.worldmanagement.service.impl.RoomServiceImpl;
import net.firedevops.firemud.worldmanagement.service.impl.RunOwnedWorldFixtureLifecycleTestFactory;
import net.firedevops.firemud.worldmanagement.service.impl.WorldInstanceActivationServiceImpl;
import net.firedevops.firemud.worldmanagement.service.impl.WorldLifecycleCommandServiceImpl;
import net.firedevops.firemud.worldmanagement.service.impl.WorldManagementGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.RunOwnedFixturePendingHoldReconciler;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredSourceIntakeReceipt;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredSourceIntakeRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredVersionIdentityReceipt;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredVersionIdentityRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldOwner;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialPlayerLocationRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociation;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociationRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceLifecycleReadRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCompleteLaunchBindingRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldDesignPublicationFenceEvidence.OwnerBinding;
import net.firedevops.firemud.worldmanagement.tenant.WorldDesignPublicationFenceRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry;
import net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.ActivatePreparedWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceRequest;
import net.firedevops.firemud.worldmanagement.v1.PrepareWorldInstanceResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldInstanceLifecycleStatus;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.grpc.server.lifecycle.GrpcServerLifecycle;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.annotation.SchedulingConfiguration;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Native PostgreSQL PREPARING-only World owner proof with controlled upstream wire inputs.
 *
 * <p>GDS/GS values and certificate commitments are stipulated constructor data. This proves actual
 * World owner allocation, materialization and readback, not authenticated producers or TLS. The
 * installation artifact and its held source are synthetic receiving-fixture prerequisites, not
 * evidence of genuine external installation completeness or custody.
 */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SuppressWarnings("resource")
@SpringBootTest(
    classes = WorldManagementServiceApplication.class,
    properties = "spring.grpc.server.port=0")
class RunOwnedWorldFixedPresetResourcesPostgresIntegrationTest {
  private record LifecycleGuardProbeCase(
      int key,
      String label,
      String oldMutation,
      String activationMutation,
      String expectedDiagnostic) {}

  private record LifecycleTransitionGuardProbeCase(
      int key,
      String label,
      String startingMutation,
      String transitionMutation,
      String expectedDiagnostic) {}

  private static final String CONTENT_DIGEST =
      "sha256:f817af2770072bab0384c30c19b8cd30fce7a5a33f7587faed0024aa7c0909bc";
  private static final String VALID_DIGEST = "sha256:" + "a".repeat(64);

  private static final Map<String, String> PROTECTED_ARTIFACTS =
      Map.ofEntries(
          Map.entry(
              "V1003__world_authored_graph_snapshot.sql",
              "83e4353e13c648e7a4041d9db2e455a677c49cbe1232843a7bc011ae7d07dd18"),
          Map.entry(
              "V1004__world_guarded_region_draft_commits.sql",
              "4d702e93bcd3f1cc42b24829a9b2083e62b36a89dac35eed974180ddfbc98c35"),
          Map.entry(
              "V1005__world_guarded_uuid_topology_commits.sql",
              "7bf03448938d3d335367fecdd4481250d8235339aa39465b439e651aac539a89"),
          Map.entry(
              "V1006__world_canonical_frozen_topology.sql",
              "766d33d8cc81693fa57c20fdf962a299ed4b35730a8914c407d1200ab3fba5f3"),
          Map.entry(
              "V1007__world_digest_schema3_capture.sql",
              "1a4d1a986793b7947abecb88b97a6faaf4caf95209e49a5de6e5b1c768cd5178"),
          Map.entry(
              "V1008__world_canonical_instance_association.sql",
              "6bece257d5aa97ac0d2073744da650c51366c4076ac72c055f1589123b7f40b9"),
          Map.entry(
              "V1009__world_guarded_canonical_instance_preparation.sql",
              "6c68bcd4086b8ccf0ea188a10a4e95473ad66ebb18a3d6152197dbd7afd68ed1"),
          Map.entry(
              "V1010__world_draft_terminal_outcomes.sql",
              "7d70fb9c89c92ae4eb97998645ff9b818c63d23681166088553384a9a8b5f8a7"),
          Map.entry(
              "V1011__world_draft_terminal_guard_namespace.sql",
              "8e8df60368e92646b70730089ef39fdcf8a53cd248fa931a537f80fc405b80a7"),
          Map.entry(
              "V1012__world_account_bound_graph_application.sql",
              "1ebfaa3513be9438a1840bbe8ccdbdd4b9c9f2f939b25a2498a24a75da1ae125"),
          Map.entry(
              "V1013__world_preparation_exact_release_graph.sql",
              "46c280c1c42fd532df0e0a8efb9a89a0f3dd84695e887fe9102910f6d58db0ee"),
          Map.entry(
              "V1014__world_explicit_fresh_graph_start_location.sql",
              "a7369c0426c854c4e44c34dc1a58fd86952e04c7e2c142cd0b0535bf326480a1"),
          Map.entry(
              "V1015__world_release_start_location_materialization.sql",
              "493e19c4fd37b1ed97f9e8821eff1ba4cd99ac1dc0aea9217d64690371afa56e"),
          Map.entry(
              "V1016__canonical_instance_activation_operation.sql",
              "b251f8d2c0c172bbff71dbb8c33cfb599a6201c9f57cc1c978624ce78f33cf52"),
          Map.entry(
              "V1017__world_publication_terminal_handoff.sql",
              "0dbee29bf9a746fd28cceca950dc383c3c2a1f0f2ea89d0363c973e6debd2d0b"),
          Map.entry(
              "V1018__world_operational_region_assignment.sql",
              "e91713eeba68dab0731d3bc8a69fabbfb828e70d194e73425615fbead050f784"),
          Map.entry(
              "V1019__world_canonical_initial_player_location.sql",
              "b04f1abe5f9ea8a27def3ebe04305abcb8a846f7356dd547f4da0b16973d40ea"),
          Map.entry(
              "V1020__canonical_initial_admission_hold_binding.sql",
              "2baac1fccf9fe87dc2986c6119b8f68ec4c8d078db994f41db2ae880bc25e319"),
          Map.entry(
              "V1021__canonical_initial_admission_hold_terminal.sql",
              "7f5016a8a72367aee9516805d1cacf8410167823fec625add9eeee091dd5cee1"),
          Map.entry(
              "V1022__canonical_initial_player_location_typed_hold.sql",
              "8529548fee59f76acad5a3703ac778bf71785c51f1d3bc1a62c0fa6109cc57ff"),
          Map.entry(
              "V1023__canonical_initial_location_operation_origins.sql",
              "ac780a590828a37bb153dbf6e7340ff028bd8657907917fdfcc5fda4323c14fb"),
          Map.entry(
              "V1024__world_canonical_player_admission_hold.sql",
              "49c31f8ddc677e609491265c6fc35fbeb8c8d60b7ab9cda7dfee934a64b5ff62"),
          Map.entry(
              "V1025__canonical_activation_complete_region_evidence.sql",
              "b4e3b6332f31464be44311d903ce0bdb1a90e17274fa657b98cb0c6503b13988"),
          Map.entry(
              "V1026__world_selected_publication_account_binding.sql",
              "42b3010f6e7b68626f9a68f7dc79f65a8aec499e360ba5d48038ef6981aaffae"),
          Map.entry(
              "V1027__world_publication_terminal_account_binding.sql",
              "8d0dc990b18cffc3eb19eff3784e5ec42179bb5ec37cb70ff9a8a5949e3dfd6b"),
          Map.entry(
              "V1028__selected_publication_artifact_inventory.sql",
              "8b978acbb65eac2870e47f3c39d0a4af132a06ed7acfedc1d663a5451e6a01aa"),
          Map.entry(
              "V1029__publication_operation_inventory_v2.sql",
              "339ceba9b01c7215ca73a39851e4c1da2a6c0b32f86e6dc539dad83731a1c353"),
          Map.entry(
              "V1030__world_publication_inventory_projection_precedence.sql",
              "d42e3c8959793d0908386068bf52806ef9fefd07068d296b6ffe00dd9079b36a"),
          Map.entry(
              "V1031__publication_account_order_projection.sql",
              "c5fcd5dbca23e5f427d0ad04e6d1484f88784c81c9bcbf8432f269430bd2c993"),
          Map.entry(
              "V1032__world_selected_inbound_closure_declaration.sql",
              "011b926c50748670bbf3f4e113ea56c1cdd514252557c08ea6632eb96e9378df"),
          Map.entry(
              "V1033__world_selected_publication_inventory_schema_v2.sql",
              "cceacb2d57a4875efff197a4bf2c89920cc11a7c606d878478270239ad748654"),
          Map.entry(
              "V1034__world_selected_closure_schema4_guards.sql",
              "fe07f9a870094d8cb3b748095bc0a0cb4be6d7d3958a59a653af1b5a737a4b40"),
          Map.entry(
              "V1035__world_start_session_execution_terminal_fence.sql",
              "a7931633a6e1c5ab03e12cc4026b543c8e64fa4c894f5d5f5fbe343c3c5a24be"),
          Map.entry(
              "V1036__world_original_start_session_attempt_admission.sql",
              "c627a2ffbb7cac690de6abbb07d75911db3aba50abdf4d9924c81b4fa95b7d7c"),
          Map.entry(
              "V1037__world_launch_captured_catalog_identity.sql",
              "c714e5b4c6a01a3d5d713a399d4dc33e2cf4daae4f0abf52015a42a3669e39d5"),
          Map.entry(
              "V1038__original_start_session_protected_activation.sql",
              "030e9990884f08c8e83e133bc4eb315c114e662bbb81a96f9f310563bcfd3a50"),
          Map.entry(
              "V1039__canonical_activation_preparation_schema.sql",
              "b744728b0cda73934bcb69fb6cd4c07c1cb50e516bf11cbd4e218e396017b875"),
          Map.entry(
              "V1040__world_run_owned_fixture_canonical_association.sql",
              "5707339f2f028df888a181b34864acfc87a4a06bc76a5d4c74200a0fa47d2a60"),
          Map.entry(
              "V1041__world_run_owned_fixed_preset_preparation.sql",
              "c702cbb04c60f07fdf319c05a3f14f155c01ae8b0f1c9f5830ca152d5be5fbc4"),
          Map.entry(
              "V1042__world_canonical_association_required_field_checks.sql",
              "670e8c82e4a736a5e645ce3ebb3ee2fb5692d996080b473ec5055885c4d73ebb"),
          Map.entry(
              "V1042.1__world_execution_terminal_service_schema.sql",
              "d64c9ad97a4af81d6fddc4c44da7dc4e9afd87b27e905764094f1f37c7c7bd70"),
          Map.entry(
              "V1042.2__world_fixed_preset_read_transaction.sql",
              "4edc9508e967a7fd0c367e00abab4d9694c5dfbc6c5474aaeda9b1eb561c70aa"),
          Map.entry(
              "V1042.3__world_fixture_row_mutation_diagnostic.sql",
              "7e8e2d531c693d5856ee808c26f7c910d1117fbddf8a9044784b10d4372280f5"),
          Map.entry(
              "V1042.4__world_fixture_association_owner_copy_checks.sql",
              "47d443cd8cf2aa74566476575a96faf7a69466daac2324deb2be4f88095b1c60"),
          Map.entry(
              "V1042.5__world_fixed_preset_complete_room_readback.sql",
              "b32bf71e51132168f385ef6b5042c70d99587ab26ab73927234bda03a66464b8"),
          Map.entry(
              "V1042.6__world_terminal_binding_and_location_operation_checks.sql",
              "87b0c67affa696bda5f2bfafdf533405b90cea01b0c2a5a7de8f79f4ff8eca80"),
          Map.entry(
              "V1007.1__world_restore_stable_legacy_update_fastpath.sql",
              "56efb5521ba235ce413caa8ed6ce54dad2c169064f9478e1d31bf1dd869743ed"),
          Map.entry(
              "V1009.1__world_restore_stable_legacy_update_fastpath.sql",
              "f69c64e8ed47714ccf2ac5548562152f5ee5f64a8b1f0ffaf68c6c5d49f20dad"));

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(postgres);
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "world_management_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
  }

  @Autowired private DSLContext dsl;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private ObjectMapper objectMapper;

  @MockitoBean private GrpcServerLifecycle grpcServerLifecycle;

  @MockitoBean(enforceOverride = true)
  private GrpcGameSessionInitialAdmissionBindProofClient bindProofClient;

  @MockitoBean private GameDesignClient gameDesignClient;
  @MockitoBean private GameSessionClient gameSessionClient;
  @MockitoBean private EntityManagementClient entityManagementClient;

  private Context controlledPeerContext;
  private Context previousPeerContext;
  private WorldRuntimeInstallationRegistry controlledInstallation;

  @BeforeEach
  void attachControlledGsContext() {
    // Stipulated certificate/principal data is not an actual TLS handshake or producer proof.
    GrpcPeerCertificateEvidence certificate = mock(GrpcPeerCertificateEvidence.class);
    when(certificate.leafSha256()).thenReturn("a".repeat(64));
    controlledPeerContext =
        Context.ROOT
            .withValue(
                GrpcPeerIdentity.CONTEXT_KEY,
                new GrpcPeerIdentity(
                    "spiffe://firemud/ns/dev/sa/game-session-service",
                    "dev",
                    "game-session-service"))
            .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, certificate);
    previousPeerContext = controlledPeerContext.attach();
    controlledInstallation = registerControlledInstallation(false);
  }

  @AfterEach
  void detachControlledGsContext() {
    controlledPeerContext.detach(previousPeerContext);
  }

  @Test
  void freshDefaultHistoryRetainsLiteralProtectedArtifactsAndNumericFrontier() throws Exception {
    Path root = repositoryRoot();
    Path world = root.resolve("services/world-management-service/src/main/resources/db/migration");
    Path saga = root.resolve("services/common-saga/src/main/resources/db/migration/saga");
    for (var artifacts : List.of(PARENT_MIGRATIONS, PROTECTED_ARTIFACTS))
      for (var artifact : artifacts.entrySet()) {
        Path file = world.resolve(artifact.getKey());
        if (!Files.exists(file)) file = saga.resolve(artifact.getKey());
        assertThat(
                HexFormat.of()
                    .formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
            .as("literal migration %s", artifact.getKey())
            .isEqualTo(artifact.getValue());
      }
    var configured =
        migration(dataSource("world_management_service"), "world_management_service", null);
    assertThat(configured.getConfiguration().isOutOfOrder()).isFalse();
    configured.validate();
    int resolvedVersionedCount = resolvedVersionedMigrationCount(configured);
    assertThat(versions(dsl)).hasSize(resolvedVersionedCount);
    assertThat(versions(dsl).subList(34, 40))
        .containsExactly("1003", "1004", "1005", "1006", "1007", "1007.1");
    assertThat(versions(dsl).subList(40, resolvedVersionedCount))
        .containsExactlyElementsOf(remainingVersions());
    assertThat(
            dsl.fetch(
                    "SELECT catalog_epoch FROM world_runtime_family_catalog_epoch"
                        + " ORDER BY catalog_epoch")
                .getValues(0, Long.class))
        .containsExactlyElementsOf(LongStream.rangeClosed(1, 29).boxed().toList());
    // Other tests commit immutable movement receipts into the shared application schema.
    // Prove the empty migration result against independently migrated storage instead.
    String freshSchema = "world_movement_fresh_" + UUID.randomUUID().toString().replace("-", "");
    var freshSource = dataSource(freshSchema);
    migration(freshSource, freshSchema, null).migrate();
    var fresh = DSL.using(freshSource, SQLDialect.POSTGRES);
    assertThat(fresh.fetchCount(DSL.table(DSL.name(freshSchema, "world_player_movement_receipt"))))
        .isZero();
  }

  @Test
  void packageOwnerRejectsMissingWrongNamespaceServiceAndLeafBeforeUpstreamOrSqlEffects() {
    var evidence = controlledEvidence();
    var upstreamReads = new AtomicInteger();
    var owner = nativeService(evidence, upstreamReads);
    var original = allRows(dsl);
    List<Context> denied = new ArrayList<>();
    denied.add(Context.ROOT);
    for (var selector :
        List.of(
            List.of(
                "spiffe://firemud/ns/dev/sa/entity-management-service",
                "dev",
                "entity-management-service",
                "a".repeat(64)),
            List.of(
                "spiffe://firemud/ns/other/sa/game-session-service",
                "other",
                "game-session-service",
                "a".repeat(64)),
            List.of(
                "spiffe://firemud/ns/dev/sa/game-session-service",
                "dev",
                "game-session-service",
                "d".repeat(64)))) {
      var certificate = mock(GrpcPeerCertificateEvidence.class);
      when(certificate.leafSha256()).thenReturn(selector.get(3));
      denied.add(
          Context.ROOT
              .withValue(
                  GrpcPeerIdentity.CONTEXT_KEY,
                  new GrpcPeerIdentity(selector.get(0), selector.get(1), selector.get(2)))
              .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, certificate));
    }
    for (Context context : denied) {
      var previous = context.attach();
      try {
        assertThatThrownBy(() -> RunOwnedWorldFixtureLifecycleTestFactory.prepare(owner, evidence))
            .isInstanceOf(SecurityException.class);
      } finally {
        context.detach(previous);
      }
    }
    assertThat(upstreamReads.get()).isZero();
    assertThat(allRows(dsl)).isEqualTo(original);
  }

  @Test
  void packageOwnerPreparationRestartAndFreshObservationRetainAllRowsAndXmin() {
    var evidence = controlledEvidence();
    var prepared = prepareWithInstallation(nativeService(evidence), evidence);
    assertThat(prepared.status()).isEqualTo("PREPARING");
    assertThat(prepared.lifecycleEpoch()).isEqualTo(1L);
    var gameSession = evidence.gameSessionAssociation();
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    var worldPrivateKeys = association.worldPrivateKeys();
    assertThat(prepared.tenantId()).isEqualTo(gameSession.gameSessionTenantId());
    assertThat(prepared.gameInstanceId()).isEqualTo(gameSession.gameInstanceId());
    assertThat(prepared.versionId()).isEqualTo(evidence.launchDescriptor().versionId());
    // The echoes and the storage keys come from independent owners. Their numeric values
    // can coincide, so assert each projection against its own authority and bind the stored row
    // to the exact canonical tenant and instance rather than relying on accidental inequality.
    var storedWorldKeys =
        dsl.fetchSingle(
            "SELECT tenant_id, game_instance_id, version_id, canonical_tenant_id, "
                + "canonical_game_instance_id FROM world_instance WHERE id = ?",
            association.worldInstanceId());
    assertThat(storedWorldKeys.get("canonical_tenant_id", UUID.class))
        .isEqualTo(association.identity().canonicalTenantId());
    assertThat(storedWorldKeys.get("canonical_game_instance_id", UUID.class))
        .isEqualTo(gameSession.gameInstanceUuid());
    assertThat(storedWorldKeys.get("tenant_id", Long.class)).isEqualTo(worldPrivateKeys.tenantId());
    assertThat(storedWorldKeys.get("game_instance_id", Long.class))
        .isEqualTo(worldPrivateKeys.gameInstanceId());
    assertThat(storedWorldKeys.get("version_id", Long.class))
        .isEqualTo(worldPrivateKeys.versionId());
    assertThat(
            scalarLong(
                "SELECT row_version FROM world_instance WHERE id = ?",
                association.worldInstanceId()))
        .isZero();
    assertPresetContent(association);
    assertSqlState(
        () ->
            dsl.execute(
                "UPDATE region_instance SET operational_region_id = ? WHERE world_instance_id = ?",
                UUID.randomUUID(),
                association.worldInstanceId()),
        "23514",
        "operational assignment tuple is immutable");
    var original = allRows(dsl);
    var fresh = RunOwnedWorldFixtureEvidenceTestFixtures.freshObservation(evidence);
    var replay = prepareWithInstallation(nativeService(fresh), fresh);
    assertThat(replay).isEqualTo(prepared);
    assertThat(replay.tenantId()).isEqualTo(gameSession.gameSessionTenantId());
    assertThat(replay.gameInstanceId()).isEqualTo(gameSession.gameInstanceId());
    assertThat(replay.versionId()).isEqualTo(evidence.launchDescriptor().versionId());
    assertThat(
            dsl.fetchSingle(
                    "SELECT tenant_id, game_instance_id, version_id FROM world_instance WHERE id ="
                        + " ?",
                    association.worldInstanceId())
                .intoMap())
        .containsEntry("tenant_id", worldPrivateKeys.tenantId())
        .containsEntry("game_instance_id", worldPrivateKeys.gameInstanceId())
        .containsEntry("version_id", worldPrivateKeys.versionId());
    assertThat(allRows(dsl)).isEqualTo(original);
    var changed = RunOwnedWorldFixtureEvidenceTestFixtures.changedReceiptBytes(evidence);
    assertThatThrownBy(
            () -> RunOwnedWorldFixtureLifecycleTestFactory.prepare(nativeService(changed), changed))
        .isInstanceOf(
            WorldCanonicalInstanceAssociationRepository.RegistrationConflictException.class);
    var second = RunOwnedWorldFixtureEvidenceTestFixtures.secondAssignment(evidence);
    assertThatThrownBy(
            () -> RunOwnedWorldFixtureLifecycleTestFactory.prepare(nativeService(second), second))
        .isInstanceOf(
            WorldCanonicalInstanceAssociationRepository.RegistrationConflictException.class);
    assertThat(allRows(dsl)).isEqualTo(original);
    assertNoPendingManifests(association.worldInstanceId());
  }

  @Test
  void fixtureAssociationRejectsEveryWorldCopyMismatchThroughTheOwnerTransaction() {
    var retainedEvidence = controlledEvidence();
    prepareWithInstallation(nativeService(retainedEvidence), retainedEvidence);

    var evidence = controlledEvidence();
    var sourceRepository = new WorldAuthoredSourceIntakeRepository(dsl);
    var versionRepository = new WorldAuthoredVersionIdentityRepository(dsl);
    var source =
        Objects.requireNonNull(
            ownerTransaction()
                .execute(status ->
                    sourceRepository.acceptFresh(
                        "dev", UUID.randomUUID(), evidence.sourceReceipt().sourceEvidence())));
    var state =
        AuthoredWorldVersionStateEvidence.create(
            new AuthoredWorldVersionStateEvidence.Request(
                1,
                "dev",
                UUID.randomUUID(),
                source.canonicalTenantId(),
                source.worldSlug(),
                source.sourceOperationId(),
                source.sourceEvidenceDigest(),
                evidence.launchDescriptor().versionId()),
            source.source(),
            evidence.gameSessionAssociation().canonicalVersionId(),
            VersionLifecycleState.VERSION_LIFECYCLE_STATE_PUBLISHED,
            evidence.launchDescriptor().versionStateEpoch());
    var version =
        Objects.requireNonNull(
            ownerTransaction().execute(status -> versionRepository.acceptFresh(source, state)));
    var gs = evidence.gameSessionAssociation();
    var descriptor = evidence.launchDescriptor();
    var request =
        new PreparedWorldInstanceRequest(
            gs.gameSessionTenantId(),
            gs.gameInstanceId(),
            descriptor.gameTemplateId(),
            evidence.capability().operationId(),
            descriptor.launchDescriptorId(),
            descriptor.versionId(),
            null,
            descriptor.runtimeFlagsJson(),
            descriptor.generationConfigRevision(),
            descriptor.releaseBundleId(),
            descriptor.publishedReleaseBundleRef(),
            descriptor.versionStateEpoch(),
            null);
    var associationRepository = associationRepository();
    var fenceRepository = new WorldDesignPublicationFenceRepository(dsl, sourceRepository);

    String schema = dsl.fetchSingle("SELECT current_schema()").get(0, String.class);
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    String functionName = "world_test_fixture_copy_mutation_" + suffix;
    String triggerName = "trg_world_canonical_instance_association_01_test_copy_" + suffix;
    String function = DSL.name(schema, functionName).toString();
    String associationTable = DSL.name(schema, "world_canonical_instance_association").toString();
    String createFunction =
        """
        CREATE FUNCTION __test_function__() RETURNS TRIGGER
        LANGUAGE plpgsql
        AS $test$
        DECLARE
            mismatch_field TEXT := current_setting('world.fixture_copy_mismatch_field', TRUE);
        BEGIN
            IF TG_OP = 'INSERT' AND NEW.schema_version = 3
                AND NEW.canonical_authority_kind = 'RUN_OWNED_FIXTURE'
                AND mismatch_field IS NOT NULL THEN
                CASE mismatch_field
                    WHEN 'canonical_realm_id' THEN NEW.canonical_realm_id := pg_catalog.gen_random_uuid();
                    WHEN 'catalog_revision' THEN NEW.catalog_revision := NEW.catalog_revision + 1;
                    WHEN 'playtest_lifecycle_id' THEN NEW.playtest_lifecycle_id := pg_catalog.gen_random_uuid();
                    WHEN 'playtest_state_generation' THEN NEW.playtest_state_generation := COALESCE(NEW.playtest_state_generation, 0) + 1;
                    WHEN 'script_patch_version' THEN NEW.script_patch_version := COALESCE(NEW.script_patch_version, 'fixture-copy-mismatch') || '-mutated';
                    WHEN 'runtime_flags_json' THEN NEW.runtime_flags_json := NEW.runtime_flags_json || ' ';
                    WHEN 'generation_config_revision' THEN NEW.generation_config_revision := NEW.generation_config_revision || '-mutated';
                    WHEN 'release_bundle_id' THEN NEW.release_bundle_id := NEW.release_bundle_id + 1;
                    WHEN 'published_release_bundle_ref' THEN NEW.published_release_bundle_ref := NEW.published_release_bundle_ref || '-mutated';
                    WHEN 'remap_set_id' THEN NEW.remap_set_id := COALESCE(NEW.remap_set_id, 'fixture-copy-mismatch') || '-mutated';
                    ELSE RAISE EXCEPTION 'Unknown fixture copy mutation field';
                END CASE;
            END IF;
            RETURN NEW;
        END;
        $test$
        """
            .replace("__test_function__", function);
    String trigger =
        "CREATE TRIGGER "
            + DSL.name(triggerName)
            + " BEFORE INSERT ON "
            + associationTable
            + " FOR EACH ROW EXECUTE FUNCTION "
            + function
            + "()";

    try {
      dsl.execute(createFunction);
      dsl.execute(trigger);
      var beforeInsertTriggers =
          dsl.fetch(
                  "SELECT tgname FROM pg_trigger WHERE tgrelid = ?::REGCLASS "
                      + "AND NOT tgisinternal AND (tgtype & 7) = 7 ORDER BY tgname",
                  associationTable)
              .getValues(0, String.class);
      String executionGuard = "trg_world_canonical_instance_association_00_execution";
      String ownerCopyValidator = "trg_world_canonical_instance_association_exact_insert";
      assertThat(beforeInsertTriggers)
          .as("real manifest guard, injected row mutation, then owner-copy validator")
          .contains(executionGuard, triggerName, ownerCopyValidator);
      assertThat(beforeInsertTriggers.indexOf(executionGuard))
          .isLessThan(beforeInsertTriggers.indexOf(triggerName));
      assertThat(beforeInsertTriggers.indexOf(triggerName))
          .isLessThan(beforeInsertTriggers.indexOf(ownerCopyValidator));

      controlledInstallation.withLaunchOwners(
          evidence.gameSessionAssociation().gameInstanceUuid(), () -> null);
      var originalRows = allRows(dsl);
      for (String field :
          List.of(
              "canonical_realm_id",
              "catalog_revision",
              "playtest_lifecycle_id",
              "playtest_state_generation",
              "script_patch_version",
              "runtime_flags_json",
              "generation_config_revision",
              "release_bundle_id",
              "published_release_bundle_ref",
              "remap_set_id")) {
        assertSqlState(
            () ->
                ownerTransaction(evidence)
                    .executeWithoutResult(status -> {
                      dsl.fetchOne(
                          "SELECT set_config('world.fixture_copy_mismatch_field', ?, TRUE)", field);
                      fenceRepository.lockOpen(binding(source, version));
                      associationRepository.allocateRunOwnedFixtureInOwnerTransaction(
                          evidence, request, source, version);
                    }),
            "23514",
            "Run-owned fixture association differs from its exact World, source, Version, or GS"
                + " owner readback");
        assertThat(allRows(dsl))
            .as("original rows and xmin after %s owner-copy mismatch", field)
            .isEqualTo(originalRows);
      }
    } finally {
      dsl.execute("DROP TRIGGER IF EXISTS " + DSL.name(triggerName) + " ON " + associationTable);
      dsl.execute("DROP FUNCTION IF EXISTS " + function + "()");
    }
  }

  @Test
  void racingActualPackageOwnersConvergeOneOriginalAllocation() throws Exception {
    var evidence = controlledEvidence();
    var firstOwner = nativeService(evidence);
    var secondOwner = nativeService(evidence);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<WorldInstanceLifecycleSnapshotDto> first =
          executor.submit(() ->
              withControlledPeer(() -> {
                ready.countDown();
                await(release);
                return prepareWithInstallation(firstOwner, evidence);
              }));
      Future<WorldInstanceLifecycleSnapshotDto> second =
          executor.submit(() ->
              withControlledPeer(() -> {
                ready.countDown();
                await(release);
                return prepareWithInstallation(secondOwner, evidence);
              }));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      release.countDown();
      assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(second.get(30, TimeUnit.SECONDS));
    } finally {
      release.countDown();
    }
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_canonical_instance_association WHERE"
                    + " control_plane_request_id = ?",
                evidence.capability().operationId()))
        .isEqualTo(1L);
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    assertPresetContent(association);
    assertNoPendingManifests(association.worldInstanceId());
  }

  @Test
  void actualOwnerRollbackLeavesNoAllocationTopologyResultOrManifest() {
    var evidence = controlledEvidence();
    var sourceOwner = new WorldAuthoredSourceIntakeRepository(dsl);
    var versionOwner = new WorldAuthoredVersionIdentityRepository(dsl);
    var intake =
        ownerTransaction()
            .execute(status ->
                sourceOwner.acceptFresh(
                    "dev", UUID.randomUUID(), evidence.sourceReceipt().sourceEvidence()));
    var state =
        AuthoredWorldVersionStateEvidence.create(
            new AuthoredWorldVersionStateEvidence.Request(
                1,
                "dev",
                UUID.randomUUID(),
                intake.canonicalTenantId(),
                intake.worldSlug(),
                intake.sourceOperationId(),
                intake.sourceEvidenceDigest(),
                evidence.launchDescriptor().versionId()),
            intake.source(),
            evidence.gameSessionAssociation().canonicalVersionId(),
            VersionLifecycleState.VERSION_LIFECYCLE_STATE_PUBLISHED,
            evidence.launchDescriptor().versionStateEpoch());
    var version = ownerTransaction().execute(status -> versionOwner.acceptFresh(intake, state));
    controlledInstallation.withLaunchOwners(
        evidence.gameSessionAssociation().gameInstanceUuid(), () -> null);
    var original = allRows(dsl);
    assertThatThrownBy(() ->
            ownerTransaction(evidence)
                .executeWithoutResult(status -> {
                  new WorldDesignPublicationFenceRepository(dsl, sourceOwner)
                      .lockOpen(binding(intake, version));
                  var allocated =
                      associationRepository()
                          .allocateRunOwnedFixtureInOwnerTransaction(
                              evidence,
                              RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence),
                              intake,
                              version);
                  RunOwnedWorldFixedPresetResources.materialize(
                      dsl,
                      evidence,
                      RunOwnedWorldFixedPresetResources.plan(allocated, intake, version),
                      allocated.worldInstanceId(),
                      allocated.worldPrivateKeys().gameInstanceId());
                  throw new IllegalStateException(
                      "controlled failure after actual topology writes");
                }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("controlled failure after actual topology writes");
    assertThat(allRows(dsl)).isEqualTo(original);
    // PostgreSQL sequences are nontransactional; this compares all rows/xmin and manifests.
  }

  @Test
  void actualFixtureMaterializationRetainsUnderOwnerSavepoint() {
    var evidence = controlledEvidence();
    var sourceOwner = new WorldAuthoredSourceIntakeRepository(dsl);
    var versionOwner = new WorldAuthoredVersionIdentityRepository(dsl);
    var intake =
        ownerTransaction()
            .execute(status ->
                sourceOwner.acceptFresh(
                    "dev", UUID.randomUUID(), evidence.sourceReceipt().sourceEvidence()));
    var state =
        AuthoredWorldVersionStateEvidence.create(
            new AuthoredWorldVersionStateEvidence.Request(
                1,
                "dev",
                UUID.randomUUID(),
                intake.canonicalTenantId(),
                intake.worldSlug(),
                intake.sourceOperationId(),
                intake.sourceEvidenceDigest(),
                evidence.launchDescriptor().versionId()),
            intake.source(),
            evidence.gameSessionAssociation().canonicalVersionId(),
            VersionLifecycleState.VERSION_LIFECYCLE_STATE_PUBLISHED,
            evidence.launchDescriptor().versionStateEpoch());
    var version = ownerTransaction().execute(status -> versionOwner.acceptFresh(intake, state));
    var fixtureAssociations =
        new WorldCanonicalInstanceAssociationRepository(
            dsl, new WorldCompleteLaunchBindingRepository(dsl), sourceOwner, versionOwner);
    var fixtureFence = new WorldDesignPublicationFenceRepository(dsl, sourceOwner);
    var fixtureRequest = RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence);
    var allocatedFixture =
        ownerTransaction(evidence)
            .execute(status -> {
              fixtureFence.lockOpen(binding(intake, version));
              return fixtureAssociations.allocateRunOwnedFixtureInOwnerTransaction(
                  evidence, fixtureRequest, intake, version);
            });
    var fixtureAssociation =
        fixtureAssociations.readRunOwnedFixtureAssociation(evidence, fixtureRequest);
    var fixturePlan = RunOwnedWorldFixedPresetResources.plan(fixtureAssociation, intake, version);
    assertThatThrownBy(() ->
            ownerTransaction(evidence)
                .execute(status ->
                    fixtureAssociations.activateRunOwnedFixtureInOwnerTransaction(
                        fixtureAssociation, 1L, 0L)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("fixture activation requires retained preparation");
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_run_owned_fixture_activation WHERE world_instance_id ="
                    + " ?",
                allocatedFixture.worldInstanceId()))
        .isZero();
    assertThat(
            dsl.fetchSingle(
                    "SELECT status FROM world_instance WHERE id = ?",
                    allocatedFixture.worldInstanceId())
                .get(0, String.class))
        .isEqualTo("PREPARING");
    var savepoint = new TransactionTemplate(transactionManager);
    savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    savepoint.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

    var materialized =
        ownerTransaction(evidence)
            .execute(status -> {
              var result =
                  savepoint.execute(nestedStatus ->
                      RunOwnedWorldFixedPresetResources.materialize(
                          dsl,
                          evidence,
                          fixturePlan,
                          allocatedFixture.worldInstanceId(),
                          allocatedFixture.worldPrivateKeys().gameInstanceId()));
              var preparationStamp =
                  dsl.fetchSingle(
                      "SELECT p.preparation_inserted_full_xid::text, p.xmin::text, "
                          + "pg_current_xact_id()::text, "
                          + "(txid_current() % 4294967296)::text "
                          + "FROM world_canonical_instance_preparation p "
                          + "WHERE p.world_instance_id = ?",
                      allocatedFixture.worldInstanceId());
              assertThat(preparationStamp.get(0, String.class))
                  .as("the BEFORE INSERT server stamp records the top-level full XID")
                  .isEqualTo(preparationStamp.get(2, String.class));
              assertThat(preparationStamp.get(1, String.class))
                  .as("the row inserted beneath the owner savepoint keeps its child xmin")
                  .isNotEqualTo(preparationStamp.get(3, String.class));
              return result;
            });
    assertThat(materialized).isNotNull();
    assertThat(materialized.regionCount()).isEqualTo(1);
    assertThat(materialized.zoneCount()).isEqualTo(1);
    assertThat(materialized.roomCount()).isEqualTo(2);
    assertThat(materialized.exitCount()).isEqualTo(2);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_canonical_instance_preparation "
                    + "WHERE world_instance_id = ?",
                allocatedFixture.worldInstanceId()))
        .isEqualTo(1L);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_canonical_instance_preparation_execution_manifest "
                    + "WHERE fixture_world_instance_id = ?",
                allocatedFixture.worldInstanceId()))
        .isZero();
    assertNoPendingManifests(allocatedFixture.worldInstanceId());
  }

  @Test
  void retainedFixtureActivationReplaysWithoutReacquiringInstallation() throws Exception {
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    prepareWithInstallation(service, evidence);
    var committed =
        RunOwnedWorldFixtureLifecycleTestFactory.activate(
            service, evidence, controlledInstallation, 1L);
    assertThat(committed.status()).isEqualTo("ACTIVE");
    assertThat(committed.lifecycleEpoch()).isEqualTo(2L);
    assertThat(RunOwnedWorldFixtureLifecycleTestFactory.activate(service, evidence, null, 1L))
        .isEqualTo(committed);
  }

  @Test
  void registeredPrepareRecoversActiveCommittedBeforeInstallationRefusal() throws Exception {
    var evidence = controlledEvidence();
    var activationOwner = nativeService(evidence);
    assertThat(prepareWithInstallation(activationOwner, evidence).status()).isEqualTo("PREPARING");
    var provider = mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class);
    when(provider.isEnabled()).thenReturn(true);
    when(provider.requireAuthenticatedEvidence()).thenReturn(evidence);
    var upstreamReads = new AtomicInteger();
    var retryOwner = nativeService(evidence, upstreamReads, provider);
    var temporarilyUnavailable = mock(WorldRuntimeInstallationRegistry.class);
    var committedRows =
        new java.util.concurrent.atomic.AtomicReference<Map<String, List<String>>>();
    var committedAllocation =
        new java.util.concurrent.atomic.AtomicReference<WorldInstanceLifecycleSnapshotDto>();
    when(temporarilyUnavailable.register())
        .thenAnswer(invocation -> {
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          var active =
              RunOwnedWorldFixtureLifecycleTestFactory.activate(
                  activationOwner, evidence, controlledInstallation, 1L);
          assertThat(active.status()).isEqualTo("ACTIVE");
          assertThat(active.lifecycleEpoch()).isEqualTo(2L);
          committedAllocation.set(active);
          committedRows.set(allRows(dsl));
          throw new WorldRuntimeInstallationRegistry.RegistryUnavailableException(
              "test installation temporarily unavailable");
        });

    var replay =
        withControlledPeer(() ->
            RunOwnedWorldFixtureLifecycleTestFactory.prepareRegistered(
                retryOwner, evidence, temporarilyUnavailable));

    verify(temporarilyUnavailable).register();
    org.mockito.Mockito.verifyNoMoreInteractions(temporarilyUnavailable);
    assertThat(upstreamReads.get()).isZero();
    assertThat(replay.status()).isEqualTo("ACTIVE");
    assertThat(replay.lifecycleEpoch()).isEqualTo(2L);
    var committed = committedAllocation.get();
    assertThat(committed).isNotNull();
    assertThat(replay.tenantId()).isEqualTo(committed.tenantId());
    assertThat(replay.gameInstanceId()).isEqualTo(committed.gameInstanceId());
    assertThat(replay.versionId()).isEqualTo(committed.versionId());
    assertThat(allRows(dsl)).isEqualTo(committedRows.get());
  }

  @Test
  void registeredPrepareReplaysOnlyExactCommittedActiveWithoutInstallation() {
    var evidence = controlledEvidence();
    var provider = mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class);
    when(provider.isEnabled()).thenReturn(true);
    when(provider.requireAuthenticatedEvidence()).thenReturn(evidence);
    var instances = org.mockito.Mockito.spy(new WorldInstanceRepository(dsl));
    var service = nativeService(evidence, new AtomicInteger(), provider, instances);
    var grpc =
        new WorldManagementGrpcService(
            null,
            null,
            new WorldInstanceActivationServiceImpl(service, Optional.empty(), null, null),
            null,
            null,
            null,
            null,
            new SimpleMeterRegistry(),
            objectMapper,
            "dev");
    var fixture = RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence);
    var request =
        PrepareWorldInstanceRequest.newBuilder()
            .setTenantId(Long.toString(fixture.tenantId()))
            .setGameInstanceId(Long.toString(fixture.gameInstanceId()))
            .setGameTemplateId(Long.toString(fixture.gameTemplateId()))
            .setControlPlaneRequestId(fixture.controlPlaneRequestId())
            .setLaunchDescriptorId(fixture.launchDescriptorId())
            .setVersionId(Long.toString(fixture.versionId()))
            .setRuntimeFlagsJson(fixture.runtimeFlagsJson())
            .setGenerationConfigRevision(fixture.generationConfigRevision())
            .setReleaseBundleId(Long.toString(fixture.releaseBundleId()))
            .setPublishedReleaseBundleRef(fixture.publishedReleaseBundleRef())
            .setVersionStateEpoch(fixture.versionStateEpoch())
            .build();

    var absentRows = allRows(dsl);
    assertRegisteredPrepareUnavailable(grpc, request);
    assertThat(allRows(dsl)).isEqualTo(absentRows);

    assertThat(prepareWithInstallation(service, evidence).status()).isEqualTo("PREPARING");
    var preparingRows = allRows(dsl);
    assertRegisteredPrepareUnavailable(grpc, request);
    assertThat(allRows(dsl)).isEqualTo(preparingRows);

    var preparingId =
        associationRepository().readRunOwnedFixtureAssociation(evidence, fixture).worldInstanceId();
    var preparing = instances.findById(preparingId);
    org.mockito.Mockito.doReturn(preparing)
        .doThrow(
            new org.jooq.exception.DataAccessException(
                "fixture recovery read failed", new java.sql.SQLException("fixture data", "22000")))
        .when(instances)
        .findById(preparingId);
    var failedRecovery = registeredPrepareResponse(grpc, request);
    assertThat(failedRecovery.getError().getCode()).isEqualTo("INTERNAL");
    assertThat(failedRecovery.hasWorldInstance()).isFalse();
    assertThat(allRows(dsl)).isEqualTo(preparingRows);
    org.mockito.Mockito.doCallRealMethod().when(instances).findById(preparingId);

    var committed =
        RunOwnedWorldFixtureLifecycleTestFactory.activate(
            nativeService(evidence), evidence, controlledInstallation, 1L);
    assertThat(committed.status()).isEqualTo("ACTIVE");
    var activeRows = allRows(dsl);

    var replay = registeredPrepareResponse(grpc, request);
    assertThat(replay.hasError()).isFalse();
    assertThat(replay.getWorldInstance().getTenantId()).isEqualTo(request.getTenantId());
    assertThat(replay.getWorldInstance().getGameInstanceId())
        .isEqualTo(request.getGameInstanceId());
    assertThat(replay.getWorldInstance().getVersionId()).isEqualTo(request.getVersionId());
    assertThat(replay.getWorldInstance().getStatus())
        .isEqualTo(WorldInstanceLifecycleStatus.WORLD_INSTANCE_LIFECYCLE_STATUS_ACTIVE);
    assertThat(replay.getWorldInstance().getLifecycleEpoch())
        .isEqualTo(committed.lifecycleEpoch())
        .isEqualTo(2L);
    assertThat(replay.getWorldInstance().getVersionStateEpoch())
        .isEqualTo(committed.versionStateEpoch());
    assertThat(registeredPrepareResponse(grpc, request)).isEqualTo(replay);

    var differentVersion =
        request.toBuilder().setVersionStateEpoch(request.getVersionStateEpoch() + 1).build();
    var refused = registeredPrepareResponse(grpc, differentVersion);
    assertThat(refused.hasError()).isTrue();
    assertThat(refused.getError().getCode()).isEqualTo("RUN_OWNED_WORLD_LAUNCH_EVIDENCE_MISMATCH");
    assertThat(refused.hasWorldInstance()).isFalse();
    assertThat(allRows(dsl)).isEqualTo(activeRows);

    var rowId =
        associationRepository().readRunOwnedFixtureAssociation(evidence, fixture).worldInstanceId();
    var connectionLoss =
        new org.jooq.exception.DataAccessException(
            "fixture connection detail", new java.sql.SQLException("fixture connect", "08006"));
    var nonconnection =
        new org.jooq.exception.DataAccessException(
            "fixture owner detail", new java.sql.SQLException("fixture result", "22000"));
    org.mockito.Mockito.doThrow(connectionLoss, nonconnection).when(instances).findById(rowId);
    var unavailable = registeredPrepareFailure(grpc, request);
    assertThat(unavailable.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(unavailable.getDescription())
        .isEqualTo("World fixture storage temporarily unavailable");
    var internal = registeredPrepareResponse(grpc, request);
    assertThat(internal.hasError()).isTrue();
    assertThat(internal.hasWorldInstance()).isFalse();
    assertThat(internal.getError().getCode()).isEqualTo("INTERNAL");

    var activate =
        ActivatePreparedWorldInstanceRequest.newBuilder()
            .setTenantId(request.getTenantId())
            .setGameInstanceId(request.getGameInstanceId())
            .setExpectedLifecycleEpoch(1L)
            .build();
    org.mockito.Mockito.doThrow(connectionLoss, nonconnection).when(instances).findById(rowId);
    StreamObserver<ActivatePreparedWorldInstanceResponse> unavailableActivate = mock();
    grpc.activatePreparedWorldInstance(activate, unavailableActivate);
    ArgumentCaptor<Throwable> activationError = ArgumentCaptor.forClass(Throwable.class);
    verify(unavailableActivate).onError(activationError.capture());
    var activationStatus = Status.fromThrowable(activationError.getValue());
    assertThat(activationStatus.getCode()).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(activationStatus.getDescription())
        .isEqualTo("World fixture storage temporarily unavailable");
    verifyNoMoreInteractions(unavailableActivate);

    StreamObserver<ActivatePreparedWorldInstanceResponse> internalActivate = mock();
    grpc.activatePreparedWorldInstance(activate, internalActivate);
    ArgumentCaptor<ActivatePreparedWorldInstanceResponse> internalResult =
        ArgumentCaptor.forClass(ActivatePreparedWorldInstanceResponse.class);
    verify(internalActivate).onNext(internalResult.capture());
    verify(internalActivate).onCompleted();
    verifyNoMoreInteractions(internalActivate);
    assertThat(internalResult.getValue().hasWorldInstance()).isFalse();
    assertThat(internalResult.getValue().getError().getCode()).isEqualTo("INTERNAL");
    assertThat(allRows(dsl)).isEqualTo(activeRows);
  }

  private static void assertRegisteredPrepareUnavailable(
      WorldManagementGrpcService grpc, PrepareWorldInstanceRequest request) {
    assertThat(registeredPrepareFailure(grpc, request).getCode())
        .isEqualTo(Status.Code.UNAVAILABLE);
  }

  private static Status registeredPrepareFailure(
      WorldManagementGrpcService grpc, PrepareWorldInstanceRequest request) {
    StreamObserver<PrepareWorldInstanceResponse> observer = mock();
    grpc.prepareWorldInstance(request, observer);
    ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
    verify(observer).onError(error.capture());
    verifyNoMoreInteractions(observer);
    return Status.fromThrowable(error.getValue());
  }

  private static PrepareWorldInstanceResponse registeredPrepareResponse(
      WorldManagementGrpcService grpc, PrepareWorldInstanceRequest request) {
    StreamObserver<PrepareWorldInstanceResponse> observer = mock();
    grpc.prepareWorldInstance(request, observer);
    ArgumentCaptor<PrepareWorldInstanceResponse> result =
        ArgumentCaptor.forClass(PrepareWorldInstanceResponse.class);
    verify(observer).onNext(result.capture());
    verify(observer).onCompleted();
    verifyNoMoreInteractions(observer);
    return result.getValue();
  }

  @Test
  void fixtureActivationCommitsExactReceiptUnderOwnerSavepoint() {
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    prepareWithInstallation(service, evidence);
    var repository = associationRepository();
    var association =
        repository.readRunOwnedFixtureAssociation(
            evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    var savepoint = new TransactionTemplate(transactionManager);
    savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    savepoint.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

    var activated =
        ownerTransaction(evidence)
            .execute(status -> {
              var result =
                  savepoint.execute(nestedStatus ->
                      repository.activateRunOwnedFixtureInOwnerTransaction(association, 1L, 0L));
              var stamp =
                  dsl.fetchSingle(
                      "SELECT activation_inserted_full_xid::text, pg_current_xact_id()::text "
                          + "FROM world_run_owned_fixture_activation WHERE world_instance_id = ?",
                      association.worldInstanceId());
              assertThat(stamp.get(0, String.class)).isEqualTo(stamp.get(1, String.class));
              return result;
            });

    assertThat(activated).isTrue();
    var state =
        dsl.fetchSingle(
            "SELECT w.status, w.lifecycle_epoch, w.row_version, a.result_lifecycle_epoch, "
                + "a.result_row_version FROM world_instance w "
                + "JOIN world_run_owned_fixture_activation a ON a.world_instance_id = w.id "
                + "WHERE w.id = ?",
            association.worldInstanceId());
    assertThat(state.get(0, String.class)).isEqualTo("ACTIVE");
    assertThat(state.get(1, Long.class)).isEqualTo(2L).isEqualTo(state.get(3, Long.class));
    assertThat(state.get(2, Long.class)).isEqualTo(1L).isEqualTo(state.get(4, Long.class));
    ownerTransaction(evidence)
        .executeWithoutResult(status -> {
          assertThat(repository.hasRetainedFixtureActivationInOwnerTransaction(association, 1L))
              .isTrue();
          assertThat(repository.activateRunOwnedFixtureInOwnerTransaction(association, 1L, 0L))
              .isFalse();
          assertThat(repository.hasRetainedFixtureActivationInOwnerTransaction(association, 2L))
              .isTrue();
          assertThat(repository.activateRunOwnedFixtureInOwnerTransaction(association, 2L, 1L))
              .isFalse();
        });
  }

  @Test
  void fixtureActivationReceiptCannotCommitWithoutItsWorldTransition() {
    var evidence = controlledEvidence();
    prepareWithInstallation(nativeService(evidence), evidence);
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    long id = association.worldInstanceId();

    assertSqlState(
        () ->
            ownerTransaction(evidence)
                .executeWithoutResult(status -> {
                  assertThat(
                          dsl.execute(
                              "INSERT INTO world_run_owned_fixture_activation (world_instance_id, "
                                  + "canonical_game_instance_id, fixture_binding_sha256, expected_lifecycle_epoch, "
                                  + "expected_row_version, result_lifecycle_epoch, result_row_version) "
                                  + "SELECT id, canonical_game_instance_id, run_owned_fixture_binding_sha256, "
                                  + "lifecycle_epoch, row_version, lifecycle_epoch + 1, row_version + 1 "
                                  + "FROM world_instance WHERE id = ? AND status = 'PREPARING'",
                              id))
                      .isEqualTo(1);
                  // The valid receipt is visible to its transaction, but no lifecycle CAS occurs.
                  assertThat(
                          scalarLong(
                              "SELECT count(*) FROM world_run_owned_fixture_activation WHERE world_instance_id = ?",
                              id))
                      .isEqualTo(1L);
                  // Check the transition constraint independently of the deferred manifest guard.
                  dsl.execute(
                      "SET CONSTRAINTS trg_world_run_owned_fixture_activation_result IMMEDIATE");
                }),
        "23514",
        "Run-owned fixture activation requires its committed World transition");

    var retained =
        dsl.fetchSingle(
            "SELECT status, lifecycle_epoch, row_version FROM world_instance WHERE id = ?", id);
    assertThat(retained.get(0, String.class)).isEqualTo("PREPARING");
    assertThat(retained.get(1, Long.class)).isEqualTo(1L);
    assertThat(retained.get(2, Long.class)).isZero();
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_run_owned_fixture_activation WHERE world_instance_id = ?",
                id))
        .isZero();
  }

  @Test
  void privateFixtureCleanupRejectsWrongIdentityAndActiveLifecycleWithoutMutatingRows()
      throws Exception {
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    prepareWithInstallation(service, evidence);
    RunOwnedWorldFixtureLifecycleTestFactory.activate(
        service, evidence, controlledInstallation, 1L);
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    var identity = association.identity();
    var privateKeys = association.worldPrivateKeys();
    String cleanup =
        """
        SELECT * FROM world_cleanup_run_owned_fixed_preset(
            ?,?::varchar,?,?,?::varchar,?,?::varchar,?,?::varchar,?,?)
        """;
    long topologyCount =
        scalarLong(
            "SELECT count(*) FROM world_canonical_instance_topology_identity WHERE"
                + " world_instance_id=?",
            association.worldInstanceId());
    assertThat(topologyCount).isEqualTo(6);
    var request = UUID.randomUUID().toString();
    var digest = "sha256:" + "0".repeat(64);
    long acknowledgementsBefore =
        scalarLong("SELECT count(*) FROM world_runtime_termination_owner_ack");
    assertThatThrownBy(() ->
            dsl.fetch(
                cleanup,
                identity.canonicalGameInstanceId(),
                identity.targetNamespace(),
                UUID.randomUUID(),
                identity.playableStateNamespaceId(),
                identity.playableStateScope(),
                3L,
                request,
                1L,
                digest,
                association.worldInstanceId(),
                privateKeys.gameInstanceId()))
        .hasMessageContaining("Exact run-owned World association required");
    assertThatThrownBy(() ->
            dsl.fetch(
                cleanup,
                identity.canonicalGameInstanceId(),
                identity.targetNamespace(),
                identity.canonicalTenantId(),
                identity.playableStateNamespaceId(),
                identity.playableStateScope(),
                3L,
                request,
                1L,
                digest,
                association.worldInstanceId(),
                privateKeys.gameInstanceId()))
        .hasMessageContaining("Exact TERMINATING World lifecycle required");
    assertThat(scalarLong("SELECT count(*) FROM world_fixture_topology_delete_execution")).isZero();
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_runtime_termination_owner_ack WHERE"
                    + " canonical_game_instance_id = ?",
                identity.canonicalGameInstanceId()))
        .isZero();
    assertThat(scalarLong("SELECT count(*) FROM world_runtime_termination_owner_ack"))
        .isEqualTo(acknowledgementsBefore);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM room_instance WHERE tenant_id=? AND game_instance_id=?",
                privateKeys.tenantId(),
                privateKeys.gameInstanceId()))
        .isEqualTo(2);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_canonical_instance_topology_identity WHERE"
                    + " world_instance_id=?",
                association.worldInstanceId()))
        .isEqualTo(topologyCount);
  }

  @Test
  void privateFixtureDrainFreezesItsOwnersAndAllowsExactLocalCleanupReplay() throws Exception {
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    prepareWithInstallation(service, evidence);
    RunOwnedWorldFixtureLifecycleTestFactory.activate(
        service, evidence, controlledInstallation, 1L);
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    var identity = association.identity();
    var keys = association.worldPrivateKeys();
    var instance = identity.canonicalGameInstanceId();
    var request = UUID.randomUUID().toString();
    var draining =
        dsl.fetchSingle(
                """
                SELECT convert_to(jsonb_build_object(
                    'schema','firemud.game-session-run-owned-fixture-draining/v1','namespace',?::text,
                    'canonicalTenantId',?::uuid,'canonicalGameInstanceId',?::uuid,
                    'gameSessionTenantId',?::bigint,'gameSessionGameInstanceId',?::bigint,
                    'terminationRequestId',?::text,'status','STOPPING','worldLifecycleEpoch',2,
                    'fixtureProvenanceDigest',?::text)::text,'UTF8')
                """,
                identity.targetNamespace(),
                identity.canonicalTenantId(),
                instance,
                evidence.gameSessionAssociation().gameSessionTenantId(),
                evidence.gameSessionAssociation().gameInstanceId(),
                request,
                evidence.gameSessionAssociation().fixturePolicySeal().evidenceDigest())
            .get(0, byte[].class);
    String begin =
        "SELECT status FROM world_begin_run_owned_fixture_termination(?,?::bigint,?::varchar,?)";
    assertThatThrownBy(() -> dsl.fetch(begin, instance, 2L, request + "-foreign", draining))
        .hasMessageContaining("Game Session draining evidence does not match");
    assertThat(dsl.fetchSingle(begin, instance, 2L, request, draining).get(0, String.class))
        .isEqualTo("TERMINATING");
    assertThat(dsl.fetchSingle(begin, instance, 2L, request, draining).get(0, String.class))
        .isEqualTo("TERMINATING");

    var snapshot =
        dsl.fetchSingle(
            """
            SELECT lifecycle_epoch, registry_revision, artifact_digest
            FROM world_runtime_termination_owner_snapshot WHERE canonical_game_instance_id=?
            """,
            instance);
    assertThat(snapshot.get("lifecycle_epoch", Long.class)).isEqualTo(3L);
    String finish =
        "SELECT status, lifecycle_epoch FROM world_finish_run_owned_fixture_termination("
            + "?,?::bigint,?::varchar,?::bigint,?::varchar)";
    Object[] finishParameters = {
      instance,
      3L,
      request,
      snapshot.get("registry_revision", Long.class),
      snapshot.get("artifact_digest", String.class)
    };
    assertThatThrownBy(() -> dsl.fetch(finish, finishParameters))
        .hasMessageContaining("requires every exact committed owner acknowledgement");
    String cleanup =
        """
        SELECT evidence_digest FROM world_cleanup_run_owned_fixed_preset(
            ?,?::varchar,?,?,?::varchar,?,?::varchar,?,?::varchar,?,?)
        """;
    Object[] parameters = {
      instance,
      identity.targetNamespace(),
      identity.canonicalTenantId(),
      identity.playableStateNamespaceId(),
      identity.playableStateScope(),
      3L,
      request,
      snapshot.get("registry_revision", Long.class),
      snapshot.get("artifact_digest", String.class),
      association.worldInstanceId(),
      keys.gameInstanceId()
    };
    String acknowledgement = dsl.fetchSingle(cleanup, parameters).get(0, String.class);
    assertThat(dsl.fetchSingle(cleanup, parameters).get(0, String.class))
        .isEqualTo(acknowledgement);
    for (String relation :
        List.of("region_instance", "zone_instance", "room_instance", "room_instance_exit")) {
      assertThat(
              scalarLong(
                  "SELECT count(*) FROM " + relation + " WHERE tenant_id=? AND game_instance_id=?",
                  keys.tenantId(),
                  keys.gameInstanceId()))
          .as(relation)
          .isZero();
    }
    assertThat(scalarLong("SELECT count(*) FROM world_fixture_topology_delete_execution")).isZero();
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_runtime_termination_owner_ack WHERE"
                    + " canonical_game_instance_id = ?",
                instance))
        .isEqualTo(1);
    assertThatThrownBy(() ->
            dsl.execute(
                "UPDATE world_instance SET status='TERMINATED', lifecycle_epoch=4, "
                    + "row_version=row_version+1, terminated_at=CURRENT_TIMESTAMP WHERE id=?",
                association.worldInstanceId()))
        .hasMessageContaining("World tenant key is reserved for a canonical authored source");
    var terminal = dsl.fetchSingle(finish, finishParameters);
    assertThat(terminal.get("status", String.class)).isEqualTo("TERMINATED");
    assertThat(terminal.get("lifecycle_epoch", Long.class)).isEqualTo(4L);
    assertThat(dsl.fetchSingle(finish, finishParameters)).isEqualTo(terminal);
    assertThat(dsl.fetchSingle(begin, instance, 2L, request, draining).get(0, String.class))
        .isEqualTo("TERMINATED");
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_canonical_instance_topology_identity WHERE"
                    + " world_instance_id=?",
                association.worldInstanceId()))
        .isEqualTo(6);
  }

  @ParameterizedTest(name = "placement-aware cleanup = {0}")
  @ValueSource(booleans = {false, true})
  void committedFixtureTerminationReplaysCleanupOrRefusesMissingInstalledEvidence(
      boolean placementAwareCleanup) throws Exception {
    if (placementAwareCleanup) {
      controlledInstallation = registerControlledInstallation(true);
    }
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    prepareWithInstallation(service, evidence);
    RunOwnedWorldFixtureLifecycleTestFactory.activate(
        service, evidence, controlledInstallation, 1L);
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    var identity = association.identity();
    var keys = association.worldPrivateKeys();
    var instance = identity.canonicalGameInstanceId();
    var request = UUID.randomUUID().toString();
    var draining =
        dsl.fetchSingle(
                """
                SELECT convert_to(jsonb_build_object(
                    'schema','firemud.game-session-run-owned-fixture-draining/v1','namespace',?::text,
                    'canonicalTenantId',?::uuid,'canonicalGameInstanceId',?::uuid,
                    'gameSessionTenantId',?::bigint,'gameSessionGameInstanceId',?::bigint,
                    'terminationRequestId',?::text,'status','STOPPING','worldLifecycleEpoch',2,
                    'fixtureProvenanceDigest',?::text)::text,'UTF8')
                """,
                identity.targetNamespace(),
                identity.canonicalTenantId(),
                instance,
                evidence.gameSessionAssociation().gameSessionTenantId(),
                evidence.gameSessionAssociation().gameInstanceId(),
                request,
                evidence.gameSessionAssociation().fixturePolicySeal().evidenceDigest())
            .get(0, byte[].class);
    String begin =
        "SELECT status FROM world_begin_run_owned_fixture_termination(?,?::bigint,?::varchar,?)";
    var beginTransaction = new TransactionTemplate(transactionManager);
    beginTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    String begun =
        beginTransaction.execute(ignored ->
            dsl.fetchSingle(begin, instance, 2L, request, draining).get(0, String.class));
    assertThat(begun).isEqualTo("TERMINATING");

    var snapshot =
        dsl.fetchSingle(
            """
            SELECT lifecycle_epoch, registry_revision, artifact_digest
            FROM world_runtime_termination_owner_snapshot WHERE canonical_game_instance_id=?
            """,
            instance);
    assertThat(snapshot.get("lifecycle_epoch", Long.class)).isEqualTo(3L);
    String cleanup =
        """
        SELECT evidence_digest, evidence_bytes FROM world_cleanup_run_owned_fixed_preset(
            ?,?::varchar,?,?,?::varchar,?,?::varchar,?,?::varchar,?,?)
        """;
    Object[] parameters = {
      instance,
      identity.targetNamespace(),
      identity.canonicalTenantId(),
      identity.playableStateNamespaceId(),
      identity.playableStateScope(),
      3L,
      request,
      snapshot.get("registry_revision", Long.class),
      snapshot.get("artifact_digest", String.class),
      association.worldInstanceId(),
      keys.gameInstanceId()
    };
    if (placementAwareCleanup) {
      assertThat(
              dsl.fetchSingle(
                      "SELECT world_fixture_placement_cleanup_launch_authorized(?::uuid, ?::varchar)",
                      instance,
                      identity.targetNamespace())
                  .get(0, Boolean.class))
          .isTrue();
      var before = allRows(dsl);
      // A frozen v2 declaration alone cannot authorize a placement disposition.
      for (int attempt = 0; attempt < 2; attempt++) {
        assertSqlState(
            () -> dsl.fetchSingle(cleanup, parameters),
            "23514",
            "Placement cleanup requires the exact installed Kind runtime artifact");
        assertThat(allRows(dsl)).isEqualTo(before);
      }
      return;
    }

    var acknowledgement = dsl.fetchSingle(cleanup, parameters);
    var committed =
        dsl.fetchSingle(
            "SELECT evidence_digest, evidence_bytes FROM world_runtime_termination_owner_ack "
                + "WHERE canonical_game_instance_id=? AND owner_id='world-management-service'",
            instance);
    assertThat(committed.get("evidence_digest", String.class))
        .isEqualTo(acknowledgement.get("evidence_digest", String.class));
    assertThat(committed.get("evidence_bytes", byte[].class))
        .containsExactly(acknowledgement.get("evidence_bytes", byte[].class));
    var replay = dsl.fetchSingle(cleanup, parameters);
    assertThat(replay.get("evidence_digest", String.class))
        .isEqualTo(acknowledgement.get("evidence_digest", String.class));
    assertThat(replay.get("evidence_bytes", byte[].class))
        .containsExactly(acknowledgement.get("evidence_bytes", byte[].class));
    for (String relation :
        List.of("region_instance", "zone_instance", "room_instance", "room_instance_exit")) {
      assertThat(
              scalarLong(
                  "SELECT count(*) FROM " + relation + " WHERE tenant_id=? AND game_instance_id=?",
                  keys.tenantId(),
                  keys.gameInstanceId()))
          .as(relation)
          .isZero();
    }
    assertThat(scalarLong("SELECT count(*) FROM world_fixture_topology_delete_execution")).isZero();
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_runtime_termination_owner_ack WHERE"
                    + " canonical_game_instance_id = ?",
                instance))
        .isEqualTo(1);
  }

  @ParameterizedTest(name = "controlled installed placement present = {0}")
  @ValueSource(booleans = {false, true})
  void committedPlacementAwareCleanupRetainsExactDispositionAcrossTimeZones(boolean placed)
      throws Exception {
    // Controlled owner evidence uses the installed-Kind contract shape. This is
    // a native World storage test, not a live Kind or authenticated GS proof.
    controlledInstallation = registerControlledInstallation(true, true);
    var fixture = prepareActiveFixtureHold(true);
    var hold = fixture.holds().acquire(fixture.holdRequest(), fixture.lifecycleRequest());
    var terminal =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            hold,
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED,
            1L,
            91L,
            "sha256:" + "d".repeat(64),
            false,
            Instant.parse("2026-10-24T01:02:03Z"));
    var holdOwner =
        new WorldCanonicalInitialAdmissionHoldOwner(fixture.holds(), ignored -> terminal);
    assertThat(holdOwner.settleFromAuthenticatedOwnerRead(hold)).isEqualTo(terminal);
    var placement = placed ? applyFixturePlacement(fixture, hold, terminal) : null;
    var association = fixture.association();
    var identity = association.identity();
    var instance = identity.canonicalGameInstanceId();
    var keys = association.worldPrivateKeys();
    var beforeLocation = retainedPlacementRows(instance, "character_location");
    var beforeOperation =
        retainedPlacementRows(instance, "world_canonical_initial_player_location_operation");
    assertThat(beforeLocation).hasSize(placed ? 1 : 0);
    assertThat(beforeOperation).hasSize(placed ? 1 : 0);
    String locationDigest = placed ? retainedLocationDigest(instance, "UTC") : null;
    if (placed) {
      // The actual row includes created_at TIMESTAMPTZ, so this must distinguish
      // an accidental caller-zone digest from the required UTC digest.
      assertThat(retainedLocationDigest(instance, "Pacific/Auckland")).isNotEqualTo(locationDigest);
    }
    String request = UUID.randomUUID().toString();
    byte[] draining =
        dsl.fetchSingle(
                """
                SELECT convert_to(jsonb_build_object(
                    'schema','firemud.game-session-run-owned-fixture-draining/v1','namespace',?::text,
                    'canonicalTenantId',?::uuid,'canonicalGameInstanceId',?::uuid,
                    'gameSessionTenantId',?::bigint,'gameSessionGameInstanceId',?::bigint,
                    'terminationRequestId',?::text,'status','STOPPING','worldLifecycleEpoch',2,
                    'fixtureProvenanceDigest',?::text)::text,'UTF8')
                """,
                identity.targetNamespace(),
                identity.canonicalTenantId(),
                instance,
                association.runOwnedFixture().gameSessionTenantId(),
                association.runOwnedFixture().gameSessionGameInstanceId(),
                request,
                association.runOwnedFixture().fixtureProvenanceDigest())
            .get(0, byte[].class);
    assertThat(
            withCleanupTimeZone(
                "Pacific/Auckland",
                () ->
                    dsl.fetchSingle(
                            "SELECT status FROM world_begin_run_owned_fixture_termination(?,?::bigint,?::varchar,?)",
                            instance,
                            2L,
                            request,
                            draining)
                        .get(0, String.class)))
        .isEqualTo("TERMINATING");
    var snapshot =
        dsl.fetchSingle(
            """
            SELECT lifecycle_epoch, registry_revision, artifact_digest,
              convert_to(jsonb_build_object(
                'schema','firemud.world-fixture-termination-owner-snapshot/v1',
                'namespace',target_namespace,'canonicalTenantId',canonical_tenant_id,
                'canonicalGameInstanceId',canonical_game_instance_id,
                'playableStateNamespaceId',playable_state_namespace_id,
                'playableStateScope',playable_state_scope,'lifecycleEpoch',lifecycle_epoch,
                'terminationRequestId',termination_request_id,'registryRevision',registry_revision,
                'artifactDigest',artifact_digest,'requiredOwners',required_owners)::text,'UTF8') AS bytes
            FROM world_runtime_termination_owner_snapshot WHERE canonical_game_instance_id=?
            """,
            instance);
    assertThat(snapshot.get("lifecycle_epoch", Long.class)).isEqualTo(3L);
    var snapshotDigest =
        "sha256:"
            + HexFormat.of()
                .formatHex(
                    MessageDigest.getInstance("SHA-256")
                        .digest(snapshot.get("bytes", byte[].class)));
    // Substitute the authenticated external Game Session read, then call the actual World
    // owner-local acknowledgement writer. The committed row is required in a separate tx.
    byte[] gsAcknowledgement =
        dsl.fetchSingle(
                """
                SELECT convert_to(jsonb_build_object('schema','gs-run-owned-first-open-cleanup-ack/v1',
                    'namespace',?::text,'canonicalGameInstanceId',?::uuid,'terminationRequestId',?::text,
                    'worldSnapshotDigest',?::text,'closedPointerId',101,'closedPointerVersion',2,
                    'drainedRuntimeVersion',3,'fixtureProvenanceDigest',?::text)::text,'UTF8')
                """,
                identity.targetNamespace(),
                instance,
                request,
                snapshotDigest,
                association.runOwnedFixture().fixtureProvenanceDigest())
            .get(0, byte[].class);
    String gsDigest =
        "sha256:"
            + HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(gsAcknowledgement));
    var revision = snapshot.get("registry_revision", Long.class);
    var artifact = snapshot.get("artifact_digest", String.class);
    assertThat(
            withCleanupTimeZone(
                "Pacific/Auckland",
                () ->
                    dsl.fetchSingle(
                            """
                            SELECT evidence_digest FROM world_runtime_record_termination_owner_ack(
                                ?,?::varchar,?,?,?::varchar,?,?::varchar,?,?::varchar,?::varchar,?,?::varchar)
                            """,
                            instance,
                            identity.targetNamespace(),
                            identity.canonicalTenantId(),
                            identity.playableStateNamespaceId(),
                            identity.playableStateScope(),
                            3L,
                            request,
                            revision,
                            artifact,
                            "game-session-service",
                            gsAcknowledgement,
                            gsDigest)
                        .get(0, String.class)))
        .isEqualTo(gsDigest);
    String cleanup =
        """
        SELECT evidence_digest,evidence_bytes FROM world_cleanup_run_owned_fixed_preset(
            ?,?::varchar,?,?,?::varchar,?,?::varchar,?,?::varchar,?,?)
        """;
    Object[] parameters = {
      instance,
      identity.targetNamespace(),
      identity.canonicalTenantId(),
      identity.playableStateNamespaceId(),
      identity.playableStateScope(),
      3L,
      request,
      revision,
      artifact,
      association.worldInstanceId(),
      keys.gameInstanceId()
    };
    var acknowledgement =
        withCleanupTimeZone("Pacific/Auckland", () -> dsl.fetchSingle(cleanup, parameters));
    byte[] exact = acknowledgement.get("evidence_bytes", byte[].class);
    String digest = acknowledgement.get("evidence_digest", String.class);
    assertThat(digest)
        .isEqualTo(
            "sha256:"
                + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(exact)));
    var body = objectMapper.readTree(exact);
    assertThat(body.path("schema").asText())
        .isEqualTo("world-run-owned-fixed-preset-cleanup-ack/v2");
    var disposition = body.path("characterLocation");
    if (placed) {
      assertThat(disposition.path("disposition").asText())
          .isEqualTo("RETAINED_FENCED_INITIAL_LOCATION");
      assertThat(disposition.path("operationId").asText())
          .isEqualTo(placement.request().operationId().toString());
      assertThat(disposition.path("requestDigest").asText())
          .isEqualTo(placement.request().requestDigest());
      assertThat(disposition.path("resultDigest").asText())
          .isEqualTo(
              "sha256:"
                  + HexFormat.of()
                      .formatHex(
                          MessageDigest.getInstance("SHA-256")
                              .digest(placement.applied().resultBytes())));
      assertThat(disposition.path("locationRowDigest").asText()).isEqualTo(locationDigest);
      assertThat(disposition.size()).isEqualTo(5);
    } else {
      assertThat(disposition.path("disposition").asText()).isEqualTo("ABSENT");
      assertThat(disposition.size()).isEqualTo(1);
    }
    var committed =
        dsl.fetchSingle(
            """
            SELECT evidence_digest,evidence_bytes FROM world_runtime_termination_owner_ack
            WHERE canonical_game_instance_id=? AND owner_id='world-management-service'
            """,
            instance);
    assertThat(committed.get("evidence_digest", String.class)).isEqualTo(digest);
    assertThat(committed.get("evidence_bytes", byte[].class)).containsExactly(exact);
    var replay =
        withCleanupTimeZone("America/New_York", () -> dsl.fetchSingle(cleanup, parameters));
    assertThat(replay.get("evidence_digest", String.class)).isEqualTo(digest);
    assertThat(replay.get("evidence_bytes", byte[].class)).containsExactly(exact);
    for (String relation :
        List.of("region_instance", "zone_instance", "room_instance", "room_instance_exit")) {
      assertThat(
              scalarLong(
                  "SELECT count(*) FROM " + relation + " WHERE tenant_id=? AND game_instance_id=?",
                  keys.tenantId(),
                  keys.gameInstanceId()))
          .as(relation)
          .isZero();
    }
    assertThat(retainedPlacementRows(instance, "character_location")).isEqualTo(beforeLocation);
    assertThat(retainedPlacementRows(instance, "world_canonical_initial_player_location_operation"))
        .isEqualTo(beforeOperation);
    assertThat(scalarLong("SELECT count(*) FROM world_fixture_topology_delete_execution")).isZero();
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_runtime_termination_owner_ack WHERE canonical_game_instance_id=?",
                instance))
        .isEqualTo(2);
  }

  private <T> T withCleanupTimeZone(String zone, Supplier<T> action) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction.execute(ignored -> {
      dsl.fetchSingle("SELECT set_config('TimeZone',?,true)", zone);
      assertThat(dsl.fetchSingle("SELECT current_setting('TimeZone')").get(0, String.class))
          .isEqualTo(zone);
      T result = action.get();
      assertThat(dsl.fetchSingle("SELECT current_setting('TimeZone')").get(0, String.class))
          .isEqualTo(zone);
      return result;
    });
  }

  private String retainedLocationDigest(UUID instance, String zone) {
    return withCleanupTimeZone(
        zone,
        () ->
            dsl.fetchSingle(
                    """
                    SELECT 'sha256:' || encode(sha256(convert_to(to_jsonb(l)::text,'UTF8')),'hex')
                    FROM character_location l WHERE canonical_game_instance_id=?
                    """,
                    instance)
                .get(0, String.class));
  }

  private List<String> retainedPlacementRows(UUID instance, String relation) {
    assertThat(List.of("character_location", "world_canonical_initial_player_location_operation"))
        .contains(relation);
    return withCleanupTimeZone(
        "UTC",
        () ->
            dsl.fetch(
                    "SELECT to_jsonb(r)::text FROM "
                        + relation
                        + " r WHERE canonical_game_instance_id=? ORDER BY 1",
                    instance)
                .getValues(0, String.class));
  }

  @Test
  void fixtureActivationMovesOriginalPreparingEpochToActiveOnceAndReplaysExactly()
      throws Exception {
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    prepareWithInstallation(service, evidence);
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    long id = association.worldInstanceId();
    var request = RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence);

    var activated =
        RunOwnedWorldFixtureLifecycleTestFactory.activate(
            service, evidence, controlledInstallation, 1L);

    assertThat(activated.status()).isEqualTo("ACTIVE");
    assertThat(activated.lifecycleEpoch()).isEqualTo(2L);
    assertThat(activated.tenantId()).isEqualTo(request.tenantId());
    assertThat(activated.gameInstanceId()).isEqualTo(request.gameInstanceId());
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_run_owned_fixture_activation WHERE world_instance_id ="
                    + " ?",
                id))
        .isEqualTo(1L);
    assertThat(scalarLong("SELECT row_version FROM world_instance WHERE id = ?", id)).isEqualTo(1L);

    var replay =
        RunOwnedWorldFixtureLifecycleTestFactory.activate(
            service, evidence, controlledInstallation, 1L);
    assertThat(replay.status()).isEqualTo("ACTIVE");
    assertThat(replay.lifecycleEpoch()).isEqualTo(2L);

    var prepareReplay = prepareWithInstallation(service, evidence);
    assertThat(prepareReplay).isEqualTo(activated);
    assertThat(scalarLong("SELECT row_version FROM world_instance WHERE id = ?", id)).isEqualTo(1L);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_run_owned_fixture_activation WHERE world_instance_id ="
                    + " ?",
                id))
        .isEqualTo(1L);
    assertThatThrownBy(() ->
            RunOwnedWorldFixtureLifecycleTestFactory.activate(
                service, evidence, controlledInstallation, 3L))
        .hasMessageStartingWith("WORLD_INSTANCE_LIFECYCLE_STALE:");
    assertSqlState(
        () ->
            dsl.execute(
                "UPDATE world_instance SET status = 'TERMINATING', lifecycle_epoch = 3, row_version"
                    + " = 2 WHERE id = ?",
                id),
        "23514");
    assertSqlState(
        () ->
            dsl.execute(
                "DELETE FROM world_run_owned_fixture_activation WHERE world_instance_id = ?", id),
        "23514");
  }

  @Test
  void activePreparationAndActivationReplayRefusePhysicalRoomMismatch() throws Exception {
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    prepareWithInstallation(service, evidence);
    var exact =
        RunOwnedWorldFixtureLifecycleTestFactory.activate(
            service, evidence, controlledInstallation, 1L);
    assertThat(exact.status()).isEqualTo("ACTIVE");
    assertThat(prepareWithInstallation(service, evidence)).isEqualTo(exact);
    var before = allRows(dsl);
    String schema = dsl.fetchSingle("SELECT current_schema()").get(0, String.class);
    String routine =
        DSL.name(schema, "world_read_run_owned_fixed_preset") + "(text,text,bigint,bigint)";
    String installed =
        dsl.fetchSingle("SELECT pg_get_functiondef(?::regprocedure)", routine).get(0, String.class);
    // On the disposable native fixture, change only one comparator expectation. No resource
    // write, guard bypass, or change of the installed function's ownership/ACL is necessary.
    String withRoomMismatch =
        replaceExactlyOnce(
            installed,
            "r.name = 'Candle-lit Antechamber'",
            "r.name = 'Candle-lit Antechamber (test-only mismatch)'",
            "ACTIVE physical room expectation");
    try {
      dsl.execute(withRoomMismatch);
      assertSqlState(
          () -> prepareWithInstallation(service, evidence),
          "23514",
          "RUN_OWNED_WORLD_FIXED_PRESET_TOPOLOGY_MISMATCH");
      assertSqlState(
          () ->
              RunOwnedWorldFixtureLifecycleTestFactory.activate(
                  service, evidence, controlledInstallation, 1L),
          "23514",
          "RUN_OWNED_WORLD_FIXED_PRESET_TOPOLOGY_MISMATCH");
      assertThat(allRows(dsl)).isEqualTo(before);
    } finally {
      dsl.execute(installed);
    }
    assertThat(prepareWithInstallation(service, evidence)).isEqualTo(exact);
    assertThat(
            RunOwnedWorldFixtureLifecycleTestFactory.activate(
                service, evidence, controlledInstallation, 1L))
        .isEqualTo(exact);
  }

  @Test
  void activeFixturePlacementReadsLockedStarterRoomAndOperationalRegion() throws Exception {
    var fixture = prepareActiveFixtureHold();
    var association = fixture.association();
    var repository = fixture.lifecycleRepository();
    var request = fixture.lifecycleRequest();
    var startupRoom = repository.readRunOwnedFixtureStartRoom(request).orElseThrow();
    long epoch = startupRoom.lifecycle().lifecycleEpoch();
    var stored =
        dsl.fetchSingle(
            "SELECT r.id,r.room_instance_row_id,ri.canonical_region_instance_id,ri.operational_region_id "
                + "FROM room_instance r JOIN zone_instance z ON z.id=r.zone_instance_id "
                + "JOIN region_instance ri ON ri.id=z.region_instance_id "
                + "WHERE ri.world_instance_id=? AND r.name='Candle-lit Antechamber'",
            association.worldInstanceId());

    var topology =
        ownerTransaction()
            .execute(
                status -> repository.readFixturePlacementTopologyInOwnerTransaction(request, epoch))
            .orElseThrow();
    assertThat(topology.lifecycle()).isEqualTo(startupRoom.lifecycle());
    assertThat(topology.worldInstanceId()).isEqualTo(association.worldInstanceId());
    assertThat(topology.roomTemplateId())
        .isEqualTo(RunOwnedWorldFixedPresetResources.starterRoomTemplateId());
    assertThat(topology.roomRowId()).isEqualTo(stored.get("id", Long.class));
    assertThat(topology.runtimeRoomInstanceId())
        .isEqualTo(stored.get("room_instance_row_id", Long.class));
    assertThat(topology.canonicalRegionId())
        .isEqualTo(stored.get("canonical_region_instance_id", UUID.class));
    assertThat(topology.operationalRegionId())
        .isEqualTo(stored.get("operational_region_id", UUID.class))
        .isNotEqualTo(topology.canonicalRegionId());

    var stale =
        ownerTransaction()
            .execute(status ->
                repository.readFixturePlacementTopologyInOwnerTransaction(request, epoch + 1));
    assertThat(stale).isEmpty();
    assertThatThrownBy(
            () -> repository.readFixturePlacementTopologyInOwnerTransaction(request, epoch))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void activeFixtureAcquiresAndReadsTypedInitialAdmissionHoldWithFixtureLifecycle()
      throws Exception {
    var fixture = prepareActiveFixtureHold();
    var association = fixture.association();
    var lifecycleRepository = fixture.lifecycleRepository();
    var lifecycleRequest = fixture.lifecycleRequest();
    var holds = fixture.holds();
    var holdRequest = fixture.holdRequest();

    var room = lifecycleRepository.readRunOwnedFixtureStartRoom(lifecycleRequest).orElseThrow();
    var privateKeys = association.runOwnedFixture().worldPrivateKeys();
    long storedStartRoom =
        dsl.fetchSingle(
                "SELECT room_instance_row_id FROM room_instance "
                    + "WHERE tenant_id = ? AND game_instance_id = ? AND name = ?",
                privateKeys.tenantId(),
                privateKeys.gameInstanceId(),
                "Candle-lit Antechamber")
            .get(0, Long.class);
    assertThat(room.roomKey()).isEqualTo("R-" + storedStartRoom);
    assertThat(room.lifecycle())
        .isEqualTo(lifecycleRepository.readRunOwnedFixture(lifecycleRequest).orElseThrow());
    assertThat(room.lifecycle().lifecycleStatus()).isEqualTo("ACTIVE");
    assertThat(lifecycleRepository.read(lifecycleRequest)).isEmpty();

    var rooms =
        new RoomServiceImpl(
            new RoomInstanceRepository(dsl),
            null,
            null,
            new WorldProperties(),
            new RoomInstanceExitRepository(dsl),
            tools.jackson.databind.json.JsonMapper.builder().build());
    var view =
        lifecycleRepository
            .readRunOwnedFixtureStartRoomView(lifecycleRequest, room.roomKey(), "", rooms)
            .orElseThrow();
    assertThat(view.lifecycle()).isEqualTo(room.lifecycle());
    assertThat(view.snapshot().roomInstanceRowId()).isEqualTo(storedStartRoom);
    assertThat(view.snapshot().roomName()).isEqualTo("Candle-lit Antechamber");
    assertThat(view.snapshot().longDescription()).isNotBlank();
    assertThat(
            lifecycleRepository.readRunOwnedFixtureStartRoomView(
                lifecycleRequest, "R-0", "", rooms))
        .isEmpty();

    var hold = holds.acquire(holdRequest, lifecycleRequest);
    assertThat(holds.acquire(holdRequest, lifecycleRequest)).isEqualTo(hold);
    var state = holds.readState(hold, lifecycleRequest).orElseThrow();

    assertThat(state.isRunOwnedFixture()).isTrue();
    assertThat(state.isPendingAtExpectedActiveEpoch()).isTrue();
    assertThat(WorldCanonicalInitialAdmissionHoldState.fromStored(state.canonicalBytes()))
        .isEqualTo(state);
    assertSqlState(
        () ->
            dsl.execute(
                "UPDATE world_instance SET status = 'TERMINATING', lifecycle_epoch = 3, row_version"
                    + " = 2 WHERE id = ?",
                association.worldInstanceId()),
        "55000");
  }

  @Test
  void fixtureHoldGuardRefusesEachIndependentlyChangedBinding() throws Exception {
    var fixture = prepareActiveFixtureHold();
    var exact = fixture.holdRequest();
    var keys = fixture.association().worldPrivateKeys();
    for (boolean changedRealm : List.of(true, false)) {
      var changed =
          new WorldCanonicalInitialAdmissionHold.Request(
              exact.targetNamespace(),
              exact.canonicalTenantId(),
              exact.worldSlug(),
              changedRealm ? UUID.randomUUID() : exact.realmId(),
              exact.playableStateNamespaceId(),
              exact.playableStateScope(),
              exact.canonicalGameInstanceId(),
              exact.canonicalVersionId(),
              exact.activeLifecycleEpoch(),
              exact.initialAdmissionRequestId(),
              exact.initialAdmissionRequestDigest(),
              exact.initialAdmissionOrigin(),
              changedRealm ? exact.expectedCatalogRevision() : exact.expectedCatalogRevision() + 1L,
              exact.expectedPriorPointerVersion());
      // Supply the complete typed row and canonical bytes/digest, not a partial-row refusal.
      assertSqlState(
          () ->
              ownerTransaction()
                  .executeWithoutResult(status -> {
                    status.setRollbackOnly();
                    dsl.execute(
                        "INSERT INTO initial_admission_bind_hold ("
                            + "hold_id,hold_fence,tenant_id,realm_uuid,playable_state_namespace_uuid,"
                            + "playable_state_scope,game_instance_id,version_id,active_lifecycle_epoch,"
                            + "initial_admission_request_id,request_digest,expected_no_prior_pointer,"
                            + "expected_catalog_revision,status,diagnostic_expires_at,canonical_target_namespace,"
                            + "canonical_tenant_id,canonical_world_slug,canonical_game_instance_id,"
                            + "canonical_version_id,initial_admission_origin,expected_prior_pointer_version,"
                            + "canonical_request_bytes,hold_binding_digest) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING',CURRENT_TIMESTAMP + INTERVAL '15 minutes',?,?,?,?,?,?,?,?,?)",
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        keys.tenantId(),
                        changed.realmId(),
                        changed.playableStateNamespaceId(),
                        changed.playableStateScope(),
                        keys.gameInstanceId(),
                        keys.versionId(),
                        changed.activeLifecycleEpoch(),
                        changed.initialAdmissionRequestId(),
                        changed.initialAdmissionRequestDigest(),
                        changed.initialAdmissionOrigin()
                            == WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin
                                .NO_PRIOR_POINTER,
                        changed.expectedCatalogRevision(),
                        changed.targetNamespace(),
                        changed.canonicalTenantId(),
                        changed.worldSlug(),
                        changed.canonicalGameInstanceId(),
                        changed.canonicalVersionId(),
                        changed.initialAdmissionOrigin().name(),
                        changed.expectedPriorPointerVersion(),
                        changed.canonicalRequestBytes(),
                        changed.holdBindingDigest());
                  }),
          "23514",
          "Canonical initial-admission hold differs from its actual World association");
      assertThat(
              scalarLong(
                  "SELECT count(*) FROM initial_admission_bind_hold WHERE canonical_game_instance_id = ?",
                  exact.canonicalGameInstanceId()))
          .isZero();
    }

    var acquired = fixture.holds().acquire(exact, fixture.lifecycleRequest());
    assertThat(
            fixture
                .holds()
                .readState(acquired, fixture.lifecycleRequest())
                .orElseThrow()
                .isPendingAtExpectedActiveEpoch())
        .isTrue();
  }

  @Test
  void activeFixtureHoldSkipsLegacyReconcilerAndSettlesExactOwnerCommit() throws Exception {
    var fixture = prepareActiveFixtureHold();
    var holds = fixture.holds();
    var holdRequest = fixture.holdRequest();
    var lifecycleRequest = fixture.lifecycleRequest();
    var association = fixture.association();
    long worldInstanceId = association.worldInstanceId();
    String activationRead =
        """
        SELECT world_instance_id, canonical_game_instance_id, fixture_binding_sha256,
               expected_lifecycle_epoch, result_lifecycle_epoch, result_row_version
        FROM world_run_owned_fixture_activation WHERE world_instance_id = ?
        """;
    var activation = dsl.fetchSingle(activationRead, worldInstanceId);
    assertThat(activation.get("canonical_game_instance_id", UUID.class))
        .isEqualTo(holdRequest.canonicalGameInstanceId());
    assertThat(activation.get("expected_lifecycle_epoch", Long.class))
        .isEqualTo(association.runOwnedFixture().preparingLifecycleEpoch());
    assertThat(activation.get("result_lifecycle_epoch", Long.class))
        .isEqualTo(holdRequest.activeLifecycleEpoch());

    var hold = holds.acquire(holdRequest, lifecycleRequest);
    assertThat(
            holds.readState(hold, lifecycleRequest).orElseThrow().isPendingAtExpectedActiveEpoch())
        .isTrue();
    assertThat(new InitialAdmissionBindHoldRepository(dsl).findNonterminal(32))
        .noneMatch(legacyHold -> legacyHold.holdId().equals(hold.holdId().toString()));

    var terminal =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            hold,
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED,
            1L,
            91L,
            "sha256:" + "d".repeat(64),
            false,
            Instant.parse("2026-10-24T01:02:03Z"));
    // This fixture substitutes only the authenticated Game Session reader. World uses its real
    // owner, guarded finalizer, storage and independently reloaded lifecycle.
    var owner =
        new WorldCanonicalInitialAdmissionHoldOwner(
            holds,
            requested -> {
              assertThat(requested).isEqualTo(hold);
              return terminal;
            });
    String namespace = holdRequest.targetNamespace();
    assertThat(scanFixtureHolds(holds, namespace).holds()).contains(hold);
    assertThat(holds.readFixturePendingPage("other-fixture-namespace", null).holds()).isEmpty();
    assertThat(holds.readFixturePendingPage(namespace, hold.holdId()).holds()).doesNotContain(hold);

    var gameSession = mock(GrpcGameSessionCanonicalInitialAdmissionOwnerClient.class);
    when(gameSession.read(hold)).thenReturn(terminal);
    try (var disabled = new AnnotationConfigApplicationContext()) {
      disabled.setEnvironment(new MockEnvironment());
      disabled.register(
          SchedulingConfiguration.class, RunOwnedFixtureInitialAdmissionHoldConfiguration.class);
      disabled.refresh();
      assertThat(disabled.getBeansOfType(RunOwnedFixturePendingHoldReconciler.class)).isEmpty();
      assertThat(disabled.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks())
          .isEmpty();
    }
    try (var enabled = new AnnotationConfigApplicationContext()) {
      enabled.setEnvironment(
          new MockEnvironment()
              .withProperty("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", "true")
              .withProperty("firemud.grpc.workload-namespace", namespace)
              .withProperty(PreV1GateWaivers.PROPERTY, "false"));
      enabled.register(
          SchedulingConfiguration.class, RunOwnedFixtureInitialAdmissionHoldConfiguration.class);
      enabled.registerBean(DSLContext.class, () -> dsl);
      enabled.registerBean(PlatformTransactionManager.class, () -> transactionManager);
      enabled.registerBean(MeterRegistry.class, () -> new SimpleMeterRegistry());
      enabled.registerBean(TaskScheduler.class, () -> mock(TaskScheduler.class));
      enabled.registerBean(
          RunOwnedCanonicalWorldLaunchEvidenceProvider.class,
          () -> mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class));
      enabled.addBeanFactoryPostProcessor(factory ->
          factory.registerSingleton("runOwnedFixtureGameSessionOwnerClient", gameSession));
      enabled.refresh();
      var tasks = enabled.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks();
      assertThat(tasks).hasSize(1);
      var runnable = tasks.iterator().next().getTask().getRunnable();

      // Run only Spring's registered callback. Unrelated fixture rows can precede this one.
      int observedPages = scanFixtureHolds(holds, namespace).pages();
      for (int page = 0; page < observedPages; page++) {
        runnable.run();
        if (!scanFixtureHolds(holds, namespace).holds().contains(hold)) break;
      }
    }
    verify(gameSession).read(hold);
    assertThat(scanFixtureHolds(holds, namespace).holds()).doesNotContain(hold);
    var committed = owner.readState(hold, lifecycleRequest).orElseThrow();
    assertThat(committed.isRunOwnedFixture()).isTrue();
    assertThat(committed.holdStatus().name()).isEqualTo("COMMITTED");
    assertThat(
            dsl.fetchSingle(
                    "SELECT canonical_owner_proof_bytes FROM initial_admission_bind_hold "
                        + "WHERE hold_id = ? AND hold_fence = ?",
                    hold.holdId(),
                    hold.holdFence())
                .get(0, byte[].class))
        .containsExactly(
            GameSessionCanonicalInitialAdmissionOwnerProofCodec.canonicalBytes(terminal));
    long rowVersion =
        scalarLong(
            "SELECT row_version FROM initial_admission_bind_hold WHERE hold_id = ?", hold.holdId());

    assertThat(owner.settleFromAuthenticatedOwnerRead(hold)).isEqualTo(terminal);
    assertThat(owner.readState(hold, lifecycleRequest).orElseThrow()).isEqualTo(committed);
    assertThat(
            scalarLong(
                "SELECT row_version FROM initial_admission_bind_hold WHERE hold_id = ?",
                hold.holdId()))
        .isEqualTo(rowVersion);

    assertThat(dsl.fetchSingle(activationRead, worldInstanceId).intoMap())
        .isEqualTo(activation.intoMap());
    var active =
        dsl.fetchSingle(
            """
            SELECT status, canonical_game_instance_id, run_owned_fixture_binding_sha256,
                   lifecycle_epoch, row_version FROM world_instance WHERE id = ?
            """,
            worldInstanceId);
    assertThat(active.get("status", String.class)).isEqualTo("ACTIVE");
    assertThat(active.get("canonical_game_instance_id", UUID.class))
        .isEqualTo(activation.get("canonical_game_instance_id", UUID.class));
    assertThat(active.get("run_owned_fixture_binding_sha256", String.class))
        .isEqualTo(activation.get("fixture_binding_sha256", String.class));
    assertThat(active.get("lifecycle_epoch", Long.class))
        .isEqualTo(activation.get("result_lifecycle_epoch", Long.class));
    assertThat(active.get("row_version", Long.class))
        .isEqualTo(activation.get("result_row_version", Long.class));
  }

  private record PlacedFixture(
      WorldCanonicalInitialAdmissionHold.HoldIdentity hold,
      GameSessionCanonicalInitialAdmissionOwnerProof terminal,
      FixturePlacement placement) {}

  private PlacedFixture settleAndPlace(PreparedFixtureHold fixture) throws Exception {
    var request = fixture.holdRequest();
    var hold = fixture.holds().acquire(request, fixture.lifecycleRequest());
    var terminal =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            hold,
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED,
            1L,
            91L,
            "sha256:" + "d".repeat(64),
            false,
            Instant.parse("2026-10-24T01:02:03Z"));
    // Substitute only Game Session's read. World settles the hold and writes actual native rows.
    var holdOwner =
        new WorldCanonicalInitialAdmissionHoldOwner(fixture.holds(), ignored -> terminal);
    assertThat(holdOwner.settleFromAuthenticatedOwnerRead(hold)).isEqualTo(terminal);
    return new PlacedFixture(hold, terminal, applyFixturePlacement(fixture, hold, terminal));
  }

  @Test
  void regionalMoveBatchesUseTheMigratedWorldAndBothLocationOrigins() throws Exception {
    controlledInstallation = registerControlledInstallation(true);
    var fixture = prepareActiveFixtureHold();
    var request = fixture.holdRequest();
    var placement = settleAndPlace(fixture).placement();
    // Prove the launch facts on the original guarded installation, before copying its rows.
    long world = fixture.association().worldInstanceId();
    assertSqlState(
        () ->
            dsl.execute(
                "UPDATE world_canonical_instance_association SET canonical_version_id=gen_random_uuid() WHERE world_instance_id=?",
                world),
        "55000");
    assertSqlState(
        () ->
            dsl.execute(
                "DELETE FROM world_canonical_instance_topology_identity WHERE world_instance_id=? AND family='ROOM_EXIT'",
                world),
        "55000");
    assertSqlState(
        () ->
            dsl.execute(
                """
                UPDATE room_instance_exit SET direction='WEST' WHERE id IN (
                  SELECT runtime_row_id FROM world_canonical_instance_topology_identity
                  WHERE family='ROOM_EXIT' AND world_instance_id=?)
                """,
                world),
        "23514",
        "no exact transaction execution manifest");
    String schema = "world_batches_" + UUID.randomUUID().toString().replace("-", "");
    net.firedevops.firemud.worldmanagement.tenant.RegionMovePostgresProof.run(
        dataSource(schema),
        schema,
        request.canonicalGameInstanceId(),
        world,
        placement.request().operationId());
  }

  @Test
  void fixturePlacementRejectsAnotherOperationAndRetainsOriginalLocation() throws Exception {
    controlledInstallation = registerControlledInstallation(true);
    var fixture = prepareActiveFixtureHold();
    var request = fixture.holdRequest();
    var placed = settleAndPlace(fixture);
    var hold = placed.hold();
    var terminal = placed.terminal();
    var placement = placed.placement();
    var placements = placement.repository();
    var json = placement.requestJson();
    var lifecycle = placement.lifecycle();
    var original = placement.request();
    var applied = placement.applied();
    var retainedRows = allRows(dsl);

    var other = fixturePlacementRequest(json, UUID.randomUUID(), lifecycle);
    assertThatThrownBy(() -> placements.store(other))
        .isInstanceOf(
            WorldCanonicalInitialPlayerLocationRepository.OperationBindingConflictException.class)
        .hasMessage("Installed fixture already owns a different initial-location operation");
    assertThat(placements.read(other)).isEmpty();
    assertThat(placements.store(original).resultBytes()).containsExactly(applied.resultBytes());
    assertThat(allRows(dsl)).isEqualTo(retainedRows);

    var selector =
        new WorldCanonicalInitialPlayerLocationRepository.RequestSelector(
            original.operationId(),
            request.canonicalTenantId(),
            request.playableStateNamespaceId(),
            request.canonicalGameInstanceId(),
            UUID.fromString(json.get("canonicalAccountId").asText()),
            UUID.fromString(json.get("characterId").asText()),
            UUID.fromString(json.get("entityAssignmentOperationId").asText()),
            json.get("entityAssignmentDigest").asText(),
            request.realmId(),
            request.worldSlug(),
            request.playableStateScope(),
            request.canonicalVersionId(),
            hold.holdId(),
            hold.holdFence(),
            request.initialAdmissionRequestId(),
            request.initialAdmissionRequestDigest(),
            request.activeLifecycleEpoch(),
            request.expectedCatalogRevision(),
            request.initialAdmissionRequestId(),
            terminal.proofDigest().substring("sha256:".length()),
            Long.toString(terminal.auditEventId()),
            terminal.committedPointerVersion(),
            null);
    var seal =
        net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal
            .newBuilder()
            .setOperationUuid(json.get("fixturePolicySeal").get("operationUuid").asText())
            .setEvidenceDigest(json.get("fixturePolicySeal").get("evidenceDigest").asText())
            .build();
    Optional<WorldCanonicalInitialPlayerLocationRepository.RegionResult> region =
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            placements, "readInitialPlayerLocationRegion", selector, seal);
    assertThat(region.orElseThrow().runtimeRoomInstanceKey())
        .isEqualTo(applied.runtimeRoomInstanceId());

    // Simulate the committed World-local movement postimage through the real receipt and
    // location guards. This isolates the region read, not Game Session movement authority.
    long destination =
        dsl.fetchSingle(
                "SELECT r.room_instance_row_id FROM room_instance r "
                    + "JOIN zone_instance z ON z.id=r.zone_instance_id "
                    + "JOIN region_instance ri ON ri.id=z.region_instance_id "
                    + "WHERE ri.world_instance_id=? AND r.name=?",
                fixture.association().worldInstanceId(),
                "Smith's Annex")
            .get(0, Long.class);
    assertThat(destination).isNotEqualTo(applied.runtimeRoomInstanceId());
    ownerTransaction()
        .executeWithoutResult(status -> {
          dsl.execute(
              "INSERT INTO world_player_movement_receipt (canonical_tenant_id,"
                  + "canonical_game_instance_id,effect_id,playable_state_namespace_id,"
                  + "character_id,request_digest,operational_region_id,region_epoch,"
                  + "executor_fence,from_room_instance_id,to_room_instance_id,"
                  + "from_location_version,to_location_version) VALUES (?,?,?,?,?,?,?,1,1,?,?,0,1)",
              selector.canonicalTenantId(),
              selector.canonicalGameInstanceId(),
              UUID.fromString("01800000-0000-7000-8000-000000000001"),
              selector.playableStateNamespaceId(),
              selector.characterId(),
              "sha256:" + "f".repeat(64),
              region.orElseThrow().operationalRegionId(),
              applied.runtimeRoomInstanceId(),
              destination);
          assertThat(
                  dsl.execute(
                      "UPDATE character_location SET runtime_room_instance_id=?,row_version=1 "
                          + "WHERE initial_location_operation_id=?",
                      destination,
                      original.operationId()))
              .isOne();
        });
    assertThat(placements.read(original).orElseThrow().resultBytes())
        .containsExactly(applied.resultBytes());
    assertThat(placements.store(original).resultBytes()).containsExactly(applied.resultBytes());
    assertThatThrownBy(() ->
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                placements, "readInitialPlayerLocationRegion", selector, seal))
        .isInstanceOf(
            WorldCanonicalInitialPlayerLocationRepository.InvalidInitialLocationReadbackException
                .class)
        .hasMessage("Current fixture actor is no longer in its initial room");
  }

  private record FixturePlacement(
      WorldCanonicalInitialPlayerLocationRepository repository,
      ObjectNode requestJson,
      byte[] lifecycle,
      WorldCanonicalInitialPlayerLocationRepository.Request request,
      WorldCanonicalInitialPlayerLocationRepository.Result applied) {}

  private FixturePlacement applyFixturePlacement(
      PreparedFixtureHold fixture,
      WorldCanonicalInitialAdmissionHold.HoldIdentity hold,
      GameSessionCanonicalInitialAdmissionOwnerProof terminal)
      throws Exception {
    var request = fixture.holdRequest();
    var topology =
        ownerTransaction()
            .execute(status ->
                fixture
                    .lifecycleRepository()
                    .readFixturePlacementTopologyInOwnerTransaction(
                        fixture.lifecycleRequest(), request.activeLifecycleEpoch()))
            .orElseThrow();
    byte[] lifecycle = topology.lifecycle().canonicalBytes();
    var json = objectMapper.createObjectNode();
    json.put("schema", "world-canonical-initial-player-location-request/v3");
    json.put("canonicalTenantId", request.canonicalTenantId().toString());
    json.put("playableStateNamespaceId", request.playableStateNamespaceId().toString());
    json.put("canonicalGameInstanceId", request.canonicalGameInstanceId().toString());
    json.put("canonicalAccountId", UUID.randomUUID().toString());
    json.put("characterId", UUID.randomUUID().toString());
    json.put("entityAssignmentOperationId", UUID.randomUUID().toString());
    json.put("entityAssignmentDigest", "b".repeat(64));
    json.put("realmId", request.realmId().toString());
    json.put("worldSlug", request.worldSlug());
    json.put("playableStateScope", request.playableStateScope());
    json.put("initialAdmissionHoldId", hold.holdId().toString());
    json.put("initialAdmissionHoldFence", hold.holdFence().toString());
    json.put("initialAdmissionOrigin", request.initialAdmissionOrigin().name());
    json.put("initialAdmissionRequestId", request.initialAdmissionRequestId());
    json.put("initialAdmissionRequestDigest", request.initialAdmissionRequestDigest());
    json.put("catalogRevision", Long.toString(request.expectedCatalogRevision()));
    json.put("initialAdmissionOwnerProofId", request.initialAdmissionRequestId());
    json.put(
        "initialAdmissionOwnerProofDigest", terminal.proofDigest().substring("sha256:".length()));
    json.put("pointerAuditId", Long.toString(terminal.auditEventId()));
    json.put("pointerVersion", Long.toString(terminal.committedPointerVersion()));
    var seal = json.putObject("fixturePolicySeal");
    seal.put(
        "operationUuid", fixture.association().runOwnedFixture().fixtureOperationId().toString());
    seal.put("evidenceDigest", fixture.association().runOwnedFixture().fixtureProvenanceDigest());
    var room = json.putObject("fixtureInitialRoom");
    room.put("worldInstanceId", Long.toString(topology.worldInstanceId()));
    room.put("roomTemplateId", topology.roomTemplateId().toString());
    room.put("roomRowId", Long.toString(topology.roomRowId()));
    room.put("runtimeRoomInstanceId", Long.toString(topology.runtimeRoomInstanceId()));
    room.put("canonicalRegionId", topology.canonicalRegionId().toString());
    room.put("operationalRegionId", topology.operationalRegionId().toString());
    json.set("activeLifecycleEvidence", objectMapper.readTree(lifecycle));

    var placements =
        new WorldCanonicalInitialPlayerLocationRepository(
            dsl, transactionManager, fixture.lifecycleRepository());
    var original = fixturePlacementRequest(json, UUID.randomUUID(), lifecycle);
    var applied = placements.store(original);
    assertThat(applied.outcome())
        .isEqualTo(WorldCanonicalInitialPlayerLocationRepository.Outcome.APPLIED);
    return new FixturePlacement(placements, json, lifecycle, original, applied);
  }

  private WorldCanonicalInitialPlayerLocationRepository.Request fixturePlacementRequest(
      ObjectNode json, UUID operation, byte[] lifecycle) throws Exception {
    json.put("operationId", operation.toString());
    byte[] canonical = Rfc8785CanonicalJson.canonicalizeUtf8(objectMapper.writeValueAsString(json));
    String digest =
        "sha256:"
            + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
    return new WorldCanonicalInitialPlayerLocationRepository.Request(
        operation, digest, canonical, lifecycle);
  }

  @Test
  void scheduledFixtureReconcilerReachesRetainedPendingHoldsBeyondTheFirstPage() throws Exception {
    // The actual repository's bounded scan has eight rows per page. Retain nine independently
    // prepared, ACTIVE fixture instances and their own exact holds, without forged SQL rows.
    var fixtures =
        new LinkedHashMap<WorldCanonicalInitialAdmissionHold.HoldIdentity, PreparedFixtureHold>();
    for (int index = 0; index < 9; index++) {
      var fixture = prepareActiveFixtureHold();
      var hold = fixture.holds().acquire(fixture.holdRequest(), fixture.lifecycleRequest());
      fixtures.put(hold, fixture);
    }
    assertThat(fixtures).hasSize(9);
    var holds = fixtures.values().iterator().next().holds();
    String namespace = fixtures.values().iterator().next().holdRequest().targetNamespace();
    var firstPage = holds.readFixturePendingPage(namespace, null);
    assertThat(firstPage.holds()).isNotEmpty();
    assertThat(firstPage.nextAfter()).isNotNull();
    var target =
        fixtures.keySet().stream()
            .filter(hold -> !firstPage.holds().contains(hold))
            .findFirst()
            .orElseThrow();
    var fixture = fixtures.get(target);
    var scan = scanFixtureHolds(holds, namespace);
    assertThat(scan.holds()).containsAll(fixtures.keySet());
    assertThat(scan.pages()).isGreaterThan(1);
    var terminal =
        new GameSessionCanonicalInitialAdmissionOwnerProof(
            target,
            GameSessionCanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED,
            1L,
            91L,
            "sha256:" + "d".repeat(64),
            false,
            Instant.parse("2026-10-24T01:02:03Z"));
    // Unavailable first-page holds deliberately stay pending. Resetting the cursor each scheduled
    // invocation therefore cannot accidentally make the test pass by draining that page.
    var gameSession = mock(GrpcGameSessionCanonicalInitialAdmissionOwnerClient.class);
    when(gameSession.read(any())).thenThrow(Status.UNAVAILABLE.asRuntimeException());
    org.mockito.Mockito.doReturn(terminal).when(gameSession).read(target);
    try (var enabled = new AnnotationConfigApplicationContext()) {
      enabled.setEnvironment(
          new MockEnvironment()
              .withProperty("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", "true")
              .withProperty("firemud.grpc.workload-namespace", namespace)
              .withProperty(PreV1GateWaivers.PROPERTY, "false"));
      enabled.register(
          SchedulingConfiguration.class, RunOwnedFixtureInitialAdmissionHoldConfiguration.class);
      enabled.registerBean(DSLContext.class, () -> dsl);
      enabled.registerBean(PlatformTransactionManager.class, () -> transactionManager);
      enabled.registerBean(MeterRegistry.class, () -> new SimpleMeterRegistry());
      enabled.registerBean(
          RunOwnedCanonicalWorldLaunchEvidenceProvider.class,
          () -> mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class));
      enabled.registerBean(TaskScheduler.class, () -> mock(TaskScheduler.class));
      enabled.addBeanFactoryPostProcessor(factory ->
          factory.registerSingleton("runOwnedFixtureGameSessionOwnerClient", gameSession));
      enabled.refresh();
      var tasks = enabled.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks();
      assertThat(tasks).hasSize(1);
      var runnable = tasks.iterator().next().getTask().getRunnable();

      runnable.run();
      verify(gameSession, org.mockito.Mockito.never()).read(target);
      assertThat(
              holds
                  .readState(target, fixture.lifecycleRequest())
                  .orElseThrow()
                  .isPendingAtExpectedActiveEpoch())
          .isTrue();
      assertThat(scanFixtureHolds(holds, namespace).holds()).containsAll(firstPage.holds());
      for (int page = 1; page < scan.pages(); page++) {
        runnable.run();
        if (!scanFixtureHolds(holds, namespace).holds().contains(target)) break;
      }
    }
    verify(gameSession).read(target);
    assertThat(
            holds.readState(target, fixture.lifecycleRequest()).orElseThrow().holdStatus().name())
        .isEqualTo("COMMITTED");
    assertThat(scanFixtureHolds(holds, namespace).holds())
        .containsAll(firstPage.holds())
        .doesNotContain(target);
    assertThat(
            dsl.fetchSingle(
                    "SELECT canonical_owner_proof_bytes FROM initial_admission_bind_hold "
                        + "WHERE hold_id = ? AND hold_fence = ?",
                    target.holdId(),
                    target.holdFence())
                .get(0, byte[].class))
        .containsExactly(
            GameSessionCanonicalInitialAdmissionOwnerProofCodec.canonicalBytes(terminal));
  }

  private record FixtureScan(
      Set<WorldCanonicalInitialAdmissionHold.HoldIdentity> holds, int pages) {}

  private static FixtureScan scanFixtureHolds(
      WorldCanonicalInitialAdmissionHoldRepository holds, String namespace) {
    Set<WorldCanonicalInitialAdmissionHold.HoldIdentity> selected = new HashSet<>();
    UUID cursor = null;
    int pages = 0;
    do {
      var page = holds.readFixturePendingPage(namespace, cursor);
      pages++;
      selected.addAll(page.holds());
      cursor = page.nextAfter();
    } while (cursor != null);
    return new FixtureScan(Set.copyOf(selected), pages);
  }

  private PreparedFixtureHold prepareActiveFixtureHold() throws Exception {
    return prepareActiveFixtureHold(false);
  }

  private PreparedFixtureHold prepareActiveFixtureHold(boolean installedFirstOpen)
      throws Exception {
    var evidence = controlledEvidence();
    var service = nativeService(evidence);
    assertThat(prepareWithInstallation(service, evidence).status()).isEqualTo("PREPARING");
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    var identity = association.identity();
    var holdRequest =
        new WorldCanonicalInitialAdmissionHold.Request(
            identity.targetNamespace(),
            identity.canonicalTenantId(),
            identity.worldSlug(),
            identity.canonicalRealmId(),
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.canonicalGameInstanceId(),
            association.canonicalVersionId(),
            2L,
            installedFirstOpen
                ? "run-owned-fixture-" + identity.controlPlaneRequestId()
                : "fixture-initial-admission-1",
            "a".repeat(64),
            WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin.NO_PRIOR_POINTER,
            identity.catalogRevision(),
            null);
    var lifecycleRequest =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            UUID.randomUUID(),
            identity.targetNamespace(),
            identity.canonicalTenantId(),
            identity.worldSlug(),
            identity.canonicalGameInstanceId(),
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.publicProduction(),
            identity.controlPlaneRequestId(),
            association.canonicalVersionId(),
            evidence.launchDescriptor().requestDigest(),
            evidence.launchDescriptor().resultDigest(),
            association.runOwnedFixture().fixtureProvenanceDigest());
    var lifecycleRepository =
        new WorldCanonicalInstanceLifecycleReadRepository(
            dsl, transactionManager, associationRepository());
    var holds =
        new WorldCanonicalInitialAdmissionHoldRepository(
            dsl, transactionManager, associationRepository(), lifecycleRepository);
    var preparingRows = allRows(dsl);
    assertThatThrownBy(() -> holds.acquire(holdRequest, lifecycleRequest))
        .isInstanceOf(
            WorldCanonicalInitialAdmissionHoldRepository.InvalidHoldEvidenceException.class)
        .hasMessageContaining("requires the exact current ACTIVE lifecycle epoch");
    assertThat(allRows(dsl)).isEqualTo(preparingRows);

    assertThat(
            RunOwnedWorldFixtureLifecycleTestFactory.activate(
                    service, evidence, controlledInstallation, 1L)
                .status())
        .isEqualTo("ACTIVE");
    return new PreparedFixtureHold(
        association, lifecycleRepository, lifecycleRequest, holds, holdRequest);
  }

  private record PreparedFixtureHold(
      WorldCanonicalInstanceAssociation association,
      WorldCanonicalInstanceLifecycleReadRepository lifecycleRepository,
      WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest,
      WorldCanonicalInitialAdmissionHoldRepository holds,
      WorldCanonicalInitialAdmissionHold.Request holdRequest) {}

  @Test
  void fixturePreparingCannotActivateAcquireHoldsPlaceActorsOrReuseConsumedManifests()
      throws Exception {
    var evidence = controlledEvidence();
    prepareWithInstallation(nativeService(evidence), evidence);
    var association =
        associationRepository()
            .readRunOwnedFixtureAssociation(
                evidence, RunOwnedWorldFixtureEvidenceTestFixtures.request(evidence));
    long id = association.worldInstanceId();
    var original = allRows(dsl);
    for (String status : List.of("ACTIVE", "FAILED_PRE_ACTIVATION", "TERMINATING"))
      assertSqlState(
          () ->
              dsl.execute(
                  "UPDATE world_instance SET status = ?, lifecycle_epoch = 2, row_version = 1 WHERE"
                      + " id = ?",
                  status,
                  id),
          "23514");
    assertSqlState(
        () ->
            dsl.execute(
                "INSERT INTO world_instance SELECT (jsonb_populate_record(NULL::world_instance,"
                    + " to_jsonb(w) || jsonb_build_object('id', ?, 'status', 'ACTIVE'))).* FROM"
                    + " world_instance w WHERE id = ?",
                positiveLong(),
                id),
        "23514");
    assertThatThrownBy(() ->
            associationRepository().activateRunOwnedFixtureInOwnerTransaction(association, 1L, 0L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("writable READ COMMITTED owner transaction");
    assertThat(
            dsl.fetchSingle(
                    "SELECT to_regprocedure(?)",
                    dsl.fetchSingle("SELECT current_schema()").get(0, String.class)
                        + ".world_activate_run_owned_fixture_instance(bigint,bigint,bigint)")
                .get(0))
        .isNull();
    assertThat(
            ownerTransaction()
                .<Boolean>execute(status ->
                    dsl.fetchSingle(
                            "SELECT"
                                + " world_consume_canonical_prepare_execution_manifest('world_instance','INSERT',NULL,to_jsonb(w))"
                                + " FROM world_instance w WHERE id = ?",
                            id)
                        .get(0, Boolean.class)))
        .isFalse();
    assertThat(
            ownerTransaction()
                .<Boolean>execute(status ->
                    dsl.fetchSingle(
                            "SELECT"
                                + " world_consume_region_execution_manifest('region','INSERT',NULL,to_jsonb(r))"
                                + " FROM region r WHERE tenant_id = ? AND version_id = ?",
                            association.worldPrivateKeys().tenantId(),
                            association.worldPrivateKeys().versionId())
                        .get(0, Boolean.class)))
        .isFalse();
    record RawInsertRefusal(String table, String sqlState, String reason) {}
    for (var refusal :
        List.of(
            new RawInsertRefusal(
                "world_canonical_initial_player_location_operation",
                "23514",
                "Initial-location request must be a closed object"),
            new RawInsertRefusal("character_location", "P0002", "query returned no rows"),
            new RawInsertRefusal(
                "world_canonical_player_admission_hold",
                "23514",
                "Run-owned fixture World player-admission holds are disabled")))
      for (boolean omitCanonical : List.of(false, true)) {
        Map<String, Object> selectors = new LinkedHashMap<>();
        selectors.put("world_instance_id", omitCanonical ? id : null);
        selectors.put(
            "canonical_game_instance_id",
            omitCanonical ? null : association.identity().canonicalGameInstanceId().toString());
        assertSqlState(
            () ->
                dsl.execute(
                    "INSERT INTO "
                        + DSL.name(refusal.table())
                        + " SELECT (jsonb_populate_record(NULL::"
                        + DSL.name(refusal.table())
                        + ", ?::jsonb)).*",
                    json(selectors)),
            refusal.sqlState(),
            refusal.reason());
      }
    for (boolean omitCanonical : List.of(false, true)) {
      Map<String, Object> selectors = new LinkedHashMap<>();
      selectors.put(
          "canonical_game_instance_id",
          omitCanonical ? null : association.identity().canonicalGameInstanceId().toString());
      selectors.put("tenant_id", omitCanonical ? association.worldPrivateKeys().tenantId() : null);
      selectors.put(
          "game_instance_id",
          omitCanonical ? association.worldPrivateKeys().gameInstanceId() : null);
      selectors.put(
          "version_id", omitCanonical ? association.worldPrivateKeys().versionId() : null);
      // Fixture holds go through the World owner only; a partial raw row is still refused.
      assertSqlState(
          () ->
              dsl.execute(
                  "INSERT INTO initial_admission_bind_hold SELECT"
                      + " (jsonb_populate_record(NULL::initial_admission_bind_hold, ?::jsonb)).*",
                  json(selectors)),
          omitCanonical ? "23514" : "23502");
    }
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.fetch(
                        "SELECT"
                            + " world_finalize_canonical_initial_admission_hold(NULL::uuid,NULL::uuid,'COMMITTED',NULL::text,NULL::text,NULL::text,NULL::bigint,NULL::timestamptz,false,NULL::bytea,NULL::text)")),
        "23514",
        "terminal proof is incomplete");
    // Invalid controlled bytes with a correct byte digest only pass the preliminary digest
    // check. They are not owner proof or permission to create a fixture hold; NULL selectors
    // must then fail before any candidate, World row or hold can be locked or changed.
    byte[] invalidControlledProbe = "{}".getBytes(StandardCharsets.UTF_8);
    String invalidControlledProbeDigest =
        "sha256:"
            + HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(invalidControlledProbe));
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.fetch(
                        "SELECT"
                            + " world_finalize_canonical_initial_admission_hold(NULL::uuid,NULL::uuid,'COMMITTED',NULL::text,NULL::text,NULL::text,NULL::bigint,TIMESTAMPTZ"
                            + " '2026-10-14T00:00:00Z',false,?::bytea,?::text)",
                        invalidControlledProbe,
                        invalidControlledProbeDigest)),
        "55000",
        "hold identity is missing or untyped");
    assertThat(allRows(dsl)).isEqualTo(original);
    assertNoPendingManifests(id);
    // First OPEN is GS-owned; no manufactured World table, hold or terminal is introduced.
  }

  @Test
  void installedAssociationCheckExpressionsRejectRequiredNullsWithoutUnknowns() {
    // This is a typed CHECK-expression/storage-shape proof, not authorized Human row creation.
    String schemaCheck =
        associationCheckExpression(dsl, "ck_world_canonical_instance_association_schema");
    String digestCheck =
        associationCheckExpression(dsl, "ck_world_canonical_instance_association_digests");

    for (int schemaVersion : List.of(1, 2)) {
      var humanShape = associationShape(schemaVersion);
      assertThat(evaluateAssociationCheck(dsl, schemaCheck, humanShape))
          .as("valid Human schema-%s storage shape", schemaVersion)
          .isTrue();
      assertThat(evaluateAssociationCheck(dsl, digestCheck, humanShape))
          .as("valid Human schema-%s digest shape", schemaVersion)
          .isTrue();

      var missingBinding = new LinkedHashMap<>(humanShape);
      missingBinding.put("canonical_launch_binding_operation_id", null);
      assertThat(evaluateAssociationCheck(dsl, schemaCheck, missingBinding))
          .as("Human schema-%s binding NULL evaluates FALSE", schemaVersion)
          .isFalse();

      var missingReleaseDigest = new LinkedHashMap<>(humanShape);
      missingReleaseDigest.put("release_attestation_digest", null);
      assertThat(evaluateAssociationCheck(dsl, digestCheck, missingReleaseDigest))
          .as("Human schema-%s release digest NULL evaluates FALSE", schemaVersion)
          .isFalse();
    }

    var schema2WithoutCatalog = associationShape(2);
    schema2WithoutCatalog.put("catalog_revision", null);
    assertThat(evaluateAssociationCheck(dsl, schemaCheck, schema2WithoutCatalog))
        .as("Human schema-2 catalog NULL evaluates FALSE")
        .isFalse();

    var fixtureShape = associationShape(3);
    assertThat(evaluateAssociationCheck(dsl, schemaCheck, fixtureShape))
        .as("valid schema-3 fixture storage shape")
        .isTrue();
    assertThat(evaluateAssociationCheck(dsl, digestCheck, fixtureShape))
        .as("schema-3 fixture retains absent Human release digest")
        .isTrue();
    var fixtureWithoutCatalog = new LinkedHashMap<>(fixtureShape);
    fixtureWithoutCatalog.put("catalog_revision", null);
    assertThat(evaluateAssociationCheck(dsl, schemaCheck, fixtureWithoutCatalog))
        .as("schema-3 fixture catalog NULL evaluates FALSE")
        .isFalse();
  }

  @Test
  void malformedAndUnknownPlansAreDeniedBeforeAnyResourceWrite() {
    long before = resourceCount();
    assertSqlState(() -> materialize("{", 9_100_001L, 9_100_002L), "22P02");

    Map<String, Object> unknownPlan = validClosedPlan(UUID.randomUUID(), 9_100_003L, 9_100_004L);
    unknownPlan.put("unrecognized", "must be rejected");
    assertSqlState(
        () -> materialize(json(unknownPlan), 9_100_005L, 9_100_006L),
        "23514",
        "unknown or missing plan field");

    assertThat(resourceCount()).isEqualTo(before);
  }

  @Test
  @SuppressWarnings("unchecked")
  void realWorldOwnersMaterializeSixFixtureMappingsAndReplayExactCommittedBytes() {
    RunOwnedCanonicalWorldLaunchEvidence evidence = controlledEvidence();
    var sourceRepository = new WorldAuthoredSourceIntakeRepository(dsl);
    var versionRepository = new WorldAuthoredVersionIdentityRepository(dsl);
    var associationRepository =
        new WorldCanonicalInstanceAssociationRepository(
            dsl,
            new WorldCompleteLaunchBindingRepository(dsl),
            sourceRepository,
            versionRepository);
    var sourceEvidence = evidence.sourceReceipt().sourceEvidence();
    UUID intakeRequestId = UUID.randomUUID();
    var source =
        ownerTransaction()
            .execute(
                status -> sourceRepository.acceptFresh("dev", intakeRequestId, sourceEvidence));
    assertThat(source).isNotNull();
    assertThat(sourceRepository.read("dev", intakeRequestId)).contains(source);
    var stateRequest =
        new AuthoredWorldVersionStateEvidence.Request(
            1,
            "dev",
            UUID.randomUUID(),
            source.canonicalTenantId(),
            source.worldSlug(),
            source.sourceOperationId(),
            source.sourceEvidenceDigest(),
            evidence.launchDescriptor().versionId());
    var state =
        AuthoredWorldVersionStateEvidence.create(
            stateRequest,
            sourceEvidence,
            evidence.gameSessionAssociation().canonicalVersionId(),
            VersionLifecycleState.VERSION_LIFECYCLE_STATE_PUBLISHED,
            evidence.launchDescriptor().versionStateEpoch());
    var version =
        ownerTransaction().execute(status -> versionRepository.acceptFresh(source, state));
    assertThat(version).isNotNull();
    assertThat(
            versionRepository.readByCanonicalVersion(
                "dev",
                source.canonicalTenantId(),
                source.worldSlug(),
                version.canonicalVersionId()))
        .contains(version);

    // Establish V68's OPEN publication-owner prerequisite through its actual repository. This is
    // an owner lock, not a Draft commit, revision, capture, freeze, or publication authorization.
    var fenceRepository = new WorldDesignPublicationFenceRepository(dsl, sourceRepository);
    var binding =
        new OwnerBinding(
            "dev",
            source.canonicalTenantId(),
            version.canonicalVersionId(),
            version.operationId(),
            version.gameDesignVersionId(),
            source.intakeRequestId(),
            source.operationId(),
            source.requestDigest(),
            source.sourceOperationId(),
            source.sourceEvidenceDigest(),
            source.receiptDigest());

    var gs = evidence.gameSessionAssociation();
    var descriptor = evidence.launchDescriptor();
    var request =
        new PreparedWorldInstanceRequest(
            gs.gameSessionTenantId(),
            gs.gameInstanceId(),
            descriptor.gameTemplateId(),
            evidence.capability().operationId(),
            descriptor.launchDescriptorId(),
            descriptor.versionId(),
            null,
            descriptor.runtimeFlagsJson(),
            descriptor.generationConfigRevision(),
            descriptor.releaseBundleId(),
            descriptor.publishedReleaseBundleRef(),
            descriptor.versionStateEpoch(),
            null);
    WorldCanonicalInstanceAssociation allocated =
        ownerTransaction(evidence)
            .execute(status -> {
              fenceRepository.lockOpen(binding);
              var association =
                  associationRepository.allocateRunOwnedFixtureInOwnerTransaction(
                      evidence, request, source, version);
              return association;
            });
    assertThat(allocated).isNotNull();
    assertNoPendingManifests(allocated.worldInstanceId());
    var association = associationRepository.readRunOwnedFixtureAssociation(evidence, request);
    assertThat(association.isRunOwnedFixture()).isTrue();
    assertThat(association.worldInstanceId()).isEqualTo(allocated.worldInstanceId());
    assertThat(association.versionIdentity()).isEqualTo(version);
    assertThat(association.runOwnedFixture().sourceIntakeReceipt()).isEqualTo(source);
    var plan = RunOwnedWorldFixedPresetResources.plan(evidence, source, version);
    assertThat(RunOwnedWorldFixedPresetResources.plan(association, source, version).planJson())
        .isEqualTo(plan.planJson());
    long worldId = association.worldInstanceId();
    long privateKey = association.worldPrivateKeys().gameInstanceId();
    long before = resourceCount();

    // Negative SQL inputs use the actual retained World images. They establish statement
    // rollback and exact-row denial only; they do not supply authenticated GS transport proof.
    Map<String, Object> allocationWorld =
        objectMapper.readValue(
            dsl.fetchSingle("SELECT to_jsonb(w)::text FROM world_instance w WHERE id = ?", worldId)
                .get(0, String.class),
            Map.class);
    for (String automaticField :
        List.of(
            "created_at",
            "updated_at",
            "row_version",
            "failure_reason",
            "termination_request_id",
            "terminated_at")) {
      allocationWorld.remove(automaticField);
    }
    Map<String, Object> allocationAssociation =
        objectMapper.readValue(
            dsl.fetchSingle(
                    "SELECT to_jsonb(a)::text FROM world_canonical_instance_association a WHERE"
                        + " world_instance_id = ?",
                    worldId)
                .get(0, String.class),
            Map.class);
    // Retained fixture values cannot replay an association INSERT outside the atomic owner;
    // changing a row field cannot turn those values into a new execution authorization either.
    String unmanifestedAssociation = json(allocationAssociation);
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.execute(
                        "INSERT INTO world_canonical_instance_association SELECT"
                            + " (jsonb_populate_record(NULL::world_canonical_instance_association,"
                            + " ?::jsonb)).*",
                        unmanifestedAssociation)),
        "23514",
        "exact one-use transaction execution manifest");
    Map<String, Object> changedUnmanifestedAssociation = new LinkedHashMap<>(allocationAssociation);
    changedUnmanifestedAssociation.put("game_session_tenant_id", gs.gameSessionTenantId() + 1);
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.execute(
                        "INSERT INTO world_canonical_instance_association SELECT"
                            + " (jsonb_populate_record(NULL::world_canonical_instance_association,"
                            + " ?::jsonb)).*",
                        json(changedUnmanifestedAssociation))),
        "23514",
        "exact one-use transaction execution manifest");
    assertThat(resourceCount()).isEqualTo(before);
    assertNoPendingManifests(worldId);

    long rejectedWorldId =
        dsl.fetchSingle("SELECT nextval('world_instance_id_seq')").get(0, Long.class);
    long rejectedPrivateKey =
        dsl.fetchSingle("SELECT nextval('world_canonical_private_game_instance_key_seq')")
            .get(0, Long.class);
    String rejectedCanonicalId = UUID.randomUUID().toString();
    String rejectedOperationId = UUID.randomUUID().toString();
    allocationWorld.put("id", rejectedWorldId);
    allocationWorld.put("game_instance_id", rejectedPrivateKey);
    allocationWorld.put("canonical_game_instance_id", rejectedCanonicalId);
    allocationWorld.put("control_plane_request_id", rejectedOperationId);
    allocationAssociation.put("world_instance_id", rejectedWorldId);
    allocationAssociation.put("private_game_instance_key", rejectedPrivateKey);
    allocationAssociation.put("canonical_game_instance_id", rejectedCanonicalId);
    allocationAssociation.put("control_plane_request_id", rejectedOperationId);

    assertThat(allocationWorld).containsEntry("private_fresh_operation_id", null);
    Map<String, Object> incompleteAllocationWorld = new LinkedHashMap<>(allocationWorld);
    incompleteAllocationWorld.remove("private_fresh_operation_id");
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.fetchSingle(
                        "SELECT world_allocate_run_owned_fixture_instance(?::jsonb, ?::jsonb)",
                        json(incompleteAllocationWorld),
                        json(allocationAssociation))),
        "P0001",
        "Fixture allocation requires complete exact owner row values");
    assertThat(resourceCount()).isEqualTo(before);
    assertNoPendingManifests(rejectedWorldId);

    Map<String, Object> changedAllocationWorld = new LinkedHashMap<>(allocationWorld);
    changedAllocationWorld.put("game_session_tenant_id", gs.gameSessionTenantId() + 1);
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.fetchSingle(
                        "SELECT world_allocate_run_owned_fixture_instance(?::jsonb, ?::jsonb)",
                        json(changedAllocationWorld),
                        json(allocationAssociation))),
        "23514",
        "no exact transaction execution manifest");
    assertThat(resourceCount()).isEqualTo(before);
    assertNoPendingManifests(rejectedWorldId);

    // This value is not in the World row. Its association CHECK fails after the exact World
    // insert consumes its manifest, proving that the SQL owner cannot leave a half allocation.
    Map<String, Object> changedAllocationAssociation = new LinkedHashMap<>(allocationAssociation);
    changedAllocationAssociation.put("descriptor_request_digest", "invalid");
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.fetchSingle(
                        "SELECT world_allocate_run_owned_fixture_instance(?::jsonb, ?::jsonb)",
                        json(allocationWorld),
                        json(changedAllocationAssociation))),
        "23514");
    assertThat(resourceCount()).isEqualTo(before);
    assertThat(dsl.fetchValue("SELECT count(*) FROM world_instance WHERE id = ?", rejectedWorldId))
        .isEqualTo(0L);
    assertThat(
            dsl.fetchValue(
                "SELECT count(*) FROM world_canonical_instance_association WHERE world_instance_id"
                    + " = ?",
                rejectedWorldId))
        .isEqualTo(0L);
    assertNoPendingManifests(rejectedWorldId);

    Map<String, Object> changedSeal = objectMapper.readValue(plan.planJson(), Map.class);
    changedSeal.put("presetSealDigest", VALID_DIGEST);
    assertSqlState(
        () -> materialize(json(changedSeal), worldId, privateKey), "23514", "preset seal differs");
    Map<String, Object> changedProvenance = objectMapper.readValue(plan.planJson(), Map.class);
    changedProvenance.put("fixturePolicyEvidenceDigest", VALID_DIGEST);
    changedProvenance.put("presetSealDigest", framedSeal(changedProvenance));
    assertSqlState(() -> materialize(json(changedProvenance), worldId, privateKey), "23514");
    assertThat(resourceCount()).isEqualTo(before);
    assertNoPendingManifests(worldId);

    // The existing canonical-tenant guards forbid introducing an unowned row through SQL. Keep
    // this deny boundary enabled instead of manufacturing preexisting corruption by bypassing it.
    assertSqlState(
        () ->
            ownerTransaction()
                .executeWithoutResult(status ->
                    dsl.execute(
                        "INSERT INTO region (tenant_id, version_id, name, shard_id,"
                            + " generation_seed, spacing_multiplier, version) VALUES (?, ?,"
                            + " 'unowned resource', 0, 0, 1.0, 0)",
                        source.localTenantKey(),
                        version.localVersionKey())),
        "23514",
        "no exact transaction execution manifest");
    assertThat(resourceCount()).isEqualTo(before);

    var result =
        ownerTransaction(evidence)
            .execute(status -> {
              fenceRepository.lockOpen(binding);
              var replayAllocation =
                  associationRepository.allocateRunOwnedFixtureInOwnerTransaction(
                      evidence, request, source, version);
              assertThat(replayAllocation.worldInstanceId()).isEqualTo(worldId);
              return RunOwnedWorldFixedPresetResources.materialize(
                  dsl, evidence, plan, worldId, privateKey);
            });
    assertThat(result).isNotNull();
    assertThat(result.regionCount()).isEqualTo(1);
    assertThat(result.zoneCount()).isEqualTo(1);
    assertThat(result.roomCount()).isEqualTo(2);
    assertThat(result.exitCount()).isEqualTo(2);
    var readbackRowsBefore = allRows(dsl);
    assertFixedPresetReadbackMode(
        "writable READ COMMITTED",
        plan,
        worldId,
        privateKey,
        result,
        false,
        TransactionDefinition.ISOLATION_READ_COMMITTED,
        "read committed",
        true,
        readbackRowsBefore);
    assertFixedPresetReadbackMode(
        "read-only REPEATABLE READ",
        plan,
        worldId,
        privateKey,
        result,
        true,
        TransactionDefinition.ISOLATION_REPEATABLE_READ,
        "repeatable read",
        true,
        readbackRowsBefore);
    assertFixedPresetReadbackMode(
        "read-only SERIALIZABLE",
        plan,
        worldId,
        privateKey,
        result,
        true,
        TransactionDefinition.ISOLATION_SERIALIZABLE,
        "serializable",
        true,
        readbackRowsBefore);
    assertFixedPresetReadbackMode(
        "read-only READ COMMITTED",
        plan,
        worldId,
        privateKey,
        result,
        true,
        TransactionDefinition.ISOLATION_READ_COMMITTED,
        "read committed",
        false,
        readbackRowsBefore);
    assertFixedPresetReadbackMode(
        "writable REPEATABLE READ",
        plan,
        worldId,
        privateKey,
        result,
        false,
        TransactionDefinition.ISOLATION_REPEATABLE_READ,
        "repeatable read",
        false,
        readbackRowsBefore);
    assertFixedPresetReadbackMode(
        "writable SERIALIZABLE",
        plan,
        worldId,
        privateKey,
        result,
        false,
        TransactionDefinition.ISOLATION_SERIALIZABLE,
        "serializable",
        false,
        readbackRowsBefore);
    assertFixedPresetReadbackMode(
        "writable READ UNCOMMITTED",
        plan,
        worldId,
        privateKey,
        result,
        false,
        TransactionDefinition.ISOLATION_READ_UNCOMMITTED,
        "read uncommitted",
        false,
        readbackRowsBefore);
    assertThat(RunOwnedWorldFixedPresetResources.readCommitted(dsl, plan, worldId, privateKey))
        .as("standalone readback in PostgreSQL's implicit writable READ COMMITTED transaction")
        .isEqualTo(result);
    assertThat(allRows(dsl))
        .as("no row or byte changes after standalone readback")
        .isEqualTo(readbackRowsBefore);
    assertRoomReadbackRequiresBothRooms(plan, worldId, privateKey, readbackRowsBefore);
    assertNoPendingManifests(worldId);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_authored_topology_identity WHERE"
                    + " fixture_world_instance_id = ? AND preparation_authority_kind ="
                    + " 'RUN_OWNED_FIXTURE' AND fixture_operation_id = ? AND"
                    + " fixture_provenance_digest = ? AND request_id IS NULL AND commit_id IS NULL"
                    + " AND revision_id IS NULL AND revision_order IS NULL",
                worldId,
                evidence.capability().operationId(),
                evidence.fixtureProvenanceDigest()))
        .isEqualTo(6L);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_authored_topology_identity WHERE tenant_id = ? AND"
                    + " version_id = ?",
                source.localTenantKey(),
                version.localVersionKey()))
        .isEqualTo(6L);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_topology_draft_commit WHERE local_tenant_key = ? AND"
                    + " local_version_key = ?",
                source.localTenantKey(),
                version.localVersionKey()))
        .isZero();
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_design_revision_ledger WHERE tenant_id = ? AND"
                    + " version_id = ?",
                source.localTenantKey(),
                version.localVersionKey()))
        .isZero();
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_canonical_instance_topology_identity WHERE"
                    + " world_instance_id = ?",
                worldId))
        .isEqualTo(6L);
    assertNoPendingManifests(worldId);

    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_canonical_preparation_start_location WHERE"
                    + " world_instance_id = ?",
                worldId))
        .isZero();

    var retained =
        dsl.fetchSingle(
            "SELECT input_json, graph_bytes, graph_sha256, input_digest, capture_id FROM"
                + " world_canonical_instance_preparation WHERE world_instance_id = ?",
            worldId);
    assertThat(retained.get("input_json", String.class)).isEqualTo(plan.planJson());
    assertThat(retained.get("graph_bytes", byte[].class))
        .isEqualTo(plan.planJson().getBytes(StandardCharsets.UTF_8));
    assertThat(retained.get("graph_sha256", String.class)).isEqualTo(plan.expectedGraphSha256());
    assertThat(retained.get("input_digest", String.class)).isEqualTo(plan.presetSealDigest());
    assertThat(retained.get("capture_id")).isNull();
    long materializedCount = resourceCount();
    String retainedWorld =
        scalarText(
            "SELECT to_jsonb(w)::text || w.xmin::text FROM world_instance w WHERE id = ?", worldId);
    String retainedPreparation =
        scalarText(
            "SELECT to_jsonb(p)::text || p.xmin::text FROM world_canonical_instance_preparation p"
                + " WHERE world_instance_id = ?",
            worldId);
    var replayResult =
        ownerTransaction(evidence)
            .execute(status -> {
              fenceRepository.lockOpen(binding);
              var replayAllocation =
                  associationRepository.allocateRunOwnedFixtureInOwnerTransaction(
                      evidence, request, source, version);
              assertThat(replayAllocation.worldInstanceId()).isEqualTo(worldId);
              return RunOwnedWorldFixedPresetResources.materialize(
                  dsl, evidence, plan, worldId, privateKey);
            });
    assertThat(replayResult).isEqualTo(result);
    assertThat(resourceCount()).isEqualTo(materializedCount);
    assertThat(
            scalarText(
                "SELECT to_jsonb(w)::text || w.xmin::text FROM world_instance w WHERE id = ?",
                worldId))
        .isEqualTo(retainedWorld);
    assertThat(
            scalarText(
                "SELECT to_jsonb(p)::text || p.xmin::text FROM world_canonical_instance_preparation"
                    + " p WHERE world_instance_id = ?",
                worldId))
        .isEqualTo(retainedPreparation);
    assertNoPendingManifests(worldId);
  }

  private WorldLifecycleCommandServiceImpl nativeService(
      RunOwnedCanonicalWorldLaunchEvidence evidence) {
    return nativeService(evidence, new AtomicInteger());
  }

  private WorldLifecycleCommandServiceImpl nativeService(
      RunOwnedCanonicalWorldLaunchEvidence evidence, AtomicInteger upstreamReads) {
    return nativeService(evidence, upstreamReads, null);
  }

  private WorldLifecycleCommandServiceImpl nativeService(
      RunOwnedCanonicalWorldLaunchEvidence evidence,
      AtomicInteger upstreamReads,
      RunOwnedCanonicalWorldLaunchEvidenceProvider authenticatedProvider) {
    return nativeService(
        evidence, upstreamReads, authenticatedProvider, new WorldInstanceRepository(dsl));
  }

  private WorldLifecycleCommandServiceImpl nativeService(
      RunOwnedCanonicalWorldLaunchEvidence evidence,
      AtomicInteger upstreamReads,
      RunOwnedCanonicalWorldLaunchEvidenceProvider authenticatedProvider,
      WorldInstanceRepository worldInstances) {
    // Only upstream replies are controlled. The fixture bridge uses real World SQL owners.
    var source = mock(AuthoredWorldSourceClient.class);
    when(source.read(any()))
        .thenAnswer(invocation -> {
          upstreamReads.incrementAndGet();
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          return evidence.sourceReceipt().sourceEvidence();
        });
    var versions = mock(AuthoredWorldVersionStateClient.class);
    when(versions.read(any()))
        .thenAnswer(invocation -> {
          upstreamReads.incrementAndGet();
          assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
          AuthoredWorldVersionStateEvidence.Request request = invocation.getArgument(0);
          return AuthoredWorldVersionStateEvidence.create(
              request,
              evidence.sourceReceipt().sourceEvidence(),
              evidence.gameSessionAssociation().canonicalVersionId(),
              VersionLifecycleState.VERSION_LIFECYCLE_STATE_PUBLISHED,
              evidence.launchDescriptor().versionStateEpoch());
        });
    // Package preparation consumes the closed-parser carrier directly; this enabled provider
    // supplies configuration only and does not pretend to read files or authenticate producers.
    var provider =
        new RunOwnedCanonicalWorldLaunchEvidenceProvider(
            true,
            "/controlled-unused-capability",
            "/controlled-unused-receipt",
            evidence.capability().runId(),
            evidence.capability().composeProjectName(),
            new CommonGrpcClientProperties(),
            gameDesignClient,
            null,
            null,
            "dev");
    return RunOwnedWorldFixtureLifecycleTestFactory.create(
        dsl,
        transactionManager,
        authenticatedProvider == null ? provider : authenticatedProvider,
        source,
        versions,
        gameDesignClient,
        entityManagementClient,
        worldInstances);
  }

  private WorldCanonicalInstanceAssociationRepository associationRepository() {
    return new WorldCanonicalInstanceAssociationRepository(
        dsl,
        new WorldCompleteLaunchBindingRepository(dsl),
        new WorldAuthoredSourceIntakeRepository(dsl),
        new WorldAuthoredVersionIdentityRepository(dsl));
  }

  private static OwnerBinding binding(
      WorldAuthoredSourceIntakeReceipt source, WorldAuthoredVersionIdentityReceipt version) {
    return new OwnerBinding(
        source.targetNamespace(),
        source.canonicalTenantId(),
        version.canonicalVersionId(),
        version.operationId(),
        version.gameDesignVersionId(),
        source.intakeRequestId(),
        source.operationId(),
        source.requestDigest(),
        source.sourceOperationId(),
        source.sourceEvidenceDigest(),
        source.receiptDigest());
  }

  private static <T> T withControlledPeer(Supplier<T> action) {
    var certificate = mock(GrpcPeerCertificateEvidence.class);
    when(certificate.leafSha256()).thenReturn("a".repeat(64));
    var context =
        Context.ROOT
            .withValue(
                GrpcPeerIdentity.CONTEXT_KEY,
                new GrpcPeerIdentity(
                    "spiffe://firemud/ns/dev/sa/game-session-service",
                    "dev",
                    "game-session-service"))
            .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, certificate);
    var previous = context.attach();
    try {
      return action.get();
    } finally {
      context.detach(previous);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("controlled barrier timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("controlled barrier interrupted", interrupted);
    }
  }

  private static Map<String, List<String>> allRows(DSLContext connection) {
    String schema = connection.fetchSingle("SELECT current_schema()").get(0, String.class);
    assertThat(schema).isNotBlank();
    var tables =
        connection
            .fetch(
                "SELECT tablename FROM pg_tables WHERE schemaname = ? ORDER BY tablename", schema)
            .getValues(0, String.class);
    assertThat(tables).isNotEmpty().contains("world_instance");
    Map<String, List<String>> rows = new LinkedHashMap<>();
    for (String table : tables)
      rows.put(
          table,
          connection
              .fetch(
                  "SELECT to_jsonb(retained)::text || ':xmin=' || retained.xmin::text FROM "
                      + DSL.name(schema, table)
                      + " retained ORDER BY 1")
              .getValues(0, String.class));
    return rows;
  }

  private void assertPresetContent(WorldCanonicalInstanceAssociation association) {
    var definition = RunOwnedWorldFixedPresetResources.definition();
    long worldId = association.worldInstanceId();
    var templates =
        dsl.fetch(
            "SELECT family, template_id FROM world_authored_topology_identity WHERE"
                + " fixture_world_instance_id = ? ORDER BY family, template_id",
            worldId);
    Map<UUID, String> expected = new LinkedHashMap<>();
    expected.put(definition.region().templateId(), "REGION");
    expected.put(definition.zone().templateId(), "ZONE");
    definition.rooms().forEach(room -> expected.put(room.templateId(), "ROOM"));
    definition.exits().forEach(exit -> expected.put(exit.templateId(), "ROOM_EXIT"));
    assertThat(
            templates.intoMap(
                record -> record.get("template_id", UUID.class),
                record -> record.get("family", String.class)))
        .isEqualTo(expected);
    var runtime =
        dsl.fetch(
            "SELECT family, template_id FROM world_canonical_instance_topology_identity WHERE"
                + " world_instance_id = ? ORDER BY family, template_id",
            worldId);
    assertThat(
            runtime.intoMap(
                record -> record.get("template_id", UUID.class),
                record -> record.get("family", String.class)))
        .isEqualTo(expected);
    assertThat(
            scalarLong(
                "SELECT count(*) FROM world_authored_topology_identity t JOIN"
                    + " world_canonical_instance_topology_identity r ON r.world_instance_id ="
                    + " t.fixture_world_instance_id AND r.family = t.family AND r.template_id ="
                    + " t.template_id AND r.template_private_row_key = t.private_row_key WHERE"
                    + " t.fixture_world_instance_id = ?",
                worldId))
        .isEqualTo(6L);
    var region =
        dsl.fetchSingle(
            "SELECT t.name, t.spacing_multiplier, t.generation_seed, r.name AS runtime_name, r.spacing_multiplier AS runtime_spacing, r.generation_seed AS runtime_seed, r.canonical_region_instance_id, r.operational_region_id, mi.runtime_identity FROM world_authored_topology_identity m JOIN region t ON t.id = m.private_row_key JOIN world_canonical_instance_topology_identity mi ON mi.world_instance_id = m.fixture_world_instance_id AND mi.template_id = m.template_id JOIN region_instance r ON r.id = mi.runtime_row_id WHERE m.fixture_world_instance_id = ? AND m.family = 'REGION'",
            worldId);
    UUID canonicalRegion = region.get("canonical_region_instance_id", UUID.class);
    assertThat(canonicalRegion).isNotNull().isEqualTo(region.get("runtime_identity", UUID.class));
    assertThat(region.get("operational_region_id", UUID.class))
        .isNotNull()
        .isNotEqualTo(new UUID(0, 0))
        .isNotEqualTo(canonicalRegion);
    assertThat(region.get("name", String.class)).isEqualTo(definition.region().name());
    assertThat(region.get("runtime_name", String.class)).isEqualTo(definition.region().name());
    assertThat(region.get("spacing_multiplier", Double.class))
        .isEqualTo(definition.region().spacingMultiplier());
    assertThat(region.get("runtime_spacing", Double.class))
        .isEqualTo(definition.region().spacingMultiplier());
    assertThat(region.get("generation_seed", Long.class))
        .isEqualTo(definition.region().generationSeed());
    assertThat(region.get("runtime_seed", Long.class))
        .isEqualTo(definition.region().generationSeed());
    var zone =
        dsl.fetchSingle(
            "SELECT z.name, zi.name AS runtime_name FROM world_authored_topology_identity m JOIN"
                + " zone z ON z.id = m.private_row_key JOIN"
                + " world_canonical_instance_topology_identity mi ON mi.world_instance_id ="
                + " m.fixture_world_instance_id AND mi.template_id = m.template_id JOIN"
                + " zone_instance zi ON zi.id = mi.runtime_row_id JOIN"
                + " world_authored_topology_identity rm ON rm.fixture_world_instance_id ="
                + " m.fixture_world_instance_id AND rm.family = 'REGION' AND rm.private_row_key ="
                + " z.region_id JOIN world_canonical_instance_topology_identity ri ON"
                + " ri.world_instance_id = mi.world_instance_id AND ri.template_id = rm.template_id"
                + " AND ri.runtime_row_id = zi.region_instance_id WHERE m.fixture_world_instance_id"
                + " = ? AND m.family = 'ZONE'",
            worldId);
    assertThat(zone.get("name", String.class)).isEqualTo(definition.zone().name());
    assertThat(zone.get("runtime_name", String.class)).isEqualTo(definition.zone().name());
    for (var room : definition.rooms()) {
      var actual =
          dsl.fetchSingle(
              "SELECT r.name, r.description, ri.name AS runtime_name, ri.description AS"
                  + " runtime_description FROM world_authored_topology_identity m JOIN room r ON"
                  + " r.id = m.private_row_key JOIN world_canonical_instance_topology_identity mi"
                  + " ON mi.world_instance_id = m.fixture_world_instance_id AND mi.template_id ="
                  + " m.template_id JOIN room_instance ri ON ri.id = mi.runtime_row_id AND"
                  + " ri.room_instance_row_id = mi.runtime_room_instance_id JOIN"
                  + " world_authored_topology_identity zm ON zm.fixture_world_instance_id ="
                  + " m.fixture_world_instance_id AND zm.family = 'ZONE' AND zm.private_row_key ="
                  + " r.zone_id JOIN world_canonical_instance_topology_identity zi ON"
                  + " zi.world_instance_id = mi.world_instance_id AND zi.template_id ="
                  + " zm.template_id AND zi.runtime_row_id = ri.zone_instance_id WHERE"
                  + " m.fixture_world_instance_id = ? AND m.template_id = ?",
              worldId,
              room.templateId());
      assertThat(actual.get("name", String.class)).isEqualTo(room.name());
      assertThat(actual.get("runtime_name", String.class)).isEqualTo(room.name());
      assertThat(actual.get("description", String.class)).isEqualTo(room.description());
      assertThat(actual.get("runtime_description", String.class)).isEqualTo(room.description());
    }
    for (var exit : definition.exits()) {
      var actual =
          dsl.fetchSingle(
              "SELECT e.direction, e.cost, re.direction AS runtime_direction, re.cost AS"
                  + " runtime_cost FROM world_authored_topology_identity m JOIN room_exit e ON e.id"
                  + " = m.private_row_key JOIN world_canonical_instance_topology_identity mi ON"
                  + " mi.world_instance_id = m.fixture_world_instance_id AND mi.template_id ="
                  + " m.template_id JOIN room_instance_exit re ON re.id = mi.runtime_row_id JOIN"
                  + " world_authored_topology_identity fm ON fm.fixture_world_instance_id ="
                  + " m.fixture_world_instance_id AND fm.template_id = ? AND fm.private_row_key ="
                  + " e.from_room_id JOIN world_authored_topology_identity tm ON"
                  + " tm.fixture_world_instance_id = m.fixture_world_instance_id AND tm.template_id"
                  + " = ? AND tm.private_row_key = e.to_room_id JOIN"
                  + " world_canonical_instance_topology_identity fi ON fi.world_instance_id ="
                  + " mi.world_instance_id AND fi.template_id = fm.template_id AND"
                  + " fi.runtime_room_instance_id = re.from_room_instance_record_id JOIN"
                  + " world_canonical_instance_topology_identity ti ON ti.world_instance_id ="
                  + " mi.world_instance_id AND ti.template_id = tm.template_id AND"
                  + " ti.runtime_room_instance_id = re.to_room_instance_record_id WHERE"
                  + " m.fixture_world_instance_id = ? AND m.template_id = ?",
              exit.fromRoomTemplateId(),
              exit.toRoomTemplateId(),
              worldId,
              exit.templateId());
      assertThat(actual.get("direction", String.class)).isEqualTo(exit.direction());
      assertThat(actual.get("runtime_direction", String.class)).isEqualTo(exit.direction());
      assertThat(actual.get("cost", Integer.class)).isEqualTo(exit.cost());
      assertThat(actual.get("runtime_cost", Integer.class)).isEqualTo(exit.cost());
    }
    var source = association.runOwnedFixture().sourceIntakeReceipt();
    var plan =
        RunOwnedWorldFixedPresetResources.plan(association, source, association.versionIdentity());
    var read = new TransactionTemplate(transactionManager);
    read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    read.setReadOnly(true);
    assertThat(
            read.<String>execute(status ->
                RunOwnedWorldFixedPresetResources.readCommitted(
                        dsl, plan, worldId, association.worldPrivateKeys().gameInstanceId())
                    .graphSha256()))
        .isEqualTo(plan.expectedGraphSha256());
  }

  private DriverManagerDataSource dataSource(String schema) {
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    return source;
  }

  private static List<String> versions(DSLContext connection) {
    return connection
        .fetch(
            "SELECT version FROM "
                + DSL.name(HISTORY)
                + " WHERE version IS NOT NULL ORDER BY installed_rank")
        .getValues(0, String.class);
  }

  private static List<String> remainingVersions() {
    List<String> versions = new ArrayList<>(remainingVersionsThrough(1042));
    versions.add("1042.1");
    versions.add("1042.2");
    versions.add("1042.3");
    versions.add("1042.4");
    versions.add("1042.5");
    versions.add("1042.6");
    versions.add("1042.7");
    versions.add("1042.8");
    versions.add("1042.9");
    versions.add("1042.10");
    versions.add("1042.11");
    versions.add("1042.12");
    versions.add("1042.13");
    versions.add("1044");
    versions.add("1044.1");
    versions.add("1045");
    versions.add("1046");
    versions.add("1047");
    versions.add("1048");
    versions.add("1049");
    versions.add("1050");
    versions.add("1070");
    versions.add("1070.1");
    versions.add("1070.2");
    versions.add("1070.3");
    versions.add("1070.4");
    versions.add("1070.5");
    versions.add("1070.6");
    versions.add("1070.7");
    versions.add("1070.8");
    versions.add("1070.9");
    versions.add("1070.10");
    versions.add("1071");
    versions.add("1072");
    versions.add("1073");
    versions.add("1074");
    versions.add("1075");
    versions.add("1076");
    versions.add("1077");
    versions.add("1078");
    versions.add("1079");
    versions.add("1080");
    versions.add("1081");
    versions.add("1082");
    versions.add("1083");
    return List.copyOf(versions);
  }

  private static int resolvedVersionedMigrationCount(Flyway flyway) {
    int count = 0;
    for (var migration : flyway.info().all()) if (migration.getVersion() != null) count++;
    return count;
  }

  private static List<String> remainingVersionsThrough(int latestWorldVersion) {
    List<String> versions = new ArrayList<>(List.of("1008", "1009", "1009.1"));
    for (int version = 1010; version <= latestWorldVersion; version++)
      versions.add(Integer.toString(version));
    return List.copyOf(versions);
  }

  private long scalarLong(String sql, Object... bindings) {
    return Objects.requireNonNull(dsl.fetchSingle(sql, bindings).get(0, Long.class));
  }

  private String scalarText(String sql, Object... bindings) {
    return Objects.requireNonNull(dsl.fetchSingle(sql, bindings).get(0, String.class));
  }

  private String associationCheckExpression(DSLContext connection, String constraintName) {
    return Objects.requireNonNull(
        connection
            .fetchSingle(
                "SELECT pg_get_expr(c.conbin, c.conrelid) FROM pg_constraint c "
                    + "WHERE c.conrelid = 'world_canonical_instance_association'::regclass "
                    + "AND c.contype = 'c' AND c.conname = ?",
                constraintName)
            .get(0, String.class));
  }

  private Boolean evaluateAssociationCheck(
      DSLContext connection, String expression, Map<String, Object> typedShape) {
    return connection
        .fetchSingle(
            "SELECT ("
                + expression
                + ") FROM jsonb_populate_record(NULL::world_canonical_instance_association,"
                + " ?::jsonb) AS candidate",
            json(typedShape))
        .get(0, Boolean.class);
  }

  private static Map<String, Object> associationShape(int schemaVersion) {
    Map<String, Object> shape = new LinkedHashMap<>();
    shape.put("schema_version", schemaVersion);
    shape.put("canonical_authority_kind", schemaVersion == 3 ? "RUN_OWNED_FIXTURE" : null);
    shape.put("canonical_realm_id", schemaVersion == 1 ? null : UUID.randomUUID().toString());
    shape.put("catalog_revision", schemaVersion == 1 ? null : 1L);
    shape.put(
        "canonical_launch_binding_operation_id",
        schemaVersion == 3 ? null : UUID.randomUUID().toString());
    shape.put("release_attestation_digest", schemaVersion == 3 ? null : VALID_DIGEST);
    shape.put("source_evidence_digest", VALID_DIGEST);
    shape.put("intake_request_digest", VALID_DIGEST);
    shape.put("intake_receipt_digest", VALID_DIGEST);
    shape.put("descriptor_request_digest", VALID_DIGEST);
    shape.put("descriptor_result_digest", VALID_DIGEST);
    if (schemaVersion == 3) {
      shape.put("fixture_provenance_digest", VALID_DIGEST);
      shape.put("game_session_tenant_id", 1L);
      shape.put("game_session_game_instance_id", 1L);
      shape.put("game_design_version_id", 1L);
      shape.put("preparation_input_digest", VALID_DIGEST);
      shape.put("preparing_lifecycle_epoch", 1L);
      shape.put("game_session_association_response_bytes", "\\x01");
    }
    return shape;
  }

  private TransactionTemplate ownerTransaction() {
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return transaction;
  }

  /** Hold only the explicit synthetic installation while the existing actual owner commits. */
  private TransactionTemplate ownerTransaction(RunOwnedCanonicalWorldLaunchEvidence evidence) {
    TransactionTemplate transaction =
        new TransactionTemplate(transactionManager) {
          @Override
          public <T> T execute(TransactionCallback<T> action) {
            return controlledInstallation.withLaunchOwners(
                evidence.gameSessionAssociation().gameInstanceUuid(), () -> super.execute(action));
          }
        };
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    return transaction;
  }

  private WorldInstanceLifecycleSnapshotDto prepareWithInstallation(
      WorldLifecycleCommandServiceImpl service, RunOwnedCanonicalWorldLaunchEvidence evidence) {
    return controlledInstallation.withLaunchOwners(
        evidence.gameSessionAssociation().gameInstanceUuid(),
        () -> RunOwnedWorldFixtureLifecycleTestFactory.prepare(service, evidence));
  }

  private WorldRuntimeInstallationRegistry registerControlledInstallation(
      boolean placementAwareCleanup) {
    return registerControlledInstallation(placementAwareCleanup, false);
  }

  private WorldRuntimeInstallationRegistry registerControlledInstallation(
      boolean placementAwareCleanup, boolean controlledKindShape) {
    String schema = dsl.fetchSingle("SELECT current_schema()").get(0, String.class);
    var artifact = objectMapper.createObjectNode();
    artifact.put("schema", "firemud-runtime-installation-inventory/v1");
    artifact.put("artifactId", UUID.randomUUID().toString());
    artifact.put("installationId", UUID.randomUUID().toString());
    artifact.put("environment", "local-dev");
    artifact.put(
        "generation",
        controlledKindShape ? "firemud-play-abcdef12" : "synthetic-fixture-installation-v1");
    artifact.put("clusterUid", "synthetic-cluster");
    artifact.put("namespaceUid", "synthetic-namespace");
    artifact.put("namespace", "dev");
    artifact.put("sourceCommit", "a".repeat(40));
    artifact.put("renderedManifestDigest", "sha256:" + "a".repeat(64));
    artifact.put("declarationsDigest", "sha256:" + "b".repeat(64));
    var executor = artifact.putObject("executor");
    executor.put(
        "identity",
        controlledKindShape
            ? "local-kind-fixture-owner/v1"
            : "synthetic-world-fixed-preset-fixture/v1");
    executor.put("versionDigest", "sha256:" + "c".repeat(64));
    var bindings = artifact.putObject("inputBindings");
    for (String category :
        List.of(
            "migrations",
            "configurations",
            "mountedResources",
            "secretContracts",
            "externalBindings")) bindings.putArray(category);
    var members = artifact.putArray("members");
    if (controlledKindShape) {
      // Stipulated Game Session installation catalog; this test exercises World SQL,
      // not remote catalog authentication or a live Kind deployment.
      var gs = members.addObject();
      gs.put("workloadApiVersion", "v1");
      gs.put("workloadKind", "Pod");
      gs.put("workloadNamespace", "dev");
      gs.put("workloadName", "game-session-service");
      gs.put("containerKind", "APPLICATION");
      gs.put("containerName", "game-session-service");
      gs.put("image", "registry.example/synthetic/gs@sha256:" + "e".repeat(64));
      gs.put("ownerId", "game-session-service");
      gs.put("ownership", "RUNTIME_OWNER");
      var gsSource = gs.putArray("catalogSources").addObject();
      gsSource.put("sourceId", "controlled-gs-sql");
      gsSource.put("contract", "game-session-runtime-family-catalog/v1");
      gsSource.put("epoch", "1");
      gsSource.put("digest", "sha256:" + "f".repeat(64));
      var gsFamilies = gs.putArray("families");
      for (String name :
          List.of(
              "game_instances",
              "game_session_canonical_realm_catalog",
              "gameplay_admission_pointer",
              "gameplay_tenant_shared_playable_state_namespace")) {
        var family = gsFamilies.addObject();
        family.put("familyId", name);
        family.put("catalogSourceId", "controlled-gs-sql");
        family.put("replacementClass", name.equals("game_instances") ? "S3" : "S1");
        var cleanup = family.putObject("cleanupContract");
        cleanup.put("operation", "gs-cleanup-run-owned-first-open/v1");
        cleanup.put("requestIdentity", "world-runtime-termination-snapshot/v1");
        cleanup.put("acknowledgement", "gs-run-owned-first-open-cleanup-ack/v1");
        cleanup.put("retention", "gs-run-owned-first-open-retain-namespace-and-history/v1");
      }
    }
    var member = members.addObject();
    member.put("workloadApiVersion", "v1");
    member.put("workloadKind", "Pod");
    member.put("workloadNamespace", "dev");
    member.put("workloadName", "world-management-service");
    member.put("containerKind", "APPLICATION");
    member.put("containerName", "world-management-service");
    member.put("image", "registry.example/synthetic/world@sha256:" + "d".repeat(64));
    member.put("ownerId", "world-management-service");
    member.put("ownership", "RUNTIME_OWNER");
    var source = member.putArray("catalogSources").addObject();
    source.put("sourceId", "synthetic-world-sql");
    source.put("contract", "world-runtime-family-catalog/v1");
    var latestCatalog =
        dsl.fetchSingle(
            "SELECT catalog_epoch,catalog_digest FROM world_runtime_family_catalog_epoch ORDER BY"
                + " catalog_epoch DESC LIMIT 1");
    source.put("epoch", latestCatalog.get("catalog_epoch", Long.class).toString());
    source.put("digest", latestCatalog.get("catalog_digest", String.class));
    var families = member.putArray("families");
    List<String> names = new ArrayList<>();
    if (placementAwareCleanup) {
      names.add("character_location");
    }
    names.addAll(
        List.of(
            "region_instance",
            "room_instance",
            "room_instance_exit",
            "world_instance",
            "zone_instance"));
    String contractVersion = placementAwareCleanup ? "v2" : "v1";
    for (String name : names) {
      var family = families.addObject();
      family.put("familyId", name);
      family.put("catalogSourceId", "synthetic-world-sql");
      family.put("replacementClass", "S3");
      var cleanup = family.putObject("cleanupContract");
      cleanup.put("operation", "world-cleanup-run-owned-fixed-preset/" + contractVersion);
      cleanup.put("requestIdentity", "world-runtime-termination-snapshot/v1");
      cleanup.put("acknowledgement", "world-run-owned-fixed-preset-cleanup-ack/" + contractVersion);
      cleanup.put(
          "retention",
          placementAwareCleanup
              ? "world-run-owned-fixed-preset-retain-fenced-placement/v2"
              : "world-run-owned-fixed-preset-retain-provenance/v1");
    }
    byte[] exact = objectMapper.writeValueAsBytes(artifact);
    var registry =
        new WorldRuntimeInstallationRegistry(
            dsl,
            transactionManager,
            schema,
            "dev",
            () ->
                new WorldRuntimeInstallationRegistry.HeldInstallation() {
                  private boolean closed;

                  @Override
                  public byte[] exactArtifactBytes() {
                    return exact.clone();
                  }

                  @Override
                  public void requireCurrent() {
                    if (closed)
                      throw new IllegalStateException("Synthetic installation hold is closed");
                  }

                  @Override
                  public void close() {
                    closed = true;
                  }
                });
    registry.register();
    return registry;
  }

  private void assertFixedPresetReadbackMode(
      String mode,
      RunOwnedWorldFixedPresetResources.FixedPresetPlan plan,
      long worldId,
      long privateGameInstanceKey,
      RunOwnedWorldFixedPresetResources.MaterializedFixedPreset expected,
      boolean readOnly,
      int isolationLevel,
      String expectedIsolation,
      boolean supported,
      Map<String, List<String>> rowsBefore) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(isolationLevel);
    transaction.setReadOnly(readOnly);
    if (supported) {
      RunOwnedWorldFixedPresetResources.MaterializedFixedPreset actual =
          transaction.execute(status ->
              readPresetInCurrentTransaction(
                  plan, worldId, privateGameInstanceKey, readOnly, expectedIsolation));
      assertThat(actual).as(mode).isEqualTo(expected);
    } else {
      assertSqlState(
          () ->
              transaction.execute(status ->
                  readPresetInCurrentTransaction(
                      plan, worldId, privateGameInstanceKey, readOnly, expectedIsolation)),
          "23514",
          "Run-owned fixed-preset readback requires an owner read transaction");
    }
    assertThat(allRows(dsl)).as("no row or byte changes after " + mode).isEqualTo(rowsBefore);
    assertNoPendingManifests(worldId);
  }

  private void assertRoomReadbackRequiresBothRooms(
      RunOwnedWorldFixedPresetResources.FixedPresetPlan plan,
      long worldId,
      long privateGameInstanceKey,
      Map<String, List<String>> rowsBefore) {
    String schema = dsl.fetchSingle("SELECT current_schema()").get(0, String.class);
    String originalRoutine =
        DSL.name(schema, "world_read_run_owned_fixed_preset") + "(text,text,bigint,bigint)";
    String installedDefinition =
        dsl.fetchSingle("SELECT pg_get_functiondef(?::regprocedure)", originalRoutine)
            .get(0, String.class);
    var originalReadback =
        RunOwnedWorldFixedPresetResources.readCommitted(dsl, plan, worldId, privateGameInstanceKey);
    String roomCountStart =
        "OR (SELECT count(*)\n"
            + "        FROM \""
            + schema
            + "\".world_authored_topology_identity m\n"
            + "        JOIN \""
            + schema
            + "\".room r ON r.id = m.private_row_key";
    String anyRoomStart =
        "OR NOT EXISTS (\n"
            + "        SELECT 1\n"
            + "        FROM \""
            + schema
            + "\".world_authored_topology_identity m\n"
            + "        JOIN \""
            + schema
            + "\".room r ON r.id = m.private_row_key";
    String roomCountEnd =
        "AND ri.zone_instance_id = zi.runtime_row_id)) <> 2\n"
            + "        OR (SELECT count(*) FROM \""
            + schema
            + "\".world_authored_topology_identity m\n"
            + "            JOIN \""
            + schema
            + "\".room_exit e";
    String anyRoomEnd =
        "AND ri.zone_instance_id = zi.runtime_row_id))\n"
            + "        OR (SELECT count(*) FROM \""
            + schema
            + "\".world_authored_topology_identity m\n"
            + "            JOIN \""
            + schema
            + "\".room_exit e";
    String callArguments = "(?, ?, ?, ?)";
    for (var roomMismatch :
        List.of(
            Map.entry("Candle-lit Antechamber", "Candle-lit Antechamber (test-only mismatch)"),
            Map.entry("Smith''s Annex", "Smith''s Annex (test-only mismatch)"))) {
      String expectedRoomName = "r.name = '" + roomMismatch.getKey() + "'";
      String substitutedRoomName = "r.name = '" + roomMismatch.getValue() + "'";
      String changedRoomDefinition =
          replaceExactlyOnce(
              installedDefinition,
              expectedRoomName,
              substitutedRoomName,
              "fixed room expectation " + roomMismatch.getKey());

      String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
      String oldName = "world_test_old_room_readback_" + suffix;
      String currentName = "world_test_current_room_readback_" + suffix;
      String oldQualifiedName = DSL.name(schema, oldName).toString();
      String currentQualifiedName = DSL.name(schema, currentName).toString();
      String nameAnchor = "world_read_run_owned_fixed_preset(";
      String oldDefinition =
          replaceExactlyOnce(
              changedRoomDefinition,
              nameAnchor,
              oldName + "(",
              "old test function name for " + roomMismatch.getKey());
      String currentDefinition =
          replaceExactlyOnce(
              changedRoomDefinition,
              nameAnchor,
              currentName + "(",
              "current test function name for " + roomMismatch.getKey());
      oldDefinition =
          replaceExactlyOnce(
              oldDefinition,
              roomCountStart,
              anyRoomStart,
              "old room predicate start for " + roomMismatch.getKey());
      oldDefinition =
          replaceExactlyOnce(
              oldDefinition,
              roomCountEnd,
              anyRoomEnd,
              "old room predicate end for " + roomMismatch.getKey());

      try {
        dsl.execute(oldDefinition);
        dsl.execute(currentDefinition);
        assertThat(
                dsl.fetchOne(
                    "SELECT * FROM " + oldQualifiedName + callArguments,
                    plan.planJson(),
                    plan.expectedContentDigest(),
                    worldId,
                    privateGameInstanceKey))
            .as(
                "the former any-matching-room check accepts a mismatch for "
                    + roomMismatch.getKey())
            .isNotNull();
        assertSqlState(
            () ->
                dsl.fetchOne(
                    "SELECT * FROM " + currentQualifiedName + callArguments,
                    plan.planJson(),
                    plan.expectedContentDigest(),
                    worldId,
                    privateGameInstanceKey),
            "23514",
            "RUN_OWNED_WORLD_FIXED_PRESET_TOPOLOGY_MISMATCH");
        assertThat(allRows(dsl))
            .as("test-local read copies preserve rows and xmin for " + roomMismatch.getKey())
            .isEqualTo(rowsBefore);
      } finally {
        dsl.execute(
            "DROP FUNCTION IF EXISTS "
                + oldQualifiedName
                + "(text,text,bigint,bigint), "
                + currentQualifiedName
                + "(text,text,bigint,bigint)");
      }
    }
    assertThat(
            RunOwnedWorldFixedPresetResources.readCommitted(
                dsl, plan, worldId, privateGameInstanceKey))
        .as("the installed committed read remains unchanged after the controlled copies")
        .isEqualTo(originalReadback);
    assertThat(allRows(dsl))
        .as("the installed read and test-local copies preserve every stored row and xmin")
        .isEqualTo(rowsBefore);
  }

  private static String replaceExactlyOnce(
      String source, String anchor, String replacement, String description) {
    int offset = source.indexOf(anchor);
    assertThat(offset).as(description + " anchor exists").isGreaterThanOrEqualTo(0);
    assertThat(source.indexOf(anchor, offset + anchor.length()))
        .as(description + " anchor is unique")
        .isEqualTo(-1);
    return source.substring(0, offset) + replacement + source.substring(offset + anchor.length());
  }

  private RunOwnedWorldFixedPresetResources.MaterializedFixedPreset readPresetInCurrentTransaction(
      RunOwnedWorldFixedPresetResources.FixedPresetPlan plan,
      long worldId,
      long privateGameInstanceKey,
      boolean readOnly,
      String expectedIsolation) {
    var settings =
        dsl.fetchSingle(
            "SELECT current_setting('transaction_isolation'), "
                + "current_setting('transaction_read_only')");
    assertThat(settings.get(0, String.class)).isEqualTo(expectedIsolation);
    assertThat(settings.get(1, String.class)).isEqualTo(readOnly ? "on" : "off");
    return RunOwnedWorldFixedPresetResources.readCommitted(
        dsl, plan, worldId, privateGameInstanceKey);
  }

  private void assertNoPendingManifests(long worldInstanceId) {
    assertThat(
            scalarLong(
                "SELECT (SELECT count(*) FROM world_region_draft_execution_manifest WHERE"
                    + " fixture_world_instance_id = ?) + (SELECT count(*) FROM"
                    + " world_canonical_instance_preparation_execution_manifest WHERE"
                    + " fixture_world_instance_id = ?)",
                worldInstanceId,
                worldInstanceId))
        .isZero();
  }

  /**
   * Mirrors Java's length-framed seal for closed negative SQL inputs, never grants owner authority.
   */
  private static String framedSeal(Map<String, Object> plan) {
    List<String> fields =
        List.of(
            "presetId",
            "expectedContentDigest",
            "targetNamespace",
            "fixtureOperationId",
            "claimDigest",
            "fixturePolicyRequestDigest",
            "fixturePolicyEvidenceDigest",
            "fixturePolicyBytesDigest",
            "lifecycleBindingDigest",
            "gameSessionResponseBytesDigest",
            "canonicalTenantId",
            "worldSlug",
            "worldSourceIntakeOperationId",
            "sourceOperationId",
            "sourceEvidenceDigest",
            "sourceReceiptDigest",
            "worldLocalTenantKey",
            "worldVersionIdentityOperationId",
            "canonicalVersionId",
            "gameDesignVersionId",
            "versionEvidenceDigest",
            "worldLocalVersionKey",
            "launchDescriptorId",
            "descriptorRequestDigest",
            "descriptorResultDigest",
            "descriptorRuntimeFlagsJson",
            "launchGameDesignVersionId",
            "releaseBundleId",
            "publishedReleaseBundleRef",
            "manifestHash",
            "generationConfigRevision",
            "versionStateEpoch",
            "gameSessionTenantId",
            "gameSessionGameInstanceId",
            "gameSessionGameInstanceUuid",
            "gameSessionCanonicalTenantId",
            "gameSessionCanonicalVersionId",
            "playableStateNamespaceId",
            "canonicalRealmId",
            "playableStateScope",
            "publicProduction",
            "catalogRevision",
            "gameTemplateId");
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      frame(digest, "firemud-world-run-owned-fixed-preset-binding/v1");
      for (String field : fields) frame(digest, Objects.requireNonNull(plan.get(field)).toString());
      return "sha256:" + HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static void frame(MessageDigest digest, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
    digest.update(bytes);
  }

  private void materialize(String planJson, long worldInstanceId, long privateGameInstanceKey) {
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.executeWithoutResult(status ->
        dsl.fetch(
            "SELECT * FROM world_materialize_run_owned_fixed_preset(?, ?, ?, ?)",
            planJson,
            CONTENT_DIGEST,
            worldInstanceId,
            privateGameInstanceKey));
  }

  private long resourceCount() {
    return Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT (SELECT count(*) FROM world_instance) + (SELECT count(*) FROM region) +"
                    + " (SELECT count(*) FROM zone) + (SELECT count(*) FROM room) + (SELECT"
                    + " count(*) FROM room_exit) + (SELECT count(*) FROM"
                    + " world_authored_topology_identity) + (SELECT count(*) FROM region_instance)"
                    + " + (SELECT count(*) FROM zone_instance) + (SELECT count(*) FROM"
                    + " room_instance) + (SELECT count(*) FROM room_instance_exit) + (SELECT"
                    + " count(*) FROM world_canonical_instance_topology_identity) + (SELECT"
                    + " count(*) FROM world_canonical_instance_preparation)"),
            "resource count query returned no row")
        .get(0, Long.class);
  }

  private static Map<String, Object> validClosedPlan(
      UUID canonicalGameInstanceId, long tenantKey, long versionKey) {
    Map<String, Object> plan = new LinkedHashMap<>();
    plan.put("canonicalRealmId", UUID.randomUUID());
    plan.put("canonicalTenantId", UUID.randomUUID());
    plan.put("canonicalVersionId", UUID.randomUUID());
    plan.put("catalogRevision", 1L);
    plan.put("claimDigest", "a".repeat(64));
    plan.put("descriptorRequestDigest", VALID_DIGEST);
    plan.put("descriptorResultDigest", VALID_DIGEST);
    plan.put("descriptorRuntimeFlagsJson", "{}");
    plan.put("expectedContentDigest", CONTENT_DIGEST);
    plan.put("fixtureOperationId", UUID.randomUUID());
    plan.put("fixturePolicyBytesDigest", VALID_DIGEST);
    plan.put("fixturePolicyEvidenceDigest", VALID_DIGEST);
    plan.put("fixturePolicyRequestDigest", VALID_DIGEST);
    plan.put("gameDesignVersionId", 1L);
    plan.put("gameSessionCanonicalTenantId", UUID.randomUUID());
    plan.put("gameSessionCanonicalVersionId", UUID.randomUUID());
    plan.put("gameSessionGameInstanceId", 1L);
    plan.put("gameSessionGameInstanceUuid", canonicalGameInstanceId);
    plan.put("gameSessionResponseBytesDigest", VALID_DIGEST);
    plan.put("gameSessionTenantId", 1L);
    plan.put("gameTemplateId", 1L);
    plan.put("generationConfigRevision", "fixture-test");
    plan.put("launchDescriptorId", "fixture-test");
    plan.put("launchGameDesignVersionId", 1L);
    plan.put("lifecycleBindingDigest", VALID_DIGEST);
    plan.put("manifestHash", "fixture-test");
    plan.put("playableStateNamespaceId", UUID.randomUUID());
    plan.put("playableStateScope", "SHARED");
    plan.put("presetId", "firemud-demo-topology-v1");
    plan.put("presetSealDigest", VALID_DIGEST);
    plan.put("publicProduction", false);
    plan.put("publishedReleaseBundleRef", "fixture-test");
    plan.put("releaseBundleId", 1L);
    plan.put("schemaVersion", 1);
    plan.put("sourceEvidenceDigest", VALID_DIGEST);
    plan.put("sourceOperationId", UUID.randomUUID());
    plan.put("sourceReceiptDigest", VALID_DIGEST);
    plan.put("targetNamespace", "firemud");
    plan.put("topology", topology());
    plan.put("versionEvidenceDigest", VALID_DIGEST);
    plan.put("versionStateEpoch", 1L);
    plan.put("worldLocalTenantKey", tenantKey);
    plan.put("worldLocalVersionKey", versionKey);
    plan.put("worldSlug", "fixture-test");
    plan.put("worldSourceIntakeOperationId", UUID.randomUUID());
    plan.put("worldVersionIdentityOperationId", UUID.randomUUID());
    plan.put("presetSealDigest", framedSeal(plan));
    return plan;
  }

  private static List<Map<String, Object>> topology() {
    return List.of(
        Map.of(
            "family", "REGION",
            "templateId", "9affa11b-02f5-3cc9-a50e-6760083c71e9",
            "name", "Demo Region",
            "spacingMultiplier", 1.0,
            "generationSeed", 0),
        Map.of(
            "family", "ZONE",
            "templateId", "936c4d65-c460-3b73-9f4e-6ee6295bca24",
            "parentRegionTemplateId", "9affa11b-02f5-3cc9-a50e-6760083c71e9",
            "name", "Demo Zone"),
        Map.of(
            "family", "ROOM",
            "templateId", "c6058518-f9e0-3f26-9b05-2bc786095089",
            "parentZoneTemplateId", "936c4d65-c460-3b73-9f4e-6ee6295bca24",
            "name", "Candle-lit Antechamber",
            "description",
                "Stalactites drip along the northern wall while a faint draft carries the smell of"
                    + " damp earth from the lower tunnels. Torches flicker in alcoves, casting"
                    + " motion into the shadowy archway to the north."),
        Map.of(
            "family", "ROOM",
            "templateId", "e74cca03-3b53-3edc-84f5-890651f5fea8",
            "parentZoneTemplateId", "936c4d65-c460-3b73-9f4e-6ee6295bca24",
            "name", "Smith's Annex",
            "description",
                "An anvil, banked coals, and orderly tool racks mark this alcove as a working annex"
                    + " off the starter chamber."),
        Map.of(
            "family", "ROOM_EXIT",
            "templateId", "18c4b7a2-6498-3865-a464-814b56e4d4c2",
            "fromRoomTemplateId", "c6058518-f9e0-3f26-9b05-2bc786095089",
            "toRoomTemplateId", "e74cca03-3b53-3edc-84f5-890651f5fea8",
            "direction", "NORTH",
            "cost", 1),
        Map.of(
            "family", "ROOM_EXIT",
            "templateId", "ab46ef8f-e74f-3197-be62-9785ef63242e",
            "fromRoomTemplateId", "e74cca03-3b53-3edc-84f5-890651f5fea8",
            "toRoomTemplateId", "c6058518-f9e0-3f26-9b05-2bc786095089",
            "direction", "SOUTH",
            "cost", 1));
  }

  private String json(Map<String, Object> value) {
    return objectMapper.writeValueAsString(value);
  }

  private static long positiveLong() {
    return Math.max(1L, UUID.randomUUID().getLeastSignificantBits() & Long.MAX_VALUE);
  }

  private static void assertSqlState(
      org.assertj.core.api.ThrowableAssert.ThrowingCallable action, String state) {
    assertSqlState(action, state, null);
  }

  private static void assertSqlState(
      org.assertj.core.api.ThrowableAssert.ThrowingCallable action, String state, String message) {
    assertThatThrownBy(action)
        .satisfies(failure -> {
          Throwable cause = failure;
          while (cause.getCause() != null) {
            cause = cause.getCause();
          }
          assertThat(cause).isInstanceOf(PSQLException.class);
          PSQLException postgresFailure = (PSQLException) cause;
          assertThat(postgresFailure.getSQLState()).isEqualTo(state);
          if (message != null) {
            assertThat(postgresFailure.getMessage()).contains(message);
          }
        });
  }

  private RunOwnedCanonicalWorldLaunchEvidence controlledEvidence() {
    return RunOwnedWorldFixtureEvidenceTestFixtures.create(objectMapper);
  }
}
