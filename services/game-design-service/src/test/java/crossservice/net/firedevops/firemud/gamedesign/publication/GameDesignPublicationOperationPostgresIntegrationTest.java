package integration.net.firedevops.firemud.gamedesign.publication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

import io.grpc.Context;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.config.PostgresProperties;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalClient;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalEvidence;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalReadEvidence;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalReadGrpcCodec;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamedesign.draft.IsolatedPublicationOwnerSetup;
import net.firedevops.firemud.gamedesign.entity.Game;
import net.firedevops.firemud.gamedesign.entity.GameAsset;
import net.firedevops.firemud.gamedesign.entity.PublishedReleaseBundle;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.model.PublishAttemptStatus;
import net.firedevops.firemud.gamedesign.model.VersionAssetArtifactState;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperation;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationRepository;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationOperationService;
import net.firedevops.firemud.gamedesign.publication.GameDesignPublicationTerminalReadGrpcService;
import net.firedevops.firemud.gamedesign.publication.GameDesignWorldPublicationTerminalProducer;
import net.firedevops.firemud.gamedesign.publication.IsolatedPublicationOperationFixtures;
import net.firedevops.firemud.gamedesign.repository.GameAssetRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.PublishAttemptRepository;
import net.firedevops.firemud.gamedesign.repository.PublishedReleaseBundleRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetArtifactRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPublicationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.ExportedAssetManifest;
import net.firedevops.firemud.gamedesign.service.FrozenAssetExportCandidate;
import net.firedevops.firemud.gamedesign.service.PublishedArtifactDigest;
import net.firedevops.firemud.gamedesign.service.impl.PublishedWorldSelectorFixtures;
import net.firedevops.firemud.gamedesign.service.impl.VersionAssetArtifactServiceImpl;
import net.firedevops.firemud.gamedesign.service.impl.VersionAssetExportCandidateServiceImpl;
import net.firedevops.firemud.gamedesign.v1.ReadGameDesignPublicationTerminalResponse;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate.ConnectionSettings;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate.Database;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.test.TlsTestSupport;
import net.firedevops.firemud.worldmanagement.tenant.WorldPublicationTerminal;
import net.firedevops.firemud.worldmanagement.tenant.WorldPublicationTerminalCompletionGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.WorldPublicationTerminalRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldPublicationTerminalService;
import net.firedevops.firemud.worldmanagement.v1.CompleteVersionPublicationRequest;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/** Actual GD owner DB guard proof; every upstream creator/source/freeze input is ISOLATED. */
@Testcontainers(disabledWithoutDocker = true)
class GameDesignPublicationOperationPostgresIntegrationTest {
  private static final String CURRENT_SCHEMA = "gd_pub_op_current";
  private static final ForkPostgresDatabaseTemplate CURRENT_DATABASES =
      new ForkPostgresDatabaseTemplate(
          connection -> migrate(dataSource(connection, CURRENT_SCHEMA), CURRENT_SCHEMA));

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private static final AtomicLong TEST_CERTIFICATE_SERIAL = new AtomicLong(1);

  private final List<Database> currentDatabases = new ArrayList<>();

  @AfterEach
  void closeCurrentDatabases() {
    try {
      assertAll(currentDatabases.reversed().stream().<Executable>map(database -> database::close));
    } finally {
      currentDatabases.clear();
    }
  }

  /**
   * Genuine GD SQL result and physical workload identity; upstream creator/export/freeze remain
   * ISOLATED.
   */
  @Test
  void
      physicalMtlsTerminalReadRecoversActualPublishedAndNoPublicationOwnerSealsAndRejectsWrongPeers(
          @TempDir Path directory) throws Exception {
    var pki = publicationReadPki();
    int ownerIndex = 0;
    for (boolean published : java.util.List.of(true, false)) {
      var fixture = fixture();
      if (published) publish(fixture);
      else noPublication(fixture);
      var original = fixture.service().readExact(fixture.operation()).orElseThrow();
      byte[] retained = original.terminalEvidenceBytes();
      var request =
          GameDesignPublicationTerminalReadEvidence.ReadRequest.create(
              "test", fixture.operation().canonicalBytes());
      var headers = new AtomicInteger();
      var loseResponse = new AtomicBoolean(true);
      var server = publicationReadServer(fixture, pki.server(), pki.ca(), headers, loseResponse);
      try {
        try (var client =
            publicationReadClient(
                server,
                pki.account(),
                pki.ca(),
                directory.resolve("owner-" + ownerIndex + "-account"))) {
          client.init();
          // The real handler and owner read finish; the first outbound result is deliberately lost.
          assertThatThrownBy(() -> client.read(request))
              .isInstanceOf(StatusRuntimeException.class)
              .satisfies(e ->
                  assertThat(Status.fromThrowable(e).getCode()).isEqualTo(Status.Code.UNAVAILABLE));
          var recovered = client.read(request).terminalEvidence().orElseThrow();
          assertThat(recovered.canonicalBytes()).isEqualTo(retained);
          assertThat(recovered.operationBytes()).isEqualTo(fixture.operation().canonicalBytes());
          assertThat(recovered.outcome().name())
              .isEqualTo(published ? "PUBLISHED" : "NO_PUBLICATION");
          if (published) {
            assertThat(recovered.publicationVersionStateEpoch())
                .isEqualTo(fixture.operation().world().request().versionStateEpoch() + 1);
            assertThat(recovered.publishedReleaseBundleDigest())
                .isEqualTo(recovered.releaseContent().contentDigest());
          } else
            assertThatThrownBy(recovered::publicationVersionStateEpoch)
                .isInstanceOf(IllegalStateException.class);
          assertThat(client.read(request).terminalEvidence().orElseThrow().canonicalBytes())
              .isEqualTo(retained);
        }
        for (var identity :
            java.util.List.of(pki.wrongCallerService(), pki.wrongCallerNamespace())) {
          try (var client =
              publicationReadClient(
                  server,
                  identity,
                  pki.ca(),
                  directory.resolve("owner-" + ownerIndex + "-" + identity.label()))) {
            client.init();
            assertThatThrownBy(() -> client.read(request))
                .isInstanceOf(StatusRuntimeException.class)
                .satisfies(e -> {
                  assertThat(Status.fromThrowable(e).getCode())
                      .isEqualTo(Status.Code.PERMISSION_DENIED);
                  assertThat(TlsTestSupport.isTlsHandshakeRejection(e)).isFalse();
                });
          }
        }
        assertThat(headers).hasValue(5);
      } finally {
        server.shutdownNow();
        assertThat(server.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
      }
      for (var wrongServer :
          java.util.List.of(pki.wrongServerService(), pki.wrongServerNamespace())) {
        var deniedHeaders = new AtomicInteger();
        var deniedServer =
            publicationReadServer(
                fixture, wrongServer, pki.ca(), deniedHeaders, new AtomicBoolean(false));
        try (var client =
            publicationReadClient(
                deniedServer,
                pki.account(),
                pki.ca(),
                directory.resolve("owner-" + ownerIndex + "-" + wrongServer.label()))) {
          client.init();
          assertThatThrownBy(() -> client.read(request))
              .isInstanceOf(StatusRuntimeException.class)
              .satisfies(e -> {
                assertThat(Status.fromThrowable(e).getCode())
                    .isEqualTo(Status.Code.UNAUTHENTICATED);
                assertThat(TlsTestSupport.isTlsHandshakeRejection(e)).isFalse();
              });
          assertThat(deniedHeaders).hasValue(0);
        } finally {
          deniedServer.shutdownNow();
          assertThat(deniedServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
      }
      assertThat(
              fixture
                  .service()
                  .readExact(fixture.operation())
                  .orElseThrow()
                  .terminalEvidenceBytes())
          .isEqualTo(retained);
      assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().receiptBytes())
          .isEqualTo(original.receiptBytes());
      ownerIndex++;
    }
  }

  /** Actual GDS seals and owner read; real World transport/verifier ends at CONTROLLED storage. */
  @Test
  void actualProducerComposesRequiredMtlsWorldVerifierWithControlledStoreAndReplaysExactly(
      @TempDir Path directory) throws Exception {
    var pki = publicationReadPki();
    int ownerIndex = 0;
    for (var outcome :
        List.of(
            GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED,
            GameDesignPublicationTerminalEvidence.Outcome.NO_PUBLICATION)) {
      var fixture = fixture();
      if (outcome == GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED) publish(fixture);
      else noPublication(fixture);

      var ownerRead = fixture.service().readExact(fixture.operation()).orElseThrow();
      assertThat(ownerRead.outcome()).isEqualTo(outcome.name());
      byte[] originalOperationBytes = fixture.operation().canonicalBytes();
      byte[] originalTerminalBytes = ownerRead.terminalEvidenceBytes();
      var originalTerminal =
          GameDesignPublicationTerminalEvidence.fromStored(originalTerminalBytes);
      assertThat(originalTerminal.outcome()).isEqualTo(outcome);
      assertThat(originalTerminal.operationBytes()).isEqualTo(originalOperationBytes);
      var originalWorld = originalTerminal.worldEvidence().request();
      var ownerBefore = terminalOwnerSnapshot(fixture);
      var readHeaders = new AtomicInteger();
      var readResponses = new AtomicInteger();
      var readServer =
          publicationReadServer(
              fixture,
              pki.server(),
              pki.ca(),
              readHeaders,
              new AtomicBoolean(false),
              readResponses);
      var completionStore = controlledWorldRepository(readResponses);
      Server completionServer = null;
      try (var worldReadClient =
          publicationReadClient(
              readServer,
              pki.worldManagement(),
              pki.ca(),
              directory.resolve("producer-world-reader-" + ownerIndex))) {
        worldReadClient.init();
        var worldOwner =
            WorldPublicationTerminalService.authenticated(
                completionStore.repository(), worldReadClient, "test");
        var completionProbe = new CompletionProbe();
        completionServer =
            worldCompletionServer(worldOwner, pki.worldManagement(), pki.ca(), completionProbe);
        var endpoints = publicationEndpoints(null, completionServer.getPort());
        try (var producer =
            GameDesignWorldPublicationTerminalProducer.usingFileBackedMtls(
                fixture.service(),
                endpoints,
                publicationClientTls(
                    pki.server(), pki.ca(), directory.resolve("producer-gds-" + ownerIndex)),
                new GrpcChannelFactory(),
                "test")) {
          assertThatThrownBy(() ->
                  fixture
                      .write()
                      .executeWithoutResult(status -> {
                        producer.reconcile(
                            fixture.operation().tenantKey(),
                            fixture.operation().workflowId(),
                            fixture.operation().versionId(),
                            fixture.operation().selectionDigest(),
                            outcome);
                      }))
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("Independent World publication handoff required");
          assertThat(completionProbe.calls).isEmpty();
          assertThat(terminalOwnerSnapshot(fixture)).isEqualTo(ownerBefore);

          assertThatThrownBy(() ->
                  producer.reconcile(
                      fixture.operation().tenantKey(),
                      fixture.operation().workflowId(),
                      fixture.operation().versionId(),
                      fixture.operation().selectionDigest(),
                      outcome))
              .isInstanceOf(StatusRuntimeException.class)
              .satisfies(failure ->
                  assertThat(Status.fromThrowable(failure).getCode())
                      .isEqualTo(Status.Code.UNAVAILABLE));

          assertThat(completionProbe.calls).hasSize(1);
          assertThat(completionStore.calls()).hasSize(1);
          assertThat(completionStore.effects()).hasValue(1);
          assertThat(readHeaders).hasValue(1);
          assertThat(readResponses).hasValue(1);
          assertThat(completionProbe.responses).hasValue(0);
          assertThat(terminalOwnerSnapshot(fixture)).isEqualTo(ownerBefore);

          var replayed =
              producer.reconcile(
                  fixture.operation().tenantKey(),
                  fixture.operation().workflowId(),
                  fixture.operation().versionId(),
                  fixture.operation().selectionDigest(),
                  outcome);

          assertThat(replayed.canonicalBytes()).isEqualTo(originalTerminalBytes);
          assertThat(replayed.operationBytes()).isEqualTo(originalOperationBytes);
          assertThat(replayed.outcome()).isEqualTo(outcome);
          assertThat(completionProbe.calls).hasSize(2);
          assertThat(completionProbe.calls.get(0).requestId())
              .isNotEqualTo(completionProbe.calls.get(1).requestId());
          assertThat(completionProbe.calls)
              .allSatisfy(call -> {
                assertThat(call.targetNamespace()).isEqualTo("test");
                assertThat(call.operationBytes()).isEqualTo(originalOperationBytes);
                assertThat(call.terminalBytes()).isEqualTo(originalTerminalBytes);
                assertThat(call.ownerTransactionActive()).isFalse();
                assertThat(call.ownerSynchronizationActive()).isFalse();
              });
          assertThat(completionStore.calls())
              .allSatisfy(call -> {
                assertThat(call.operationBytes()).isEqualTo(originalOperationBytes);
                assertThat(call.terminalBytes()).isEqualTo(originalTerminalBytes);
                assertThat(call.publicationFence()).isEqualTo(originalWorld.publicationFence());
                assertThat(call.publicationRequestId())
                    .isEqualTo(originalWorld.publicationRequestId());
                assertThat(call.workflowId()).isEqualTo(fixture.operation().workflowId());
                assertThat(call.ownerTransactionActive()).isFalse();
                assertThat(call.ownerSynchronizationActive()).isFalse();
                assertThat(call.completedGdsReads()).isGreaterThan(0);
              });
          assertThat(readHeaders).hasValue(2);
          assertThat(readResponses).hasValue(2);
          assertThat(completionProbe.responses).hasValue(1);
          assertThat(completionStore.effects()).hasValue(1);
          assertThat(completionStore.retainedTerminalBytes()).hasSize(1);
          assertThat(completionStore.retainedTerminalBytes().getFirst())
              .isEqualTo(originalTerminalBytes);
          assertThat(terminalOwnerSnapshot(fixture)).isEqualTo(ownerBefore);
          var finalOwnerRead = fixture.service().readExact(fixture.operation()).orElseThrow();
          assertThat(finalOwnerRead.receiptBytes()).isEqualTo(ownerRead.receiptBytes());
          assertThat(finalOwnerRead.terminalEvidenceBytes()).isEqualTo(originalTerminalBytes);

          var oppositeOutcome =
              outcome == GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED
                  ? GameDesignPublicationTerminalEvidence.Outcome.NO_PUBLICATION
                  : GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED;
          assertThatThrownBy(() ->
                  producer.reconcile(
                      fixture.operation().tenantKey(),
                      fixture.operation().workflowId(),
                      fixture.operation().versionId(),
                      fixture.operation().selectionDigest(),
                      oppositeOutcome))
              .isInstanceOf(IllegalStateException.class)
              .hasMessage("PUBLICATION_TERMINAL_UNRESOLVED");
          assertThat(completionProbe.calls).hasSize(2);
          assertThat(completionStore.effects()).hasValue(1);
          assertThat(terminalOwnerSnapshot(fixture)).isEqualTo(ownerBefore);
        }
      } finally {
        if (completionServer != null) {
          completionServer.shutdownNow();
          assertThat(completionServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
        }
        readServer.shutdownNow();
        assertThat(readServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
      }
      ownerIndex++;
    }
  }

  @Test
  void producerDoesNotCallWorldForAnAbsentOrPendingPublication(@TempDir Path directory)
      throws Exception {
    var pki = publicationReadPki();
    var deniedOwner =
        new WorldPublicationTerminalService(
            org.mockito.Mockito.mock(WorldPublicationTerminalRepository.class));
    var probe = new CompletionProbe();
    var completionServer =
        worldCompletionServer(deniedOwner, pki.worldManagement(), pki.ca(), probe);
    try {
      var pendingFixture = fixture();
      var pendingBefore = terminalOwnerSnapshot(pendingFixture);
      try (var producer =
          GameDesignWorldPublicationTerminalProducer.usingFileBackedMtls(
              pendingFixture.service(),
              publicationEndpoints(null, completionServer.getPort()),
              publicationClientTls(pki.server(), pki.ca(), directory.resolve("pending-producer")),
              new GrpcChannelFactory(),
              "test")) {
        assertThatThrownBy(() ->
                producer.reconcile(
                    pendingFixture.operation().tenantKey(),
                    pendingFixture.operation().workflowId() + "-absent",
                    pendingFixture.operation().versionId(),
                    pendingFixture.operation().selectionDigest(),
                    GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("PUBLICATION_TERMINAL_PENDING");
        assertThatThrownBy(() ->
                producer.reconcile(
                    pendingFixture.operation().tenantKey(),
                    pendingFixture.operation().workflowId(),
                    pendingFixture.operation().versionId(),
                    pendingFixture.operation().selectionDigest(),
                    GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("PUBLICATION_TERMINAL_UNRESOLVED");
        assertThat(terminalOwnerSnapshot(pendingFixture)).isEqualTo(pendingBefore);
      }
      assertThat(probe.calls).isEmpty();
    } finally {
      completionServer.shutdownNow();
      assertThat(completionServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void wrongPublicationWorkloadOrCallerContextIsDeniedBeforeEitherOwnerEffect(
      @TempDir Path directory) throws Exception {
    var pki = publicationReadPki();
    var fixture = fixture();
    publish(fixture);
    var ownerBefore = terminalOwnerSnapshot(fixture);
    var readHeaders = new AtomicInteger();
    var readResponses = new AtomicInteger();
    var readServer =
        publicationReadServer(
            fixture, pki.server(), pki.ca(), readHeaders, new AtomicBoolean(false), readResponses);
    var controlled = controlledWorldRepository(readResponses);
    Server completionServer = null;
    try (var worldReadClient =
        publicationReadClient(
            readServer,
            pki.worldManagement(),
            pki.ca(),
            directory.resolve("authorized-world-reader"))) {
      worldReadClient.init();
      var worldOwner =
          WorldPublicationTerminalService.authenticated(
              controlled.repository(), worldReadClient, "test");
      var probe = new CompletionProbe();
      completionServer = worldCompletionServer(worldOwner, pki.worldManagement(), pki.ca(), probe);
      for (var invalidIdentity : List.of(pki.wrongCallerService(), pki.wrongServerNamespace())) {
        try (var producer =
            GameDesignWorldPublicationTerminalProducer.usingFileBackedMtls(
                fixture.service(),
                publicationEndpoints(null, completionServer.getPort()),
                publicationClientTls(
                    invalidIdentity,
                    pki.ca(),
                    directory.resolve("wrong-gds-" + invalidIdentity.label())),
                new GrpcChannelFactory(),
                "test")) {
          assertThatThrownBy(() ->
                  producer.reconcile(
                      fixture.operation().tenantKey(),
                      fixture.operation().workflowId(),
                      fixture.operation().versionId(),
                      fixture.operation().selectionDigest(),
                      GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED))
              .isInstanceOf(StatusRuntimeException.class)
              .satisfies(failure ->
                  assertThat(Status.fromThrowable(failure).getCode())
                      .isEqualTo(Status.Code.PERMISSION_DENIED));
        }
      }
      probe.injectCallerContext.set(true);
      try (var producer =
          GameDesignWorldPublicationTerminalProducer.usingFileBackedMtls(
              fixture.service(),
              publicationEndpoints(null, completionServer.getPort()),
              publicationClientTls(
                  pki.server(), pki.ca(), directory.resolve("caller-context-producer")),
              new GrpcChannelFactory(),
              "test")) {
        assertThatThrownBy(() ->
                producer.reconcile(
                    fixture.operation().tenantKey(),
                    fixture.operation().workflowId(),
                    fixture.operation().versionId(),
                    fixture.operation().selectionDigest(),
                    GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED))
            .isInstanceOf(StatusRuntimeException.class)
            .satisfies(failure ->
                assertThat(Status.fromThrowable(failure).getCode())
                    .isEqualTo(Status.Code.PERMISSION_DENIED));
      }
      probe.injectCallerContext.set(false);
      assertThat(probe.calls).hasSize(3);
      assertThat(readHeaders).hasValue(0);
      assertThat(readResponses).hasValue(0);
      assertThat(controlled.calls()).isEmpty();
      assertThat(controlled.effects()).hasValue(0);
      assertThat(terminalOwnerSnapshot(fixture)).isEqualTo(ownerBefore);
    } finally {
      if (completionServer != null) {
        completionServer.shutdownNow();
        assertThat(completionServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
      }
      readServer.shutdownNow();
      assertThat(readServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
    }

    var wrongWorldReadHeaders = new AtomicInteger();
    var wrongWorldReadResponses = new AtomicInteger();
    var wrongWorldReadServer =
        publicationReadServer(
            fixture,
            pki.server(),
            pki.ca(),
            wrongWorldReadHeaders,
            new AtomicBoolean(false),
            wrongWorldReadResponses);
    try (var wrongWorldReadClient =
        publicationReadClient(
            wrongWorldReadServer,
            pki.wrongWorldNamespace(),
            pki.ca(),
            directory.resolve("wrong-world-namespace-reader"))) {
      wrongWorldReadClient.init();
      var wrongWorldControlled = controlledWorldRepository(wrongWorldReadResponses);
      var wrongWorldOwner =
          WorldPublicationTerminalService.authenticated(
              wrongWorldControlled.repository(), wrongWorldReadClient, "test");
      var wrongWorldProbe = new CompletionProbe();
      var wrongWorldCompletionServer =
          worldCompletionServer(wrongWorldOwner, pki.worldManagement(), pki.ca(), wrongWorldProbe);
      try (var producer =
          GameDesignWorldPublicationTerminalProducer.usingFileBackedMtls(
              fixture.service(),
              publicationEndpoints(null, wrongWorldCompletionServer.getPort()),
              publicationClientTls(
                  pki.server(), pki.ca(), directory.resolve("wrong-world-verifier-producer")),
              new GrpcChannelFactory(),
              "test")) {
        assertThatThrownBy(() ->
                producer.reconcile(
                    fixture.operation().tenantKey(),
                    fixture.operation().workflowId(),
                    fixture.operation().versionId(),
                    fixture.operation().selectionDigest(),
                    GameDesignPublicationTerminalEvidence.Outcome.PUBLISHED))
            .isInstanceOf(StatusRuntimeException.class)
            .satisfies(failure ->
                assertThat(Status.fromThrowable(failure).getCode())
                    .isEqualTo(Status.Code.PERMISSION_DENIED));
        assertThat(wrongWorldProbe.calls).hasSize(1);
        assertThat(wrongWorldReadHeaders).hasValue(1);
        assertThat(wrongWorldReadResponses).hasValue(0);
        assertThat(wrongWorldControlled.calls()).isEmpty();
        assertThat(wrongWorldControlled.effects()).hasValue(0);
        assertThat(terminalOwnerSnapshot(fixture)).isEqualTo(ownerBefore);
      } finally {
        wrongWorldCompletionServer.shutdownNow();
        assertThat(wrongWorldCompletionServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
      }
    } finally {
      wrongWorldReadServer.shutdownNow();
      assertThat(wrongWorldReadServer.awaitTermination(2, TimeUnit.SECONDS)).isTrue();
    }
  }

  private Server publicationReadServer(
      Fixture fixture,
      TestCertificate identity,
      X509Certificate ca,
      AtomicInteger headers,
      AtomicBoolean loseResponse)
      throws Exception {
    return publicationReadServer(fixture, identity, ca, headers, loseResponse, null);
  }

  private Server publicationReadServer(
      Fixture fixture,
      TestCertificate identity,
      X509Certificate ca,
      AtomicInteger headers,
      AtomicBoolean loseResponse,
      AtomicInteger successfulResponses)
      throws Exception {
    ServerInterceptor responseLoss =
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call,
              Metadata metadata,
              ServerCallHandler<ReqT, RespT> next) {
            headers.incrementAndGet();
            return next.startCall(
                new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                  private boolean dropped;

                  @Override
                  public void sendMessage(RespT message) {
                    if (loseResponse.compareAndSet(true, false)) dropped = true;
                    else {
                      super.sendMessage(message);
                      if (successfulResponses != null) successfulResponses.incrementAndGet();
                    }
                  }

                  @Override
                  public void close(Status status, Metadata trailers) {
                    super.close(
                        dropped
                            ? Status.UNAVAILABLE.withDescription(
                                "ISOLATED lost terminal read response")
                            : status,
                        trailers);
                  }
                },
                metadata);
          }
        };
    return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
        .sslContext(
            GrpcSslContexts.configure(
                    SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                .trustManager(ca)
                .clientAuth(ClientAuth.REQUIRE)
                .build())
        .addService(
            ServerInterceptors.intercept(
                new GameDesignPublicationTerminalReadGrpcService(fixture.service(), "test"),
                responseLoss,
                new GrpcPeerIdentityInterceptor()))
        .build()
        .start();
  }

  private GameDesignPublicationTerminalClient publicationReadClient(
      Server server, TestCertificate identity, X509Certificate ca, Path directory)
      throws Exception {
    var tls = publicationClientTls(identity, ca, directory);
    var endpoints = publicationEndpoints(server.getPort(), null);
    return new GameDesignPublicationTerminalClient(
        endpoints, tls, new GrpcChannelFactory(), "test");
  }

  private CommonGrpcClientProperties publicationClientTls(
      TestCertificate identity, X509Certificate ca, Path directory) throws Exception {
    Files.createDirectories(directory);
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain(
        publicationReadPem(
                directory.resolve("client.crt"), "CERTIFICATE", identity.certificate().getEncoded())
            .toString());
    tls.setPrivateKey(
        publicationReadPem(
                directory.resolve("client.key"), "PRIVATE KEY", identity.privateKey().getEncoded())
            .toString());
    tls.setCaCert(
        publicationReadPem(directory.resolve("ca.crt"), "CERTIFICATE", ca.getEncoded()).toString());
    return tls;
  }

  private ServiceEndpointsProperties publicationEndpoints(
      Integer gameDesignPort, Integer worldPort) {
    var endpoints = new ServiceEndpointsProperties();
    if (gameDesignPort != null) endpoints.setGameDesignService("localhost:" + gameDesignPort);
    if (worldPort != null) endpoints.setWorldManagementService("localhost:" + worldPort);
    return endpoints;
  }

  private Server worldCompletionServer(
      WorldPublicationTerminalService owner,
      TestCertificate identity,
      X509Certificate ca,
      CompletionProbe probe)
      throws Exception {
    ServerInterceptor captureRequests =
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call,
              Metadata metadata,
              ServerCallHandler<ReqT, RespT> next) {
            var listener = next.startCall(call, metadata);
            return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(listener) {
              @Override
              public void onMessage(ReqT message) {
                if (message instanceof CompleteVersionPublicationRequest request) {
                  probe.calls.add(
                      new CompletionTransportCall(
                          request.getRequestId(),
                          request.getTargetNamespace(),
                          request.getOriginalOperation().toByteArray(),
                          request.getGameDesignTerminalEvidence().toByteArray(),
                          org.springframework.transaction.support.TransactionSynchronizationManager
                              .isActualTransactionActive(),
                          org.springframework.transaction.support.TransactionSynchronizationManager
                              .isSynchronizationActive()));
                }
                super.onMessage(message);
              }

              @Override
              public void onHalfClose() {
                boolean callerContext = probe.injectCallerContext.get();
                if (callerContext) {
                  SessionContext.setContext("authenticated-user", List.of(), Map.of());
                }
                try {
                  super.onHalfClose();
                } finally {
                  if (callerContext) SessionContext.clear();
                }
              }
            };
          }
        };
    ServerInterceptor loseFirstResponse =
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call,
              Metadata metadata,
              ServerCallHandler<ReqT, RespT> next) {
            return next.startCall(
                new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
                  private boolean dropped;

                  @Override
                  public void sendMessage(RespT message) {
                    if (probe.loseFirstResponse.compareAndSet(true, false)) dropped = true;
                    else {
                      super.sendMessage(message);
                      probe.responses.incrementAndGet();
                    }
                  }

                  @Override
                  public void close(Status status, Metadata trailers) {
                    super.close(
                        dropped
                            ? Status.UNAVAILABLE.withDescription(
                                "ISOLATED lost completion response after controlled owner effect")
                            : status,
                        trailers);
                  }
                },
                metadata);
          }
        };
    return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
        .sslContext(
            GrpcSslContexts.configure(
                    SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                .trustManager(ca)
                .clientAuth(ClientAuth.REQUIRE)
                .build())
        .addService(
            ServerInterceptors.intercept(
                new WorldPublicationTerminalCompletionGrpcService(owner, "test"),
                captureRequests,
                loseFirstResponse,
                new GrpcPeerIdentityInterceptor()))
        .build()
        .start();
  }

  /**
   * CONTROLLED World storage boundary: the real adapter, service, verifier, and mTLS GDS read run;
   * this local store retains exact request bytes and holds authority across its modeled effect. It
   * proves no physical World SQL commit.
   */
  private ControlledWorldRepository controlledWorldRepository(AtomicInteger completedGdsReads) {
    var repository = org.mockito.Mockito.mock(WorldPublicationTerminalRepository.class);
    var retained = new HashMap<UUID, ControlledTerminalRow>();
    var calls = new CopyOnWriteArrayList<ControlledCompletionCall>();
    var effects = new AtomicInteger();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              var request = invocation.getArgument(0, WorldPublicationTerminal.Request.class);
              var authority =
                  invocation.getArgument(
                      1, WorldPublicationTerminalService.HeldTerminalAuthority.class);
              var world = request.worldEvidence().request();
              byte[] operationBytes = request.operationBytes();
              byte[] terminalBytes = request.terminalBytes();
              assertThat(completedGdsReads.get())
                  .as(
                      "real required-mTLS Game Design read completed before controlled World effect")
                  .isGreaterThan(calls.size());
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              assertThat(TransactionSynchronizationManager.isSynchronizationActive()).isFalse();
              authority.requireHeld();
              var prior = retained.get(world.publicationFence());
              if (prior == null) {
                retained.put(
                    world.publicationFence(),
                    new ControlledTerminalRow(operationBytes, terminalBytes));
                effects.incrementAndGet();
              } else {
                assertThat(prior.operationBytes()).isEqualTo(operationBytes);
                assertThat(prior.terminalBytes()).isEqualTo(terminalBytes);
              }
              calls.add(
                  new ControlledCompletionCall(
                      operationBytes,
                      terminalBytes,
                      world.publicationFence(),
                      world.publicationRequestId(),
                      world.publishWorkflowId(),
                      completedGdsReads.get(),
                      TransactionSynchronizationManager.isActualTransactionActive(),
                      TransactionSynchronizationManager.isSynchronizationActive()));
              authority.requireHeld();
              return request.evidence();
            })
        .when(repository)
        .complete(
            org.mockito.ArgumentMatchers.any(WorldPublicationTerminal.Request.class),
            org.mockito.ArgumentMatchers.any(
                WorldPublicationTerminalService.HeldTerminalAuthority.class));
    return new ControlledWorldRepository(repository, retained, calls, effects);
  }

  private TerminalOwnerSnapshot terminalOwnerSnapshot(Fixture fixture) {
    var operation = fixture.operation();
    return new TerminalOwnerSnapshot(
        tableSnapshot(
            fixture,
            "game_design_publication_operation",
            "publish_workflow_id = ?",
            operation.workflowId()),
        tableSnapshot(
            fixture,
            "published_release_bundle",
            "tenant_id = ? AND version_id = ?",
            operation.tenantKey(),
            operation.versionId()),
        tableSnapshot(
            fixture,
            "version",
            "tenant_id = ? AND id = ?",
            operation.tenantKey(),
            operation.versionId()),
        tableSnapshot(
            fixture,
            "version_asset_artifact",
            "tenant_id = ? AND version_id = ?",
            operation.tenantKey(),
            operation.versionId()));
  }

  private TableSnapshot tableSnapshot(
      Fixture fixture, String table, String predicate, Object... bindings) {
    var row =
        fixture
            .dsl()
            .fetchOne(
                "SELECT to_jsonb(t)::TEXT AS row_json, t.xmin::TEXT AS owner_xmin FROM "
                    + table
                    + " t WHERE "
                    + predicate,
                bindings);
    return row == null
        ? null
        : new TableSnapshot(row.get("row_json", String.class), row.get("owner_xmin", String.class));
  }

  private static Path publicationReadPem(Path path, String type, byte[] bytes) throws Exception {
    Files.writeString(
        path,
        "-----BEGIN "
            + type
            + "-----\n"
            + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(bytes)
            + "\n-----END "
            + type
            + "-----\n");
    return path;
  }

  private static TestPki publicationReadPki() throws Exception {
    if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null)
      Security.addProvider(new BouncyCastleProvider());
    var keys = publicationReadKeyPair();
    var name = new X500Name("CN=Game Design PostgreSQL Terminal Test CA, O=FireMUD Test");
    var ca =
        publicationReadCertificate(name, keys.getPublic(), name, keys.getPrivate(), true, null);
    return new TestPki(
        ca,
        publicationReadLeaf(
            name, keys.getPrivate(), "server", "spiffe://firemud/ns/test/sa/game-design-service"),
        publicationReadLeaf(
            name, keys.getPrivate(), "account", "spiffe://firemud/ns/test/sa/account-service"),
        publicationReadLeaf(
            name,
            keys.getPrivate(),
            "wrong-caller-service",
            "spiffe://firemud/ns/test/sa/game-session-service"),
        publicationReadLeaf(
            name,
            keys.getPrivate(),
            "wrong-caller-namespace",
            "spiffe://firemud/ns/other/sa/account-service"),
        publicationReadLeaf(
            name,
            keys.getPrivate(),
            "world-management",
            "spiffe://firemud/ns/test/sa/world-management-service"),
        publicationReadLeaf(
            name,
            keys.getPrivate(),
            "wrong-world-namespace",
            "spiffe://firemud/ns/other/sa/world-management-service"),
        publicationReadLeaf(
            name,
            keys.getPrivate(),
            "wrong-server-service",
            "spiffe://firemud/ns/test/sa/world-management-service"),
        publicationReadLeaf(
            name,
            keys.getPrivate(),
            "wrong-server-namespace",
            "spiffe://firemud/ns/other/sa/game-design-service"));
  }

  private static TestCertificate publicationReadLeaf(
      X500Name ca, PrivateKey issuerKey, String label, String uri) throws Exception {
    var keys = publicationReadKeyPair();
    var names =
        new GeneralNames(
            new GeneralName[] {
              new GeneralName(GeneralName.uniformResourceIdentifier, uri),
              new GeneralName(GeneralName.dNSName, "localhost"),
              new GeneralName(GeneralName.iPAddress, "127.0.0.1")
            });
    return new TestCertificate(
        label,
        keys.getPrivate(),
        publicationReadCertificate(
            new X500Name("CN=" + label + ", O=FireMUD Test"),
            keys.getPublic(),
            ca,
            issuerKey,
            false,
            names));
  }

  private static X509Certificate publicationReadCertificate(
      X500Name subject,
      java.security.PublicKey key,
      X500Name issuer,
      PrivateKey issuerKey,
      boolean ca,
      GeneralNames names)
      throws Exception {
    var start = Instant.now().minusSeconds(60);
    var builder =
        new JcaX509v3CertificateBuilder(
            issuer,
            BigInteger.valueOf(TEST_CERTIFICATE_SERIAL.getAndIncrement()),
            Date.from(start),
            Date.from(start.plusSeconds(60L * 60L * 24L * 14L)),
            subject,
            key);
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
    builder.addExtension(
        Extension.keyUsage,
        true,
        new KeyUsage(
            ca
                ? KeyUsage.keyCertSign | KeyUsage.cRLSign
                : KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
    if (!ca) {
      builder.addExtension(
          Extension.extendedKeyUsage,
          false,
          new ExtendedKeyUsage(
              new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));
      builder.addExtension(Extension.subjectAlternativeName, false, names);
    }
    return new JcaX509CertificateConverter()
        .setProvider(BouncyCastleProvider.PROVIDER_NAME)
        .getCertificate(
            builder.build(
                new JcaContentSignerBuilder("SHA256withRSA")
                    .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                    .build(issuerKey)));
  }

  private static KeyPair publicationReadKeyPair() throws Exception {
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    return generator.generateKeyPair();
  }

  private record TestCertificate(
      String label, PrivateKey privateKey, X509Certificate certificate) {}

  private record TestPki(
      X509Certificate ca,
      TestCertificate server,
      TestCertificate account,
      TestCertificate wrongCallerService,
      TestCertificate wrongCallerNamespace,
      TestCertificate worldManagement,
      TestCertificate wrongWorldNamespace,
      TestCertificate wrongServerService,
      TestCertificate wrongServerNamespace) {}

  @Test
  void authenticatedTerminalReadDispatchesActualStoredPublishedAndNoPublicationEvidence()
      throws Exception {
    for (boolean published : java.util.List.of(true, false)) {
      var fixture = fixture();
      if (published) publish(fixture);
      else noPublication(fixture);
      var expected =
          fixture.service().readExact(fixture.operation()).orElseThrow().terminalEvidenceBytes();
      var request =
          GameDesignPublicationTerminalReadEvidence.ReadRequest.create(
              "test", fixture.operation().canonicalBytes());
      for (String peer : java.util.List.of("account-service", "world-management-service")) {
        var result = readThroughHandler(fixture, request, peer);
        assertThat(result.error).isNull();
        assertThat(result.completed).isTrue();
        var evidence =
            GameDesignPublicationTerminalReadGrpcCodec.fromResponse(request, result.response);
        assertThat(evidence.terminalEvidence().orElseThrow().canonicalBytes()).isEqualTo(expected);
        assertThat(evidence.status().name()).isEqualTo(published ? "PUBLISHED" : "NO_PUBLICATION");
      }
    }
  }

  @Test
  void authenticatedTerminalReadMapsTransactionFailuresToUnavailable() throws Exception {
    var fixture = fixture();
    var request =
        GameDesignPublicationTerminalReadEvidence.ReadRequest.create(
            "test", fixture.operation().canonicalBytes());
    PlatformTransactionManager failingTransactions =
        new PlatformTransactionManager() {
          @Override
          public TransactionStatus getTransaction(TransactionDefinition definition) {
            throw new TransactionException("ISOLATED transaction manager failure") {};
          }

          @Override
          public void commit(TransactionStatus status) {}

          @Override
          public void rollback(TransactionStatus status) {}
        };
    var owner =
        new GameDesignPublicationOperationService(
            new GameDesignPublicationOperationRepository(fixture.dsl()), failingTransactions);

    var result = readThroughHandler(fixture, request, "account-service", owner);

    assertThat(result.error).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(result.response).isNull();
    assertThat(result.completed).isFalse();
  }

  @Test
  void authenticatedTerminalReadMapsResponseEncodingFailuresWithoutPartialResponses()
      throws Exception {
    var fixture = fixture();
    publish(fixture);
    var request =
        GameDesignPublicationTerminalReadEvidence.ReadRequest.create(
            "test", fixture.operation().canonicalBytes());

    for (RuntimeException encodingFailure :
        List.of(
            new IllegalArgumentException("ISOLATED invalid response"),
            new IllegalStateException("ISOLATED inconsistent response"),
            new RuntimeException("ISOLATED response encoder failure"))) {
      try (var codec =
          org.mockito.Mockito.mockStatic(
              GameDesignPublicationTerminalReadGrpcCodec.class,
              org.mockito.Mockito.CALLS_REAL_METHODS)) {
        codec
            .when(() ->
                GameDesignPublicationTerminalReadGrpcCodec.toResponse(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
            .thenThrow(encodingFailure);

        var result = readThroughHandler(fixture, request, "account-service");

        Status.Code expected =
            encodingFailure instanceof IllegalArgumentException
                    || encodingFailure instanceof IllegalStateException
                ? Status.Code.FAILED_PRECONDITION
                : Status.Code.INTERNAL;
        assertThat(result.error).isEqualTo(expected);
        assertThat(result.response).isNull();
        assertThat(result.completed).isFalse();
      }
    }
  }

  @Test
  void authenticatedTerminalReadReturnsUnknownOnlyForAbsentOrPendingOperation() throws Exception {
    var fixture = fixture();
    var pending =
        GameDesignPublicationTerminalReadEvidence.ReadRequest.create(
            "test", fixture.operation().canonicalBytes());
    var result = readThroughHandler(fixture, pending, "world-management-service");
    var evidence =
        GameDesignPublicationTerminalReadGrpcCodec.fromResponse(pending, result.response);
    assertThat(evidence.status())
        .isEqualTo(GameDesignPublicationTerminalReadEvidence.Status.UNKNOWN);
    assertThat(evidence.terminalEvidence()).isEmpty();
    var absentOperation =
        IsolatedPublicationOperationFixtures.fresh(
            fixture.operation().account().input().selection().target());
    var absent =
        GameDesignPublicationTerminalReadEvidence.ReadRequest.create(
            "test", absentOperation.canonicalBytes());
    var absentResult = readThroughHandler(fixture, absent, "account-service");
    assertThat(
            GameDesignPublicationTerminalReadGrpcCodec.fromResponse(absent, absentResult.response)
                .status())
        .isEqualTo(GameDesignPublicationTerminalReadEvidence.Status.UNKNOWN);
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().outcome())
        .isEqualTo("PENDING");
  }

  @Test
  void publicationReceiptSurvivesAnAdditiveReleaseColumnAndTheReleaseCannotChange()
      throws Exception {
    var fixture = fixture();
    publish(fixture);
    var original = fixture.service().readExact(fixture.operation()).orElseThrow();
    assertThat(original.outcome()).isEqualTo("PUBLISHED");

    fixture
        .dsl()
        .execute("ALTER TABLE published_release_bundle ADD COLUMN future_optional_evidence TEXT");
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().receiptBytes())
        .isEqualTo(original.receiptBytes());
    assertThatThrownBy(() ->
            fixture
                .dsl()
                .execute(
                    "UPDATE published_release_bundle SET generation_config_revision = 'changed' WHERE tenant_id = ? AND version_id = ?",
                    fixture.operation().tenantKey(),
                    fixture.operation().versionId()))
        .isInstanceOf(RuntimeException.class);
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().receiptBytes())
        .isEqualTo(original.receiptBytes());

    var publishedAfterwards = fixture();
    publishedAfterwards
        .dsl()
        .execute("ALTER TABLE published_release_bundle ADD COLUMN future_optional_evidence TEXT");
    publish(publishedAfterwards);
    var read =
        publishedAfterwards.service().readExact(publishedAfterwards.operation()).orElseThrow();
    assertThat(read.outcome()).isEqualTo("PUBLISHED");
    assertThat(read.receiptBytes()).isNotNull();
  }

  private ReadCollector readThroughHandler(
      Fixture fixture,
      GameDesignPublicationTerminalReadEvidence.ReadRequest request,
      String service) {
    return readThroughHandler(fixture, request, service, fixture.service());
  }

  private ReadCollector readThroughHandler(
      Fixture fixture,
      GameDesignPublicationTerminalReadEvidence.ReadRequest request,
      String service,
      GameDesignPublicationOperationService owner) {
    var handler = new GameDesignPublicationTerminalReadGrpcService(owner, "test");
    var collector = new ReadCollector();
    var context =
        Context.current()
            .withValue(
                GrpcPeerIdentity.CONTEXT_KEY,
                new GrpcPeerIdentity("spiffe://firemud/ns/test/sa/" + service, "test", service));
    var previous = context.attach();
    try {
      handler.readGameDesignPublicationTerminal(
          GameDesignPublicationTerminalReadGrpcCodec.toRequest(request), collector);
    } finally {
      context.detach(previous);
    }
    return collector;
  }

  private static final class ReadCollector
      implements StreamObserver<ReadGameDesignPublicationTerminalResponse> {
    private ReadGameDesignPublicationTerminalResponse response;
    private Status.Code error;
    private boolean completed;

    @Override
    public void onNext(ReadGameDesignPublicationTerminalResponse value) {
      response = value;
    }

    @Override
    public void onError(Throwable failure) {
      error = Status.fromThrowable(failure).getCode();
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }

  private static final String ASSET_FILE_NAME = "publication-operation-logo.png";
  private static final String ASSET_CONTENT_TYPE = "image/png";
  private static final byte[] ASSET_BYTES =
      "isolated publication asset bytes".getBytes(StandardCharsets.UTF_8);
  private static final String PUBLIC_BASE_URL = "https://assets.example.invalid/assets";

  @Test
  void noPublicationReceiptReplaysAfterLostResponseAndExcludesDelayedFinalizerAndRawInsert()
      throws Exception {
    var fixture = fixture();
    noPublication(fixture);
    var original = fixture.service().readExact(fixture.operation()).orElseThrow();
    assertThat(original.outcome()).isEqualTo("NO_PUBLICATION");
    var noPublication =
        GameDesignPublicationTerminalEvidence.fromStored(original.terminalEvidenceBytes());
    assertThat(noPublication.outcome())
        .isEqualTo(GameDesignPublicationTerminalEvidence.Outcome.NO_PUBLICATION);
    assertThatThrownBy(noPublication::publicationVersionStateEpoch)
        .isInstanceOf(IllegalStateException.class);
    assertThat(fixture.service().retainVerifiedOperation(fixture.operation()).receiptBytes())
        .isEqualTo(original.receiptBytes());
    assertThatThrownBy(() ->
            fixture
                .write()
                .executeWithoutResult(status ->
                    fixture
                        .operations()
                        .requirePending(
                            fixture.operation().tenantKey(),
                            fixture.operation().workflowId(),
                            fixture.operation().versionId(),
                            fixture.operation().selectionDigest())))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("SEALED_OR_CHANGED");
    assertThatThrownBy(
            () -> fixture.write().executeWithoutResult(status -> rawReleaseInsert(fixture)))
        .hasMessageContaining("selected publication is absent, sealed, or changed");
    assertThat(
            fixture
                .releases()
                .findByTenantIdAndVersionId(
                    fixture.operation().tenantKey(), fixture.operation().versionId()))
        .isEmpty();
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().receiptBytes())
        .isEqualTo(original.receiptBytes());
  }

  @Test
  void terminalEvidenceKeepsOriginalCommittedEpochAfterLaterVersionTransition() throws Exception {
    var fixture = fixture();
    publish(fixture);
    var original = fixture.service().readExact(fixture.operation()).orElseThrow();
    var terminal =
        GameDesignPublicationTerminalEvidence.fromStored(original.terminalEvidenceBytes());
    long captured = terminal.publicationVersionStateEpoch();
    assertThat(captured).isEqualTo(fixture.operation().world().request().versionStateEpoch() + 1);
    assertThat(terminal.operationBytes()).isEqualTo(fixture.operation().canonicalBytes());
    fixture
        .write()
        .executeWithoutResult(status -> {
          var version =
              fixture
                  .versions()
                  .findByTenantIdAndIdForUpdate(
                      fixture.operation().tenantKey(), fixture.operation().versionId())
                  .orElseThrow();
          version.setVersionState(VersionLifecycleState.RETIRED);
          version.setVersionStateEpoch(captured + 1);
          fixture.versions().save(version);
        });
    var replay = fixture.service().readExact(fixture.operation()).orElseThrow();
    assertThat(replay.terminalEvidenceBytes()).isEqualTo(original.terminalEvidenceBytes());
    assertThat(
            GameDesignPublicationTerminalEvidence.fromStored(replay.terminalEvidenceBytes())
                .publicationVersionStateEpoch())
        .isEqualTo(captured);
  }

  @Test
  void terminalExtensionRefusesRawEpochDigestBytesAndReleaseContentSubstitution() throws Exception {
    var fixture = fixture();
    publish(fixture);
    var original = fixture.service().readExact(fixture.operation()).orElseThrow();
    for (String assignment :
        java.util.List.of(
            "publication_version_state_epoch = publication_version_state_epoch + 1",
            "published_release_bundle_digest = 'sha256:' || repeat('f', 64)",
            "terminal_evidence_bytes = terminal_evidence_bytes || decode('00', 'hex')",
            "release_content_bytes = release_content_bytes || decode('00', 'hex')")) {
      assertThatThrownBy(() ->
              fixture
                  .write()
                  .executeWithoutResult(status ->
                      fixture
                          .dsl()
                          .execute(
                              "UPDATE game_design_publication_operation SET "
                                  + assignment
                                  + " WHERE publish_workflow_id = ?",
                              fixture.operation().workflowId())))
          .hasMessageContaining("publication operation identity or terminal outcome is immutable");
    }
    assertThatThrownBy(() ->
            fixture
                .write()
                .executeWithoutResult(status ->
                    fixture
                        .dsl()
                        .execute(
                            "UPDATE published_release_bundle SET generation_config_revision = 'changed' WHERE tenant_id = ? AND version_id = ?",
                            fixture.operation().tenantKey(),
                            fixture.operation().versionId())))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            fixture.service().readExact(fixture.operation()).orElseThrow().terminalEvidenceBytes())
        .isEqualTo(original.terminalEvidenceBytes());
  }

  @Test
  void originalSealRejectsForgedCommittedEpochAndPreservesPendingOwnerRows() throws Exception {
    for (String forgedField : java.util.List.of("epoch", "digest", "content", "terminal")) {
      String expectedGuardMessage =
          forgedField.equals("terminal")
              ? "publication terminal bytes differ from original owner result"
              : "publication terminal content or committed epoch differs from owner seal";
      var fixture = fixture();
      assertThatThrownBy(() ->
              fixture
                  .write()
                  .executeWithoutResult(status -> {
                    publishInTransaction(fixture, false);
                    rawTerminalSeal(fixture, forgedField);
                  }))
          .hasMessageContaining(expectedGuardMessage);
      var pending = fixture.service().readExact(fixture.operation()).orElseThrow();
      assertThat(pending.outcome()).isEqualTo("PENDING");
      assertThat(pending.terminalEvidenceBytes()).isNull();
      publish(fixture);
      assertThat(
              fixture
                  .service()
                  .readExact(fixture.operation())
                  .orElseThrow()
                  .terminalEvidenceBytes())
          .isNotNull();
    }
  }

  @Test
  void publicationSealEpochMustRemainTheActualVersionEpochThroughCommit() throws Exception {
    var fixture = fixture();
    assertThatThrownBy(() ->
            fixture
                .write()
                .executeWithoutResult(status -> {
                  publishInTransaction(fixture);
                  fixture
                      .dsl()
                      .execute(
                          "UPDATE version SET version_state_epoch = version_state_epoch + 1 WHERE tenant_id = ? AND id = ?",
                          fixture.operation().tenantKey(),
                          fixture.operation().versionId());
                }))
        .isInstanceOf(RuntimeException.class);
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().outcome())
        .isEqualTo("PENDING");
  }

  @Test
  void publishedReceiptCannotBeDemotedByStaleFailureAndRetainsOriginalFreezeEpoch()
      throws Exception {
    var fixture = fixture();
    var staleFailure =
        fixture.attempts().findByPublishWorkflowId(fixture.operation().workflowId()).orElseThrow();
    publish(fixture);
    var original = fixture.service().readExact(fixture.operation()).orElseThrow();
    assertThat(original.outcome()).isEqualTo("PUBLISHED");
    assertThat(fixture.service().retainVerifiedOperation(fixture.operation()).receiptBytes())
        .isEqualTo(original.receiptBytes());
    assertThat(
            fixture
                .versions()
                .findByTenantIdAndId(
                    fixture.operation().tenantKey(), fixture.operation().versionId())
                .orElseThrow()
                .getVersionStateEpoch())
        .isEqualTo(fixture.operation().world().request().versionStateEpoch() + 1);
    staleFailure.setStatus(PublishAttemptStatus.FAILED);
    assertThatThrownBy(() ->
            fixture.write().executeWithoutResult(status -> fixture.attempts().save(staleFailure)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("CAS_CONFLICT");
    assertThatThrownBy(() -> noPublication(fixture)).isInstanceOf(IllegalStateException.class);
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().receiptBytes())
        .isEqualTo(original.receiptBytes());
  }

  @Test
  void failedAtomicCommitLeavesAttemptOperationVersionAndReleasePendingForExactRetry()
      throws Exception {
    var fixture = fixture();
    assertThatThrownBy(() ->
            fixture
                .write()
                .executeWithoutResult(status -> {
                  publishInTransaction(fixture);
                  throw new IllegalStateException("ISOLATED rollback after all owner writes");
                }))
        .hasMessageContaining("rollback after all owner writes");
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().outcome())
        .isEqualTo("PENDING");
    assertThat(
            fixture
                .releases()
                .findByTenantIdAndVersionId(
                    fixture.operation().tenantKey(), fixture.operation().versionId()))
        .isEmpty();
    assertThat(
            fixture
                .attempts()
                .findByPublishWorkflowId(fixture.operation().workflowId())
                .orElseThrow()
                .getStatus())
        .isEqualTo(PublishAttemptStatus.PENDING);
    assertThat(
            fixture
                .versions()
                .findByTenantIdAndId(
                    fixture.operation().tenantKey(), fixture.operation().versionId())
                .orElseThrow()
                .getVersionState())
        .isEqualTo(VersionLifecycleState.DRAFT);
    publish(fixture);
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().outcome())
        .isEqualTo("PUBLISHED");
  }

  @Test
  void noPublicationSerializesAgainstAnAlreadyScheduledLatePublisher() throws Exception {
    var fixture = fixture();
    var sealed = new CountDownLatch(1);
    var releaseSeal = new CountDownLatch(1);
    var attempting = new CountDownLatch(1);
    var winnerPid = new AtomicInteger();
    var loserPid = new AtomicInteger();
    try (var executor = Executors.newFixedThreadPool(2)) {
      var winner =
          executor.submit(() ->
              fixture
                  .write()
                  .executeWithoutResult(status -> {
                    noPublicationInTransaction(fixture);
                    winnerPid.set(
                        java.util.Objects.requireNonNull(
                                fixture.dsl().fetchOne("SELECT pg_backend_pid()"),
                                "no-publication transaction must expose its PostgreSQL backend")
                            .get(0, Integer.class));
                    sealed.countDown();
                    await(releaseSeal);
                  }));
      assertThat(sealed.await(10, TimeUnit.SECONDS)).isTrue();
      var loser =
          executor.submit(() -> {
            fixture
                .write()
                .executeWithoutResult(status -> {
                  loserPid.set(
                      java.util.Objects.requireNonNull(
                              fixture.dsl().fetchOne("SELECT pg_backend_pid()"),
                              "late publisher transaction must expose its PostgreSQL backend")
                          .get(0, Integer.class));
                  attempting.countDown();
                  assertThatThrownBy(() -> publishInTransaction(fixture))
                      .isInstanceOf(IllegalStateException.class);
                });
          });
      assertThat(attempting.await(10, TimeUnit.SECONDS)).isTrue();
      boolean observedBlock = false;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline) {
        var activity =
            fixture
                .dsl()
                .fetchOne(
                    "SELECT ? = ANY(pg_blocking_pids(pid)) AND wait_event_type = 'Lock' "
                        + "AND query LIKE 'SELECT id FROM game WHERE tenant_id%' AS blocked "
                        + "FROM pg_stat_activity WHERE pid = ?",
                    winnerPid.get(), loserPid.get());
        if (activity != null && Boolean.TRUE.equals(activity.get("blocked", Boolean.class))) {
          observedBlock = true;
          break;
        }
        Thread.sleep(25);
      }
      assertThat(observedBlock)
          .as("late publisher backend blocked by no-publication winner on the game owner lock")
          .isTrue();
      releaseSeal.countDown();
      winner.get(10, TimeUnit.SECONDS);
      loser.get(10, TimeUnit.SECONDS);
    } finally {
      releaseSeal.countDown();
    }
    assertThat(fixture.service().readExact(fixture.operation()).orElseThrow().outcome())
        .isEqualTo("NO_PUBLICATION");
  }

  private void noPublication(Fixture fixture) {
    fixture.write().executeWithoutResult(status -> noPublicationInTransaction(fixture));
  }

  private void noPublicationInTransaction(Fixture fixture) {
    var op = fixture.operation();
    fixture
        .operations()
        .requirePending(op.tenantKey(), op.workflowId(), op.versionId(), op.selectionDigest());
    var attempt =
        fixture.attempts().findByPublishWorkflowIdForUpdate(op.workflowId()).orElseThrow();
    attempt.setStatus(PublishAttemptStatus.FAILED);
    attempt.setFailureCode("ISOLATED_BUSINESS_DENIAL");
    fixture.attempts().save(attempt);
    fixture
        .operations()
        .seal(op.tenantKey(), op.workflowId(), op.versionId(), op.selectionDigest(), false);
  }

  private void publish(Fixture fixture) {
    fixture.write().executeWithoutResult(status -> publishInTransaction(fixture));
  }

  private void publishInTransaction(Fixture fixture) {
    publishInTransaction(fixture, true);
  }

  private void publishInTransaction(Fixture fixture, boolean seal) {
    var op = fixture.operation();
    fixture
        .operations()
        .requirePending(op.tenantKey(), op.workflowId(), op.versionId(), op.selectionDigest());
    fixture.releases().save(bundle(fixture));
    var version =
        fixture
            .versions()
            .findByTenantIdAndIdForUpdate(op.tenantKey(), op.versionId())
            .orElseThrow();
    version.setVersionState(VersionLifecycleState.PUBLISHED);
    version.setVersionStateEpoch(version.getVersionStateEpoch() + 1);
    fixture.versions().save(version);
    var artifact =
        fixture
            .artifacts()
            .findByTenantIdAndVersionIdForUpdate(op.tenantKey(), op.versionId())
            .orElseThrow();
    artifact.setArtifactState(VersionAssetArtifactState.PUBLISHED);
    artifact.setStateEpoch(Math.addExact(artifact.getStateEpoch(), 1L));
    fixture.artifacts().save(artifact);
    var attempt =
        fixture.attempts().findByPublishWorkflowIdForUpdate(op.workflowId()).orElseThrow();
    attempt.setStatus(PublishAttemptStatus.SUCCEEDED);
    fixture.attempts().save(attempt);
    if (seal) {
      fixture
          .operations()
          .seal(op.tenantKey(), op.workflowId(), op.versionId(), op.selectionDigest(), true);
    }
  }

  /**
   * Attempts a raw first seal, so failures prove content/epoch binding rather than only
   * immutability.
   */
  private void rawTerminalSeal(Fixture fixture, String forgedField) {
    var op = fixture.operation();
    var row =
        java.util.Objects.requireNonNull(
            fixture
                .dsl()
                .fetchOne(
                    "SELECT to_jsonb(r)::TEXT AS evidence, publication_release_content(r) AS content, 'sha256:' || encode(sha256(publication_release_content(r)), 'hex') AS digest FROM published_release_bundle r WHERE tenant_id = ? AND version_id = ?",
                    op.tenantKey(),
                    op.versionId()));
    String evidence = row.get("evidence", String.class);
    byte[] content = row.get("content", byte[].class);
    String digest = row.get("digest", String.class);
    long epoch = op.world().request().versionStateEpoch() + 1;
    var old = new ByteArrayOutputStream();
    DraftAuthorizationFenceBinding.frame(old, "game-design-publication-owner-readback/v1");
    DraftAuthorizationFenceBinding.frame(old, op.canonicalBytes());
    DraftAuthorizationFenceBinding.frame(old, "PUBLISHED");
    DraftAuthorizationFenceBinding.frame(old, evidence);
    var terminal = new ByteArrayOutputStream();
    DraftAuthorizationFenceBinding.frame(terminal, "game-design-publication-terminal/v1");
    DraftAuthorizationFenceBinding.frame(terminal, op.canonicalBytes());
    DraftAuthorizationFenceBinding.frame(terminal, "PUBLISHED");
    DraftAuthorizationFenceBinding.frame(terminal, content);
    DraftAuthorizationFenceBinding.frame(terminal, Long.toString(epoch));
    fixture
        .dsl()
        .execute(
            "UPDATE game_design_publication_operation SET outcome = 'PUBLISHED', revision = revision + 1, result_bytes = ?, release_row_json = ?, terminal_evidence_bytes = ?, publication_version_state_epoch = ?, release_content_bytes = ?, published_release_bundle_digest = ? WHERE publish_workflow_id = ?",
            old.toByteArray(),
            evidence,
            forgedField.equals("terminal") ? new byte[] {1} : terminal.toByteArray(),
            forgedField.equals("epoch") ? epoch + 1 : epoch,
            forgedField.equals("content") ? new byte[] {1} : content,
            forgedField.equals("digest") ? "sha256:" + "f".repeat(64) : digest,
            op.workflowId());
  }

  private PublishedReleaseBundle bundle(Fixture fixture) {
    var op = fixture.operation();
    var bundle = new PublishedReleaseBundle();
    bundle.setTenantId(op.tenantKey());
    bundle.setVersionId(op.versionId());
    bundle.setVersionNumber(1);
    bundle.setCanonicalTenantId(op.account().tenantId());
    bundle.setCanonicalVersionId(op.world().request().canonicalVersionId());
    bundle.setAttestationSchemaVersion("v2");
    bundle.setPublishWorkflowId(op.workflowId());
    bundle.setManifestHash(fixture.candidate().manifest().manifestHash());
    bundle.setManifestSchemaVersion(1);
    bundle.setArtifactDigestsJson(
        new ObjectMapper().writeValueAsString(fixture.candidate().manifest().artifactDigests()));
    bundle.setRequiredManifestAssetKeysJson(
        new ObjectMapper()
            .writeValueAsString(fixture.candidate().manifest().requiredManifestAssetKeys()));
    bundle.setCommandDefinitionsJson("[]");
    bundle.setGenerationConfigRevision("generation-1");
    bundle.setParticipantDigestsJson(
        new ObjectMapper()
            .writeValueAsString(
                PublishedWorldSelectorFixtures.participants(
                    op.versionId(),
                    op.world(),
                    AuthoredWorldReleaseAttestationEvidence.SELECTOR_SCHEMA_VERSION)));
    bundle.setWorldPublishedStartLocationEvidenceJson(
        new String(op.world().canonicalBytes(), StandardCharsets.UTF_8));
    return bundle;
  }

  private void rawReleaseInsert(Fixture fixture) {
    var bundle = bundle(fixture);
    fixture
        .dsl()
        .execute(
            "INSERT INTO published_release_bundle (tenant_id, version_id, version_number, canonical_tenant_id, canonical_version_id, "
                + "published_release_bundle_ref, attestation_schema_version, publish_workflow_id, manifest_hash, generation_config_revision, manifest_schema_version, "
                + "artifact_digests_json, required_manifest_asset_keys_json, participant_digests_json, command_definitions_json, script_only, world_published_start_location_evidence_json) "
                + "VALUES (?, ?, 1, ?, ?, ?, 'v2', ?, ?, ?, 1, '[]', '[]', ?, '[]', FALSE, ?)",
            bundle.getTenantId(),
            bundle.getVersionId(),
            bundle.getCanonicalTenantId(),
            bundle.getCanonicalVersionId(),
            UUID.randomUUID().toString(),
            bundle.getPublishWorkflowId(),
            bundle.getManifestHash(),
            bundle.getGenerationConfigRevision(),
            bundle.getParticipantDigestsJson(),
            bundle.getWorldPublishedStartLocationEvidenceJson());
  }

  private Fixture fixture() throws Exception {
    var database = CURRENT_DATABASES.checkout();
    currentDatabases.add(database);
    return fixture(CURRENT_SCHEMA, dataSource(database.connectionSettings(), CURRENT_SCHEMA));
  }

  private static DriverManagerDataSource dataSource(ConnectionSettings connection, String schema) {
    var source =
        new DriverManagerDataSource(connection.url(), connection.username(), connection.password());
    source.setSchema(schema);
    return source;
  }

  private static void migrate(DriverManagerDataSource source, String schema) {
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(Map.of("serviceSchema", schema))
        .locations(
            "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize())
        .table("flyway_schema_history_game_design_service")
        .load()
        .migrate();
  }

  private Fixture fixture(String schema, DriverManagerDataSource source) throws Exception {
    var transactions = new DataSourceTransactionManager(source);
    var write = new TransactionTemplate(transactions);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    var configuration = new org.jooq.impl.DefaultConfiguration();
    configuration.set(SQLDialect.POSTGRES);
    configuration.set(
        new org.jooq.impl.DataSourceConnectionProvider(
            new TransactionAwareDataSourceProxy(source)));
    configuration.set(
        new org.springframework.boot.jooq.autoconfigure.SpringTransactionProvider(transactions));
    var dsl = DSL.using(configuration);
    var games = new GameRepository(dsl);
    var properties = new PostgresProperties();
    properties.setSchema(schema);
    var versions = new VersionRepository(dsl);
    Game game =
        write.execute(status -> {
          var requested = new Game();
          requested.setTenantId("ISOLATED-" + UUID.randomUUID().toString().substring(0, 8));
          requested.setName("ISOLATED publication owner");
          return games.save(requested);
        });
    Version version =
        write.execute(status -> {
          var requested = new Version();
          requested.setTenantId(game.getTenantId());
          requested.setVersionNumber(1);
          return versions.save(requested);
        });
    var target =
        new TargetProof(
            version.getCanonicalTenantId(),
            version.getCanonicalVersionId(),
            version.getId(),
            version.getTenantId(),
            version.getIdentitySourceGameRowId(),
            version.getIdentitySourceGameTenantKey(),
            version.getIdentitySourceProvenanceKind());
    var gameAssets = new GameAssetRepository(dsl);
    GameAsset asset =
        write.execute(status -> {
          var requested = new GameAsset();
          requested.setTenantId(game.getTenantId());
          requested.setFileName(ASSET_FILE_NAME);
          requested.setContentType(ASSET_CONTENT_TYPE);
          requested.setData(ASSET_BYTES);
          return gameAssets.save(requested);
        });
    var operation =
        write.execute(status -> {
          try {
            return IsolatedPublicationOwnerSetup.retainFrozenSourceBacked(
                dsl,
                target,
                version.getVersionStateEpoch(),
                "ISOLATED selected source and publication fixture",
                List.of(
                    new IsolatedPublicationOwnerSetup.OrdinaryAsset(
                        asset.getId(), ASSET_FILE_NAME)));
          } catch (Exception failure) {
            throw new IllegalStateException(failure);
          }
        });
    var operations = new GameDesignPublicationOperationRepository(dsl);
    var artifacts = new VersionAssetArtifactRepository(dsl);
    var publicationRepository = new VersionAssetPublicationRepository(dsl);
    var snapshot =
        write.execute(status ->
            publicationRepository.freezeOrReadSnapshot(
                game.getTenantId(), version.getVersionNumber()));
    var artifactService =
        new VersionAssetArtifactServiceImpl(
            artifacts, null, versions, null, null, null, null, null, new ObjectMapper());
    write.execute(status ->
        artifactService.stageExport(
            game.getTenantId(),
            version.getId(),
            version.getVersionNumber(),
            operation.workflowId()));
    var candidateService =
        new VersionAssetExportCandidateServiceImpl(
            versions,
            games,
            new PublishAttemptRepository(dsl),
            artifacts,
            publicationRepository,
            transactions,
            new ObjectMapper());
    var requestedCandidate = candidate(snapshot);
    var committedCandidate =
        candidateService.recordExportCandidate(
            game.getTenantId(), version.getVersionNumber(), requestedCandidate);
    var readCandidate =
        candidateService.readExportCandidate(game.getTenantId(), version.getVersionNumber());
    assertThat(committedCandidate).isEqualTo(requestedCandidate);
    assertThat(readCandidate).isEqualTo(committedCandidate);
    return new Fixture(
        dsl,
        write,
        versions,
        new PublishAttemptRepository(dsl),
        new PublishedReleaseBundleRepository(dsl),
        artifacts,
        operations,
        new GameDesignPublicationOperationService(operations, transactions),
        operation,
        readCandidate);
  }

  private FrozenAssetExportCandidate candidate(
      VersionAssetPublicationRepository.ExportSnapshot snapshot) {
    var source = snapshot.items().get(0);
    String contentDigest = source.contentDigest();
    String objectKey = "artifacts/sha256/" + contentDigest.substring("sha256:".length());
    var digest =
        new PublishedArtifactDigest(
            source.usageKey(), "BINARY", objectKey, contentDigest, source.contentType(), 1);
    String url = PUBLIC_BASE_URL + "/" + objectKey;
    String manifestJson =
        "{\"schemaVersion\":1,\"assets\":{\""
            + source.usageKey()
            + "\":{\"usageKey\":\""
            + source.usageKey()
            + "\",\"artifactKind\":\"BINARY\",\"immutableObjectKey\":\""
            + objectKey
            + "\",\"contentDigest\":\""
            + contentDigest
            + "\",\"contentType\":\""
            + source.contentType()
            + "\",\"artifactSchemaVersion\":1,\"producerService\":\"game-design-service\",\"versionId\":\""
            + snapshot.canonicalVersionId()
            + "\",\"url\":\""
            + url
            + "\"}}}";
    return new FrozenAssetExportCandidate(
        new ExportedAssetManifest(
            sha256(manifestJson.getBytes(StandardCharsets.UTF_8)),
            1,
            List.of(source.usageKey()),
            List.of(digest)),
        PUBLIC_BASE_URL);
  }

  private static String sha256(byte[] bytes) {
    try {
      return "sha256:"
          + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("ISOLATED barrier timed out");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private record OperationRowSnapshot(
      String rowJson, byte[] requestBytes, String requestChecksum, String rowChecksum) {}

  private record TableSnapshot(String rowJson, String xmin) {}

  private record TerminalOwnerSnapshot(
      TableSnapshot operation,
      TableSnapshot release,
      TableSnapshot version,
      TableSnapshot artifact) {}

  private record CompletionTransportCall(
      String requestId,
      String targetNamespace,
      byte[] operationBytes,
      byte[] terminalBytes,
      boolean ownerTransactionActive,
      boolean ownerSynchronizationActive) {}

  private static final class CompletionProbe {
    private final List<CompletionTransportCall> calls = new CopyOnWriteArrayList<>();
    private final AtomicBoolean loseFirstResponse = new AtomicBoolean(true);
    private final AtomicBoolean injectCallerContext = new AtomicBoolean();
    private final AtomicInteger responses = new AtomicInteger();
  }

  private record ControlledTerminalRow(byte[] operationBytes, byte[] terminalBytes) {
    private ControlledTerminalRow {
      operationBytes = operationBytes.clone();
      terminalBytes = terminalBytes.clone();
    }

    @Override
    public byte[] operationBytes() {
      return operationBytes.clone();
    }

    @Override
    public byte[] terminalBytes() {
      return terminalBytes.clone();
    }
  }

  private record ControlledCompletionCall(
      byte[] operationBytes,
      byte[] terminalBytes,
      UUID publicationFence,
      String publicationRequestId,
      String workflowId,
      int completedGdsReads,
      boolean ownerTransactionActive,
      boolean ownerSynchronizationActive) {
    private ControlledCompletionCall {
      operationBytes = operationBytes.clone();
      terminalBytes = terminalBytes.clone();
    }

    @Override
    public byte[] operationBytes() {
      return operationBytes.clone();
    }

    @Override
    public byte[] terminalBytes() {
      return terminalBytes.clone();
    }
  }

  private record ControlledWorldRepository(
      WorldPublicationTerminalRepository repository,
      Map<UUID, ControlledTerminalRow> retained,
      List<ControlledCompletionCall> calls,
      AtomicInteger effects) {
    private List<byte[]> retainedTerminalBytes() {
      return retained.values().stream().map(ControlledTerminalRow::terminalBytes).toList();
    }
  }

  private record Fixture(
      DSLContext dsl,
      TransactionTemplate write,
      VersionRepository versions,
      PublishAttemptRepository attempts,
      PublishedReleaseBundleRepository releases,
      VersionAssetArtifactRepository artifacts,
      GameDesignPublicationOperationRepository operations,
      GameDesignPublicationOperationService service,
      GameDesignPublicationOperation operation,
      FrozenAssetExportCandidate candidate) {}
}
