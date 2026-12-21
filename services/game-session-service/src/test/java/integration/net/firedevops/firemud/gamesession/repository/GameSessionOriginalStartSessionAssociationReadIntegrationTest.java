package integration.net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.gamedesign.CompleteLaunchBindingEvidence;
import net.firedevops.firemud.common.gamedesign.RealmPolicyPublishedEvidence;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadEvidence.InitialConfigured;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence;
import net.firedevops.firemud.common.gamesession.HistoricalOriginalStartSessionOwnerEvidence;
import net.firedevops.firemud.common.gamesession.HistoricalOriginalStartSessionOwnerEvidenceGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundle;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamesession.dto.CreateCanonicalRealmCatalogRequest;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository.LaunchAssociationOwnerReadMismatchException;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository.OriginalStartSessionAssociation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerTestFixtures;
import net.firedevops.firemud.gamesession.repository.GameSessionAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalRealmCatalogRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalStartingInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalStartingInstanceRepository.StartingInstance;
import net.firedevops.firemud.gamesession.repository.GameSessionFreshTenantAssociationRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionLaunchDescriptorRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptClaim;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.ReservationResult;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionTemplateAssociationRepository;
import net.firedevops.firemud.gamesession.service.FreshGameSessionTenantAssociation;
import net.firedevops.firemud.gamesession.service.impl.HistoricalOriginalStartSessionOwnerEvidenceReadGrpcService;
import net.firedevops.firemud.gamesession.v1.HistoricalOriginalStartSessionOwnerEvidenceReadServiceGrpc;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

/**
 * PostgreSQL proof that the World handoff is bound to the original retained StartSession owner.
 * Uses existing typed repository fixtures; it is not Account/World producer or through-commit
 * authority proof.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class GameSessionOriginalStartSessionAssociationReadIntegrationTest {
  private static final UUID CANONICAL_VERSION =
      UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final String MIGRATION_LOCATION =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();
  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void readsOnlyTheExactRetainedAssociationAndDescriptorForTheOriginalPendingAttempt() {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "original-association-handoff-positive");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(30));
    OwnerBackedStarting starting = fixture.startWithOwnerPins(tuple);

    OriginalStartSessionAssociation read =
        fixture.read(selector(starting.startingInstance().launchAssociation())).orElseThrow();

    assertThat(read.association()).isEqualTo(starting.startingInstance().launchAssociation());
    assertThat(read.postAuthorizationExecutionTuple().canonicalBytes())
        .containsExactly(tuple.canonicalBytes());
    assertThat(read.ownerAttemptId()).isEqualTo(starting.claim().ownerAttemptId());
    assertThat(read.ownerFence()).isEqualTo(starting.claim().ownerFence()).isPositive();
    var catalog =
        fixture
            .dsl()
            .fetchOne(
                "SELECT realm_id, catalog_revision FROM game_session_canonical_realm_catalog "
                    + "WHERE target_namespace = ? AND canonical_tenant_id = ?",
                fixture.namespace(),
                fixture.tenantId());
    assertThat(catalog).isNotNull();
    assertThat(read.canonicalRealmId()).isEqualTo(catalog.get("realm_id", UUID.class));
    assertThat(read.catalogRevision()).isEqualTo(catalog.get("catalog_revision", Long.class));
    assertThat(
            fixture
                .dsl()
                .fetchCount(
                    DSL.table(DSL.name("game_session_start_session_template_association_pin"))))
        .isEqualTo(1);
    assertThat(
            fixture
                .dsl()
                .fetchCount(
                    DSL.table(DSL.name("game_session_start_session_launch_descriptor_pin"))))
        .isEqualTo(1);
  }

  @Test
  void accountOperationSelectorReadsOnlyActualTupleMutationAttemptAndFenceWithoutWrites() {
    var tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "account-original-association-positive");
    var fixture = fixture(tuple, Duration.ofSeconds(30));
    var starting = fixture.startWithOwnerPins(tuple);
    var selector = selector(starting.startingInstance().launchAssociation());
    var before = originalOwnerRows(fixture);
    var request =
        accountSelector(
            selector,
            tuple,
            starting.claim().ownerMutationId(),
            starting.claim().ownerAttemptId(),
            starting.claim().ownerFence());
    var actual = fixture.read(request).orElseThrow();
    assertThat(actual.postAuthorizationExecutionTuple().canonicalBytes())
        .containsExactly(tuple.canonicalBytes());
    assertThat(actual.ownerAttemptId()).isEqualTo(starting.claim().ownerAttemptId());
    assertThat(actual.ownerFence()).isEqualTo(starting.claim().ownerFence());
    assertThat(actual.association()).isEqualTo(starting.startingInstance().launchAssociation());
    var worldRead = fixture.read(selector).orElseThrow();
    assertThat(actual.canonicalRealmId()).isEqualTo(worldRead.canonicalRealmId());
    assertThat(actual.catalogRevision()).isEqualTo(worldRead.catalogRevision());
    assertThat(
            fixture.read(
                accountSelector(
                    selector,
                    tuple,
                    UUID.randomUUID(),
                    starting.claim().ownerAttemptId(),
                    starting.claim().ownerFence())))
        .isEmpty();
    assertThat(
            fixture.read(
                accountSelector(
                    selector,
                    tuple,
                    starting.claim().ownerMutationId(),
                    UUID.randomUUID(),
                    starting.claim().ownerFence())))
        .isEmpty();
    assertThat(
            fixture.read(
                accountSelector(
                    selector,
                    tuple,
                    starting.claim().ownerMutationId(),
                    starting.claim().ownerAttemptId(),
                    starting.claim().ownerFence() + 1)))
        .isEmpty();
    var substitutedTuple =
        StartSessionPostAuthorizationExecutionTuple.createHuman(
            tuple.preAuthorizationTuple(),
            tuple.authenticatedWorkloadIdentity(),
            "arfp/v1/test-key/" + "c".repeat(64),
            tuple.reservationOwnerId(),
            tuple.reservationClaimFence(),
            tuple.authorityEvidenceBundleBytes(),
            tuple.bundleReference());
    assertThat(
            fixture.read(
                accountSelector(
                    selector,
                    substitutedTuple,
                    starting.claim().ownerMutationId(),
                    starting.claim().ownerAttemptId(),
                    starting.claim().ownerFence())))
        .isEmpty();
    assertThat(originalOwnerRows(fixture)).isEqualTo(before);
  }

  private static CanonicalGameInstanceLaunchAssociationReadEvidence.Request accountSelector(
      CanonicalGameInstanceLaunchAssociationReadEvidence.Request selector,
      StartSessionPostAuthorizationExecutionTuple tuple,
      UUID mutation,
      UUID attempt,
      long fence) {
    return new CanonicalGameInstanceLaunchAssociationReadEvidence.Request(
        selector.readRequestId(),
        selector.targetNamespace(),
        selector.canonicalTenantId(),
        selector.worldSlug(),
        selector.gameInstanceUuid(),
        selector.controlPlaneRequestId(),
        selector.launchDescriptorId(),
        selector.expectedDescriptorRequestDigest(),
        selector.expectedDescriptorResultDigest(),
        selector.expectedReleaseAttestationEvidenceDigest(),
        new CanonicalGameInstanceLaunchAssociationReadEvidence.OriginalOperation(
            tuple.canonicalBytes(), mutation, attempt, fence));
  }

  private static java.util.Map<String, java.util.List<String>> originalOwnerRows(Fixture fixture) {
    var result = new java.util.TreeMap<String, java.util.List<String>>();
    for (String table :
        java.util.List.of(
            "game_session_start_session_operator_attempt",
            "game_session_start_session_template_association_pin",
            "game_session_start_session_launch_descriptor_pin",
            "game_session_canonical_instance_launch",
            "game_instances")) {
      result.put(
          table,
          fixture
              .dsl()
              .fetch(
                  "SELECT row_to_json(t)::text AS body FROM "
                      + table
                      + " t ORDER BY row_to_json(t)::text")
              .getValues("body", String.class));
    }
    return result;
  }

  @Test
  void absentOriginalAttemptAndPinsDoNotExposeTheStartingAssociation() {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "original-association-handoff-no-owner");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(30));
    assertThatThrownBy(() -> fixture.startWithoutOwnerPins(tuple))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Exact canonical pins are required before STARTING");
    assertThat(count(fixture, "game_instances")).isZero();
    assertThat(count(fixture, "game_session_canonical_instance_launch")).isZero();
  }

  @Test
  void changedDescriptorSelectorFailsClosedAgainstTheRetainedOwnerRead() {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "original-association-handoff-mismatch");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(30));
    OwnerBackedStarting starting = fixture.startWithOwnerPins(tuple);
    var exact = selector(starting.startingInstance().launchAssociation());
    var changed =
        new CanonicalGameInstanceLaunchAssociationReadEvidence.Request(
            exact.readRequestId(),
            exact.targetNamespace(),
            exact.canonicalTenantId(),
            exact.worldSlug(),
            exact.gameInstanceUuid(),
            exact.controlPlaneRequestId(),
            exact.launchDescriptorId(),
            exact.expectedDescriptorRequestDigest(),
            "sha256:" + "c".repeat(64),
            exact.expectedReleaseAttestationEvidenceDigest());

    assertThatThrownBy(() -> fixture.read(changed))
        .isInstanceOf(LaunchAssociationOwnerReadMismatchException.class);
  }

  @Test
  void expiredOwnerLeaseHidesOtherwiseRetainedAssociationEvidence() throws Exception {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "original-association-handoff-expired");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(5));
    OwnerBackedStarting starting = fixture.startWithOwnerPins(tuple);
    Thread.sleep(5_250L);

    var selector = selector(starting.startingInstance().launchAssociation());
    assertThat(fixture.read(selector)).isEmpty();
    var before = originalOwnerRows(fixture);
    assertThat(
            fixture.read(
                accountSelector(
                    selector,
                    tuple,
                    starting.claim().ownerMutationId(),
                    starting.claim().ownerAttemptId(),
                    starting.claim().ownerFence())))
        .isEmpty();
    assertThat(originalOwnerRows(fixture)).isEqualTo(before);
  }

  @Test
  void historicalReadReturnsExactEvidenceAfterLeaseExpiryWithoutWritingOwnerState()
      throws Exception {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "historical-original-association-expired");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(5));
    OwnerBackedStarting starting = fixture.startWithOwnerPins(tuple);
    HistoricalOriginalStartSessionOwnerEvidence.Request request = historicalRequest(starting);
    int attemptsBefore = count(fixture, "game_session_start_session_operator_attempt");
    int selectionPinsBefore = count(fixture, "game_session_start_session_template_association_pin");
    int descriptorPinsBefore = count(fixture, "game_session_start_session_launch_descriptor_pin");
    int associationsBefore = count(fixture, "game_session_canonical_instance_launch");
    Thread.sleep(5_250L);

    var evidence = fixture.historicalRead(request).orElseThrow();

    assertThat(evidence.originalTuple().canonicalBytes()).containsExactly(tuple.canonicalBytes());
    assertThat(evidence.ownerAttemptId()).isEqualTo(starting.claim().ownerAttemptId());
    assertThat(evidence.ownerFence()).isEqualTo(starting.claim().ownerFence()).isPositive();
    assertThat(evidence.accountRedemptionProjection())
        .containsExactly(
            GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.projection(tuple)
                .canonicalBytes());
    assertThat(evidence.firstSelection().request().selection())
        .isInstanceOf(InitialConfigured.class);
    assertThat(evidence.firstSelection().association().templateId())
        .isEqualTo(tuple.preAuthorizationTuple().action().target().gameTemplateId());
    assertThat(evidence.descriptorPin().outcome())
        .isInstanceOf(
            net.firedevops.firemud.common.gamedesign.StartSessionLaunchDescriptorGrpcCodec
                .DescriptorOutcome.class);
    assertThat(evidence.launchAssociation().gameInstanceUuid())
        .isEqualTo(starting.startingInstance().gameInstanceUuid());
    assertThat(evidence.launchAssociation().launchBindingEvidence())
        .isEqualTo(starting.startingInstance().launchAssociation().launchBindingEvidence());
    assertThat(count(fixture, "game_session_start_session_operator_attempt"))
        .isEqualTo(attemptsBefore);
    assertThat(count(fixture, "game_session_start_session_template_association_pin"))
        .isEqualTo(selectionPinsBefore);
    assertThat(count(fixture, "game_session_start_session_launch_descriptor_pin"))
        .isEqualTo(descriptorPinsBefore);
    assertThat(count(fixture, "game_session_canonical_instance_launch"))
        .isEqualTo(associationsBefore);
  }

  @Test
  void physicalMtlsHistoricalRpcReadsDatabaseAfterOwnerAndReferenceExpiryWithoutWriting(
      @TempDir Path certificates) throws Exception {
    String namespace = "world-runtime";
    TestIdentity serverIdentity =
        identity(certificates, "server", namespace, "game-session-service");
    TestIdentity worldIdentity =
        identity(certificates, "world", namespace, "world-management-service");
    TestIdentity accountIdentity = identity(certificates, "account", namespace, "account-service");
    TestIdentity wrongIdentity =
        identity(certificates, "wrong", namespace, "logging-admin-service");
    Fixture fixture = prepareFixture(Duration.ofSeconds(5));
    java.time.Instant referenceExpiry =
        java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).plusSeconds(30);
    var tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest
            .tupleWithAuthorizationExpiry("historical-socket-expired", referenceExpiry);
    OwnerBackedStarting starting = fixture.startWithOwnerPins(tuple);
    var request = historicalRequest(starting);
    assertThat(fixture.read(selector(starting.startingInstance().launchAssociation()))).isPresent();
    assertThat(ownerLeaseExpired(fixture, starting)).isFalse();
    assertThat(java.time.Instant.now()).isBefore(referenceExpiry);
    String before = ownerRows(fixture);
    var producer =
        new HistoricalOriginalStartSessionOwnerEvidenceReadGrpcService(fixture.reads(), namespace);
    Server server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(
                            serverIdentity.key(), serverIdentity.certificate()))
                    .trustManager(
                        worldIdentity.certificate(),
                        accountIdentity.certificate(),
                        wrongIdentity.certificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(ServerInterceptors.intercept(producer, new GrpcPeerIdentityInterceptor()))
            .build()
            .start();
    try {
      long expiryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
      while (!ownerLeaseExpired(fixture, starting)
          || java.time.Instant.now().isBefore(referenceExpiry)) {
        if (System.nanoTime() >= expiryDeadline) {
          throw new AssertionError(
              "Owner and authorization reference did not expire in the bounded proof window");
        }
        Thread.sleep(10L);
      }
      assertThat(ownerLeaseExpired(fixture, starting)).isTrue();
      assertThat(java.time.Instant.now()).isAfterOrEqualTo(referenceExpiry);
      assertThat(fixture.read(selector(starting.startingInstance().launchAssociation()))).isEmpty();
      for (TestIdentity caller : List.of(worldIdentity, accountIdentity)) {
        ManagedChannel channel = historicalChannel(server.getPort(), serverIdentity, caller);
        try {
          var response =
              HistoricalOriginalStartSessionOwnerEvidenceReadServiceGrpc.newBlockingStub(channel)
                  .withDeadlineAfter(10, TimeUnit.SECONDS)
                  .readHistoricalOriginalStartSessionOwnerEvidence(
                      HistoricalOriginalStartSessionOwnerEvidenceGrpcCodec.toRequest(request));
          var result =
              HistoricalOriginalStartSessionOwnerEvidenceGrpcCodec.fromResponse(request, response);
          assertThat(result.originalTuple().canonicalBytes())
              .containsExactly(tuple.canonicalBytes());
          assertThat(result.accountRedemptionProjection()).containsExactly(tuple.canonicalBytes());
          assertThat(result.ownerAttemptId()).isEqualTo(starting.claim().ownerAttemptId());
          assertThat(result.launchAssociation().launchBindingEvidence())
              .isEqualTo(starting.startingInstance().launchAssociation().launchBindingEvidence());
        } finally {
          channel.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
        }
      }
      ManagedChannel denied = historicalChannel(server.getPort(), serverIdentity, wrongIdentity);
      try {
        assertThatThrownBy(
                () ->
                    HistoricalOriginalStartSessionOwnerEvidenceReadServiceGrpc.newBlockingStub(
                            denied)
                        .withDeadlineAfter(10, TimeUnit.SECONDS)
                        .readHistoricalOriginalStartSessionOwnerEvidence(
                            HistoricalOriginalStartSessionOwnerEvidenceGrpcCodec.toRequest(
                                request)))
            .isInstanceOf(StatusRuntimeException.class)
            .satisfies(
                failure ->
                    assertThat(((StatusRuntimeException) failure).getStatus().getCode())
                        .isEqualTo(Status.Code.PERMISSION_DENIED));
      } finally {
        denied.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
      }
      assertThat(ownerRows(fixture)).isEqualTo(before);
    } finally {
      server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static boolean ownerLeaseExpired(Fixture fixture, OwnerBackedStarting starting) {
    var row =
        Objects.requireNonNull(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT lease_expires_at <= clock_timestamp() AS expired FROM game_session_start_session_operator_attempt WHERE owner_attempt_id = ?",
                    starting.claim().ownerAttemptId()),
            "Expected retained owner attempt");
    return Boolean.TRUE.equals(row.get("expired", Boolean.class));
  }

  private static String ownerRows(Fixture fixture) {
    StringBuilder rows = new StringBuilder();
    for (String table :
        List.of(
            "game_session_start_session_operator_attempt",
            "game_session_start_session_template_association_pin",
            "game_session_start_session_launch_descriptor_pin",
            "game_session_canonical_instance_launch",
            "game_instances")) {
      var row =
          Objects.requireNonNull(
              fixture
                  .dsl()
                  .fetchOne(
                      "SELECT coalesce(jsonb_agg(to_jsonb(owner_row) ORDER BY to_jsonb(owner_row)::text), '[]'::jsonb)::text AS rows FROM "
                          + table
                          + " owner_row"),
              "Expected aggregate owner row");
      rows.append(row.get("rows", String.class));
    }
    return rows.toString();
  }

  private static ManagedChannel historicalChannel(
      int port, TestIdentity server, TestIdentity client) throws Exception {
    return NettyChannelBuilder.forAddress("localhost", port)
        .sslContext(
            GrpcSslContexts.forClient()
                .trustManager(server.certificate())
                .keyManager(client.key(), client.certificate())
                .build())
        .build();
  }

  private record TestIdentity(PrivateKey key, X509Certificate certificate) {}

  private static TestIdentity identity(
      Path directory, String alias, String namespace, String service) throws Exception {
    Path store = directory.resolve(alias + ".p12");
    String password = "local-historical-proof";
    Process keytool =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                alias,
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-dname",
                "CN=" + alias,
                "-validity",
                "30",
                "-ext",
                "SAN=URI:spiffe://firemud/ns/"
                    + namespace
                    + "/sa/"
                    + service
                    + ",DNS:localhost,IP:127.0.0.1",
                "-ext",
                "EKU=serverAuth,clientAuth",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                password,
                "-keypass",
                password,
                "-noprompt")
            .redirectErrorStream(true)
            .start();
    if (!keytool.waitFor(30, TimeUnit.SECONDS)) {
      keytool.destroyForcibly();
      throw new IllegalStateException("Historical RPC test certificate generation timed out");
    }
    if (keytool.exitValue() != 0)
      throw new IllegalStateException("Historical RPC test certificate generation failed");
    KeyStore keys = KeyStore.getInstance("PKCS12");
    try (var input = java.nio.file.Files.newInputStream(store)) {
      keys.load(input, password.toCharArray());
    }
    return new TestIdentity(
        (PrivateKey) keys.getKey(alias, password.toCharArray()),
        (X509Certificate) keys.getCertificate(alias));
  }

  @Test
  void historicalReadPreservesLegacyProjectionAndCurrentReadRejectsIt() throws Exception {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "historical-original-association-legacy-projection");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(30));
    OwnerBackedStarting starting = fixture.startWithOwnerPins(tuple);
    byte[] legacyProjection = legacyProjection(tuple);
    disableAttemptEvidenceImmutability(fixture);
    disableSelectionPinImmutability(fixture);
    try {
      fixture
          .dsl()
          .execute(
              "UPDATE game_session_start_session_operator_attempt "
                  + "SET account_redemption_projection = ? "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              legacyProjection,
              starting.startingInstance().launchAssociation().targetNamespace(),
              starting.startingInstance().launchAssociation().controlPlaneRequestId());
      fixture
          .dsl()
          .execute(
              "UPDATE game_session_start_session_template_association_pin "
                  + "SET account_redemption_projection_digest = ? "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              HistoricalOriginalStartSessionOwnerEvidence.sha256(legacyProjection),
              starting.startingInstance().launchAssociation().targetNamespace(),
              starting.startingInstance().launchAssociation().controlPlaneRequestId());
    } finally {
      enableSelectionPinImmutability(fixture);
      enableAttemptEvidenceImmutability(fixture);
    }

    var historical = fixture.historicalRead(historicalRequest(starting)).orElseThrow();
    assertThat(historical.accountRedemptionProjection()).containsExactly(legacyProjection);
    assertThatThrownBy(
            () -> fixture.read(selector(starting.startingInstance().launchAssociation())))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Persisted original StartSession association evidence is malformed");
    assertThat(
            Objects.requireNonNull(
                    fixture
                        .dsl()
                        .fetchOne(
                            "SELECT account_redemption_projection FROM "
                                + "game_session_start_session_operator_attempt "
                                + "WHERE target_namespace = ? AND control_plane_request_id = ?",
                            starting.startingInstance().launchAssociation().targetNamespace(),
                            starting
                                .startingInstance()
                                .launchAssociation()
                                .controlPlaneRequestId()),
                    "persisted historical owner attempt row is required")
                .get("account_redemption_projection", byte[].class))
        .containsExactly(legacyProjection);
  }

  @Test
  void historicalReadFailsClosedForWrongAttemptFenceTupleAssociationAndMissingProjectionOrPin() {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "historical-original-association-mismatch");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(30));
    OwnerBackedStarting starting = fixture.startWithOwnerPins(tuple);
    var exact = historicalRequest(starting);
    var selector = exact.associationSelector();

    assertThat(
            fixture.historicalRead(
                new HistoricalOriginalStartSessionOwnerEvidence.Request(
                    selector, UUID.randomUUID(), exact.expectedOwnerFence())))
        .isEmpty();
    assertThat(
            fixture.historicalRead(
                new HistoricalOriginalStartSessionOwnerEvidence.Request(
                    selector, exact.expectedOwnerAttemptId(), exact.expectedOwnerFence() + 1L)))
        .isEmpty();
    var wrongAssociation =
        new CanonicalGameInstanceLaunchAssociationReadEvidence.Request(
            selector.readRequestId(),
            selector.targetNamespace(),
            selector.canonicalTenantId(),
            selector.worldSlug(),
            UUID.randomUUID(),
            selector.controlPlaneRequestId(),
            selector.launchDescriptorId(),
            selector.expectedDescriptorRequestDigest(),
            selector.expectedDescriptorResultDigest(),
            selector.expectedReleaseAttestationEvidenceDigest());
    assertThat(
            fixture.historicalRead(
                new HistoricalOriginalStartSessionOwnerEvidence.Request(
                    wrongAssociation, exact.expectedOwnerAttemptId(), exact.expectedOwnerFence())))
        .isEmpty();

    disableAttemptEvidenceImmutability(fixture);
    try {
      fixture
          .dsl()
          .execute(
              "UPDATE game_session_start_session_operator_attempt "
                  + "SET post_authorization_execution_tuple = decode('0102', 'hex') "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              starting.startingInstance().launchAssociation().targetNamespace(),
              starting.startingInstance().launchAssociation().controlPlaneRequestId());
    } finally {
      enableAttemptEvidenceImmutability(fixture);
    }
    assertThat(fixture.historicalRead(exact)).isEmpty();
  }

  @Test
  void historicalReadDeniesMissingAndCorruptedAttachedAccountProjection() {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "historical-original-association-projection");
    Fixture missing = fixture(tuple, Duration.ofSeconds(30));
    OwnerBackedStarting missingStarting = missing.startWithOwnerPins(tuple);
    var missingRequest = historicalRequest(missingStarting);
    disableAttemptEvidenceImmutability(missing);
    try {
      missing
          .dsl()
          .execute(
              "UPDATE game_session_start_session_operator_attempt "
                  + "SET account_redemption_projection = NULL "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              missingStarting.startingInstance().launchAssociation().targetNamespace(),
              missingStarting.startingInstance().launchAssociation().controlPlaneRequestId());
    } finally {
      enableAttemptEvidenceImmutability(missing);
    }
    assertThat(missing.historicalRead(missingRequest)).isEmpty();

    Fixture corrupt = fixture(tuple, Duration.ofSeconds(30));
    OwnerBackedStarting corruptStarting = corrupt.startWithOwnerPins(tuple);
    var corruptRequest = historicalRequest(corruptStarting);
    disableAttemptEvidenceImmutability(corrupt);
    try {
      corrupt
          .dsl()
          .execute(
              "UPDATE game_session_start_session_operator_attempt "
                  + "SET account_redemption_projection = decode('00', 'hex') "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              corruptStarting.startingInstance().launchAssociation().targetNamespace(),
              corruptStarting.startingInstance().launchAssociation().controlPlaneRequestId());
    } finally {
      enableAttemptEvidenceImmutability(corrupt);
    }
    assertThatThrownBy(() -> corrupt.historicalRead(corruptRequest))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("historical original StartSession owner evidence is malformed");
  }

  @Test
  void historicalReadDeniesAnAbsentImmutableSelectionPin() {
    StartSessionPostAuthorizationExecutionTuple tuple =
        GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.tuple(
            "historical-original-association-no-selection-pin");
    Fixture fixture = fixture(tuple, Duration.ofSeconds(30));
    assertThatThrownBy(() -> fixture.startWithOwnerAttemptWithoutPins(tuple))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Exact canonical pins are required before STARTING");
    assertThat(count(fixture, "game_instances")).isZero();
    assertThat(count(fixture, "game_session_canonical_instance_launch")).isZero();

    Fixture mismatched = fixture(tuple, Duration.ofSeconds(30));
    OwnerBackedStarting mismatchedStarting = mismatched.startWithOwnerPins(tuple);
    disableSelectionPinImmutability(mismatched);
    try {
      mismatched
          .dsl()
          .execute(
              "UPDATE game_session_start_session_template_association_pin "
                  + "SET association_request_digest = ? "
                  + "WHERE target_namespace = ? AND control_plane_request_id = ?",
              "sha256:" + "c".repeat(64),
              mismatchedStarting.startingInstance().launchAssociation().targetNamespace(),
              mismatchedStarting.startingInstance().launchAssociation().controlPlaneRequestId());
    } finally {
      enableSelectionPinImmutability(mismatched);
    }
    assertThat(mismatched.historicalRead(historicalRequest(mismatchedStarting))).isEmpty();
  }

  private static CanonicalGameInstanceLaunchAssociationReadEvidence.Request selector(
      net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation association) {
    var binding = association.launchBindingEvidence();
    var descriptor = binding.descriptor();
    return new CanonicalGameInstanceLaunchAssociationReadEvidence.Request(
        UUID.randomUUID(),
        association.targetNamespace(),
        association.canonicalTenantId(),
        association.worldSlug(),
        association.gameInstanceUuid(),
        association.controlPlaneRequestId(),
        association.launchDescriptorId(),
        descriptor.requestDigest(),
        descriptor.resultDigest(),
        binding.releaseAttestation().evidenceDigest());
  }

  private static HistoricalOriginalStartSessionOwnerEvidence.Request historicalRequest(
      OwnerBackedStarting starting) {
    return new HistoricalOriginalStartSessionOwnerEvidence.Request(
        selector(starting.startingInstance().launchAssociation()),
        starting.claim().ownerAttemptId(),
        starting.claim().ownerFence());
  }

  private static int count(Fixture fixture, String tableName) {
    return fixture.dsl().fetchCount(DSL.table(DSL.name(tableName)));
  }

  private static byte[] legacyProjection(StartSessionPostAuthorizationExecutionTuple tuple) {
    StartSessionAuthorityEvidenceBundle bundle =
        StartSessionAuthorityEvidenceBundle.decode(tuple.authorityEvidenceBundleBytes());
    Map<String, Object> value =
        Map.of(
            "projectionSchemaId",
            "accountStartSessionRedemptionProjection",
            "projectionSchemaVersion",
            "1",
            "authorizationReferenceFingerprint",
            tuple.authorizationReferenceFingerprint(),
            "authorityEvidenceBundle",
            bundle.jsonValue(),
            "issuanceOperationId",
            bundle.issuanceOperationId().toString(),
            "issuanceFence",
            Long.parseLong(tuple.issuanceFence()));
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (java.io.IOException malformed) {
      throw new IllegalStateException("could not encode legacy projection fixture", malformed);
    }
  }

  private static void disableAttemptEvidenceImmutability(Fixture fixture) {
    fixture
        .dsl()
        .execute(
            "ALTER TABLE game_session_start_session_operator_attempt "
                + "DISABLE TRIGGER game_session_start_session_operator_attempt_immutable");
  }

  private static void enableAttemptEvidenceImmutability(Fixture fixture) {
    fixture
        .dsl()
        .execute(
            "ALTER TABLE game_session_start_session_operator_attempt "
                + "ENABLE TRIGGER game_session_start_session_operator_attempt_immutable");
  }

  private static void disableSelectionPinImmutability(Fixture fixture) {
    fixture
        .dsl()
        .execute(
            "ALTER TABLE game_session_start_session_template_association_pin "
                + "DISABLE TRIGGER gs_start_session_template_association_pin_immutable");
  }

  private static void enableSelectionPinImmutability(Fixture fixture) {
    fixture
        .dsl()
        .execute(
            "ALTER TABLE game_session_start_session_template_association_pin "
                + "ENABLE TRIGGER gs_start_session_template_association_pin_immutable");
  }

  private static CompleteLaunchBindingEvidence completeBinding(
      AuthoredWorldLaunchDescriptorEvidence descriptor,
      UUID canonicalVersionId,
      RealmPolicyPublishedEvidence.PublishedSet publishedSet) {
    assertThat(publishedSet.target().canonicalVersionId()).isEqualTo(canonicalVersionId);
    return CanonicalHumanPublicationOwnerTestFixtures.completeBinding(descriptor, publishedSet);
  }

  private static AuthoredWorldLaunchDescriptorEvidence unpinnedDescriptor(
      StartSessionPostAuthorizationExecutionTuple tuple, AuthoredWorldSourceEvidence source) {
    var action = tuple.preAuthorizationTuple().action();
    var request =
        new AuthoredWorldLaunchDescriptorEvidence.Request(
            action.scope().targetNamespace(),
            tuple.controlPlaneRequestId(),
            action.scope().tenantId(),
            source.worldSlug(),
            source.operationId(),
            source.evidenceDigest(),
            action.target().gameTemplateId(),
            false,
            null,
            false,
            null,
            false,
            null,
            true,
            "{}");
    return AuthoredWorldLaunchDescriptorEvidence.create(
        request,
        "unowned-start-session-descriptor",
        19L,
        false,
        null,
        "{}",
        "generation-1",
        5L,
        91L,
        "immutable-release-ref",
        false,
        null);
  }

  private static Fixture fixture(
      StartSessionPostAuthorizationExecutionTuple tuple, Duration ownerClaimLease) {
    String namespace = tuple.preAuthorizationTuple().action().scope().targetNamespace();
    UUID tenantId = tuple.preAuthorizationTuple().action().scope().tenantId();
    var source = GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.source();
    if (!source.targetNamespace().equals(namespace)
        || !source.canonicalTenantId().equals(tenantId)) {
      throw new IllegalStateException("Shared StartSession source fixture differs from its tuple");
    }
    return prepareFixture(ownerClaimLease);
  }

  private static Fixture prepareFixture(Duration ownerClaimLease) {
    var source = GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.source();
    String namespace = source.targetNamespace();
    UUID tenantId = source.canonicalTenantId();
    String schema = "gs_original_assoc_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName("org.postgresql.Driver");
    dataSource.setUrl(postgres.getJdbcUrl());
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    dataSource.setSchema(schema);
    CanonicalGameplayIssuerTestFixtures.migrateSchema(dataSource, schema, MIGRATION_LOCATION, null);
    DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
    TransactionTemplate transactions = new TransactionTemplate(transactionManager);
    DSLContext dsl =
        DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    var attempts = new GameSessionStartSessionOperatorAttemptRepository(dsl, ownerClaimLease);
    var templateAssociations =
        new GameSessionStartSessionTemplateAssociationRepository(dsl, attempts);
    var descriptors =
        new GameSessionStartSessionLaunchDescriptorRepository(dsl, templateAssociations);
    var sourceRepository = new GameSessionAuthoredWorldSourceRepository(dsl);
    var tenantRepository = new GameSessionFreshTenantAssociationRepository(dsl);
    var catalogRepository = new GameSessionCanonicalRealmCatalogRepository(dsl);
    var startingRepository = new GameSessionCanonicalStartingInstanceRepository(dsl, namespace);
    var sourceReceipt =
        Objects.requireNonNull(
            transactions.execute(status -> sourceRepository.register(UUID.randomUUID(), source)),
            "registered fresh source receipt");
    FreshGameSessionTenantAssociation tenantAssociation =
        Objects.requireNonNull(
            transactions.execute(status ->
                tenantRepository.associateFresh(
                    UUID.randomUUID(),
                    namespace,
                    sourceReceipt,
                    CanonicalHumanPublicationOwnerTestFixtures.creationEvidence(source))),
            "fresh tenant association");
    var createCatalog =
        new CreateCanonicalRealmCatalogRequest(
            UUID.randomUUID(),
            namespace,
            tenantId,
            sourceReceipt.operationId(),
            source.worldSlug(),
            source.worldDisplayName(),
            true,
            true,
            "SHARED",
            "PRESEEDED_ONLY",
            null,
            null);
    var publishedSet =
        CanonicalHumanPublicationOwnerTestFixtures.publishedSet(
            createCatalog,
            source,
            CANONICAL_VERSION,
            19L,
            "original-association-publication",
            "immutable-release-ref",
            "generation-1",
            5L);
    var preparedCatalog =
        catalogRepository.prepareInitialPublicProduction(createCatalog, publishedSet);
    transactions.executeWithoutResult(
        status -> catalogRepository.createInitialPublicProduction(preparedCatalog));
    return new Fixture(
        namespace,
        tenantId,
        dsl,
        transactions,
        attempts,
        templateAssociations,
        descriptors,
        startingRepository,
        new CanonicalGameInstanceLaunchAssociationRepository(dsl, namespace),
        source,
        tenantAssociation,
        publishedSet,
        ownerClaimLease);
  }

  private record Fixture(
      String namespace,
      UUID tenantId,
      DSLContext dsl,
      TransactionTemplate transactions,
      GameSessionStartSessionOperatorAttemptRepository attempts,
      GameSessionStartSessionTemplateAssociationRepository templateAssociations,
      GameSessionStartSessionLaunchDescriptorRepository descriptors,
      GameSessionCanonicalStartingInstanceRepository starting,
      CanonicalGameInstanceLaunchAssociationRepository reads,
      AuthoredWorldSourceEvidence source,
      FreshGameSessionTenantAssociation tenantAssociation,
      RealmPolicyPublishedEvidence.PublishedSet publishedSet,
      Duration ownerClaimLease) {
    OwnerBackedStarting startWithOwnerPins(StartSessionPostAuthorizationExecutionTuple tuple) {
      var descriptor = unpinnedDescriptor(tuple, source);
      var binding =
          completeBinding(descriptor, publishedSet.target().canonicalVersionId(), publishedSet);
      AttemptClaim claim =
          CanonicalHumanPublicationOwnerTestFixtures.pinLaunch(
              dsl, transactions, tuple, source, publishedSet, binding, ownerClaimLease);
      StartingInstance startingInstance =
          Objects.requireNonNull(
              transactions.execute(status ->
                  starting.createStarting(
                      tenantAssociation,
                      binding,
                      tuple.preAuthorizationTuple().action().target().ownerAccountId(),
                      tuple.controlPlaneRequestId(),
                      tuple.mutationDigest(),
                      tuple)));
      return new OwnerBackedStarting(startingInstance, claim);
    }

    OwnerBackedStarting startWithOwnerAttemptWithoutPins(
        StartSessionPostAuthorizationExecutionTuple tuple) {
      ReservationResult reservation =
          Objects.requireNonNull(transactions.execute(status -> attempts.reserve(tuple)));
      AttemptClaim claim = reservation.claim().orElseThrow();
      transactions.executeWithoutResult(status ->
          attempts.attachAccountRedemptionProjection(
              claim,
              GameSessionStartSessionTemplateAssociationRepositoryIntegrationTest.projection(
                  tuple)));
      var descriptor = unpinnedDescriptor(tuple, source);
      var binding = completeBinding(descriptor, CANONICAL_VERSION, publishedSet);
      StartingInstance startingInstance =
          Objects.requireNonNull(
              transactions.execute(status ->
                  starting.createStarting(
                      tenantAssociation,
                      binding,
                      tuple.preAuthorizationTuple().action().target().ownerAccountId(),
                      tuple.controlPlaneRequestId(),
                      tuple.mutationDigest(),
                      tuple)));
      return new OwnerBackedStarting(startingInstance, claim);
    }

    StartingInstance startWithoutOwnerPins(StartSessionPostAuthorizationExecutionTuple tuple) {
      var descriptor = unpinnedDescriptor(tuple, source);
      var binding = completeBinding(descriptor, CANONICAL_VERSION, publishedSet);
      return Objects.requireNonNull(
          transactions.execute(status ->
              starting.createStarting(
                  tenantAssociation,
                  binding,
                  tuple.preAuthorizationTuple().action().target().ownerAccountId(),
                  tuple.controlPlaneRequestId(),
                  tuple.mutationDigest(),
                  tuple)));
    }

    java.util.Optional<OriginalStartSessionAssociation> read(
        CanonicalGameInstanceLaunchAssociationReadEvidence.Request selector) {
      return reads.readOriginalStartSessionAssociation(selector);
    }

    java.util.Optional<HistoricalOriginalStartSessionOwnerEvidence.Result> historicalRead(
        HistoricalOriginalStartSessionOwnerEvidence.Request request) {
      return reads.readHistoricalOriginalStartSessionOwnerEvidence(request);
    }
  }

  private record OwnerBackedStarting(StartingInstance startingInstance, AttemptClaim claim) {}
}
