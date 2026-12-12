package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.codec.ByteArrayCodec;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import net.firedevops.firemud.account.v1.IssueHumanOperatorAuthorizationReferenceRequest;
import net.firedevops.firemud.account.v1.ReadRedeemedOperationProjectionRequest;
import net.firedevops.firemud.account.v1.RecoverOperatorAuthorizationReferenceRequest;
import net.firedevops.firemud.account.v1.RedeemOperatorAuthorizationRequest;
import net.firedevops.firemud.account.v1.StartSessionOperatorAuthorizationServiceGrpc;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.client.StartSessionReservationEvidenceClient;
import net.firedevops.firemud.accountservice.config.AccountStartSessionOperatorAuthorizationConfiguration;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.AuthorityScope;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionOperatorAuthorizationRepository;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseCacheFixture;
import net.firedevops.firemud.accountservice.service.impl.StartSessionOperatorAuthorizationGrpcService;
import net.firedevops.firemud.accountservice.service.session.AccountOperatorAuthorizationFingerprintKeyring.OwnerKeySource;
import net.firedevops.firemud.accountservice.testsupport.AccountStartSessionReservationProofPki;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.SourceContext;
import net.firedevops.firemud.common.account.authority.AccountAuthoritySourceEventV1Codec;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.operator.StartSessionPreAuthorizationReservationTuple;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptContribution;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.loggingadmin.StartSessionReservationMutationTestFixtures;
import net.firedevops.firemud.loggingadmin.operator.StartSessionPreAuthorizationReservationService.ClaimEvidence;
import net.firedevops.firemud.loggingadmin.operator.StartSessionPreAuthorizationReservationService.ClaimPurpose;
import net.firedevops.firemud.loggingadmin.operator.StartSessionPreAuthorizationReservationService.ClaimState;
import net.firedevops.firemud.loggingadmin.operator.StartSessionPreAuthorizationReservationService.Phase;
import net.firedevops.firemud.loggingadmin.operator.StartSessionPreAuthorizationReservationService.State;
import net.firedevops.firemud.loggingadmin.service.impl.StartSessionReservationEvidenceGrpcService;
import net.firedevops.firemud.loggingadmin.service.impl.StartSessionReservationEvidenceLeafApproval;
import net.firedevops.firemud.loggingadmin.v1.ReadCurrentClaimEvidenceRequest;
import net.firedevops.firemud.loggingadmin.v1.ReadCurrentClaimEvidenceResponse;
import net.firedevops.firemud.loggingadmin.v1.StartSessionReservationEvidencePurpose;
import net.firedevops.firemud.loggingadmin.v1.StartSessionReservationEvidenceServiceGrpc;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Isolated positive Account storage/producer proof with explicitly stipulated upstream trust,
 * materializer Secret observations, validator inventory/acceptance and external creator/legal
 * evidence. Generated ephemeral key custody and test-only ConfigMap CAS replace platform delivery.
 * Real Account repositories, transactions, coordinator, materialization RPC owner, mounted signer,
 * issuance, physical Coordination Redis and actor/order owners execute. No production trust,
 * deployed Pod attribution, World APPLIED, public wiring or runtime activation is established.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class AccountControlUiPositiveOwnerPostgresIntegrationTest {
  private static final Network NETWORK = Network.newNetwork();
  private static final String PASSWORD = UUID.randomUUID().toString();

  @Container
  static final PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres())
          .withLabel("firemud.proof", "account-shared-abuse")
          .withLabel(
              "firemud.proof.run", System.getenv().getOrDefault("GITHUB_RUN_ID", "local-unrun"))
          .withStartupTimeout(java.time.Duration.ofSeconds(60))
          .withCreateContainerCmdModifier(command ->
              java.util.Objects.requireNonNull(command.getHostConfig())
                  .withMemory(512L * 1024 * 1024)
                  .withMemorySwap(512L * 1024 * 1024)
                  .withPidsLimit(256L));

  @Container
  static final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis())
          .withLabel("firemud.proof", "account-shared-abuse")
          .withLabel(
              "firemud.proof.run", System.getenv().getOrDefault("GITHUB_RUN_ID", "local-unrun"))
          .withStartupTimeout(java.time.Duration.ofSeconds(30))
          .withCreateContainerCmdModifier(command ->
              java.util.Objects.requireNonNull(command.getHostConfig())
                  .withMemory(256L * 1024 * 1024)
                  .withMemorySwap(256L * 1024 * 1024)
                  .withPidsLimit(128L))
          .withNetwork(NETWORK)
          .withNetworkAliases("positive-control-ui-primary")
          .withExposedPorts(6379)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--maxmemory",
              "64mb",
              "--maxmemory-policy",
              "noeviction",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always");

  @Container
  static final GenericContainer<?> replica =
      new GenericContainer<>(TestContainerImages.redis())
          .withLabel("firemud.proof", "account-shared-abuse")
          .withLabel(
              "firemud.proof.run", System.getenv().getOrDefault("GITHUB_RUN_ID", "local-unrun"))
          .withStartupTimeout(java.time.Duration.ofSeconds(30))
          .withCreateContainerCmdModifier(command ->
              java.util.Objects.requireNonNull(command.getHostConfig())
                  .withMemory(256L * 1024 * 1024)
                  .withMemorySwap(256L * 1024 * 1024)
                  .withPidsLimit(128L))
          .withNetwork(NETWORK)
          .dependsOn(redis)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--maxmemory",
              "64mb",
              "--maxmemory-policy",
              "noeviction",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always",
              "--replicaof",
              "positive-control-ui-primary",
              "6379");

  @Container
  static final AccountCredentialAbuseCacheFixture.CacheContainer credentialCache =
      AccountCredentialAbuseCacheFixture.container();

  @org.junit.jupiter.api.AfterAll
  static void closeOwnedNetwork() {
    Throwable failure = null;
    for (Runnable cleanup :
        List.<Runnable>of(
            credentialCache::stop, replica::stop, redis::stop, postgres::stop, NETWORK::close)) {
      try {
        cleanup.run();
      } catch (RuntimeException | Error cleanupFailure) {
        if (failure == null) failure = cleanupFailure;
        else if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
      }
    }
    if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
    if (failure instanceof Error error) throw error;
  }

  @TempDir Path temporary;

  private MtlsLoggingTransport loggingTransport;

  @AfterEach
  void clearLoggingTransport() throws Exception {
    SessionContext.clear();
    if (loggingTransport != null) {
      loggingTransport.close();
      loggingTransport = null;
    }
  }

  @Test
  @org.junit.jupiter.api.Timeout(180)
  void realSignerLifecycleIssuesAuthenticatesAndClaimsExactOriginalAccountOrder() throws Exception {
    var f =
        new AccountControlUiOwnerSourcesFixture(
            postgres.getJdbcUrl(),
            postgres.getUsername(),
            postgres.getPassword(),
            temporary,
            false);
    var lifecycle = new AccountControlUiSignerFixture(f, temporary);
    lifecycle.commit();
    // This is the actual private lifecycle-derived signer receipt, never a handcrafted Capture.
    var originalSigner = f.tx(lifecycle.signer::captureCurrent);
    assertThat(f.tx(() -> lifecycle.signer.requireOriginal(originalSigner.receipt())).receipt())
        .isEqualTo(originalSigner.receipt());
    var conflictingReceipt =
        new java.util.LinkedHashMap<>(
            AccountControlUiIssuanceRepository.object(originalSigner.receipt()));
    conflictingReceipt.put("publicResourceVersion", "contradictory-retained-version");
    byte[] conflicting = AccountControlUiAuthority.canonical(conflictingReceipt);
    assertThatThrownBy(() -> f.tx(() -> lifecycle.signer.requireOriginal(conflicting)))
        .isExactlyInstanceOf(AccountControlUiSignerOwner.SignerReceiptRefusedException.class);
    custody("encryption", "enc1", 11);
    custody("request-mac", "mac1", 29);
    try (var connections = new RedisFixture();
        var abuse = new AccountCredentialAbuseCacheFixture(credentialCache)) {
      var admin = connections.admin;
      var accountClient = connections.account;
      try (var connection = admin.connect(ByteArrayCodec.INSTANCE)) {
        connection
            .sync()
            .aclSetuser(
                "account_coord_app",
                new io.lettuce.core.AclSetuserArgs()
                    .reset()
                    .on()
                    .addPassword(PASSWORD)
                    .keyPattern("session:auth:token:*")
                    .addCommand(io.lettuce.core.protocol.CommandType.HELLO)
                    .addCommand(io.lettuce.core.protocol.CommandType.PING)
                    .addCommand(
                        io.lettuce.core.protocol.CommandType.CLIENT,
                        io.lettuce.core.protocol.CommandKeyword.SETINFO)
                    .addCommand(
                        io.lettuce.core.protocol.CommandType.ACL,
                        io.lettuce.core.protocol.CommandKeyword.WHOAMI)
                    .addCommand(
                        io.lettuce.core.protocol.CommandType.SCRIPT,
                        io.lettuce.core.protocol.CommandKeyword.LOAD)
                    .addCommand(io.lettuce.core.protocol.CommandType.EVALSHA)
                    .addCommand(io.lettuce.core.protocol.CommandType.GET)
                    .addCommand(io.lettuce.core.protocol.CommandType.SET)
                    .addCommand(io.lettuce.core.protocol.CommandType.PEXPIRETIME)
                    .addCommand(io.lettuce.core.protocol.CommandType.TIME));
        connection
            .sync()
            .dispatch(
                TestAclCommand.INSTANCE,
                new io.lettuce.core.output.StatusOutput<>(ByteArrayCodec.INSTANCE),
                new io.lettuce.core.protocol.CommandArgs<>(ByteArrayCodec.INSTANCE)
                    .add("SETUSER")
                    .add("account_coord_app")
                    .add("+waitaof"));
        awaitLocalAndReplicaAof(connection.sync());
      }
      var registry =
          new AccountControlUiCoordination(
              () -> accountClient.connect(ByteArrayCodec.INSTANCE),
              new AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements(
                  1, 1, 5000),
              testCatalog());
      var operations = new AccountControlUiIssuanceRepository(f.dsl);
      var publicSource =
          new AccountJwtJwksTrustedSource(
              lifecycle.client,
              lifecycle.trust,
              lifecycle.desired,
              lifecycle.publication,
              f.manager);
      var actors =
          new AccountControlUiActorService(
              operations,
              f.authority,
              lifecycle.signer,
              registry,
              publicSource,
              f.fences,
              f.manager,
              Clock.systemUTC());
      var issuance =
          new AccountControlUiIssuanceService(
              f.primary,
              abuse.service(),
              operations,
              f.authority,
              f.fences,
              lifecycle.signer,
              new AccountControlUiResponseCryptography(
                  new AccountControlUiKeyring(temporary.resolve("custody")), Clock.systemUTC()),
              registry,
              actors,
              f.manager,
              Clock.systemUTC(),
              300_000L,
              AccountControlUiOwnerWorkflowPostgresIntegrationTest.CALLER);
      var environment = f.terms.captureCurrentEnvironmentBoundary();
      String compact;
      byte[] originalCompact;
      Instant originalExpiry, originalRecoveryExpiry;
      try (var peer =
              AccountControlUiOwnerWorkflowPostgresIntegrationTest.withPeer(
                  AccountControlUiOwnerWorkflowPostgresIntegrationTest.CALLER);
          var issued =
              issuance.issue(
                  f.request(AccountControlUiOwnerWorkflowPostgresIntegrationTest.OTP),
                  environment)) {
        originalCompact = issued.compactBytes();
        compact = new String(originalCompact, StandardCharsets.US_ASCII);
        originalExpiry = issued.expiresAt();
        originalRecoveryExpiry = issued.recoveryExpiresAt();
      }
      assertThat(f.challenges.findByAccountId(f.account.getId())).isEmpty();
      var originalOperation = f.tx(() -> operations.findRequest(f.request));
      var originalEnvelope = f.tx(() -> operations.envelope(originalOperation));
      // Simulate loss of the completed response: recover with the original, now-consumed OTP.
      // No new challenge or primary-auth credential is installed before the exact retry.
      try (var peer =
              AccountControlUiOwnerWorkflowPostgresIntegrationTest.withPeer(
                  AccountControlUiOwnerWorkflowPostgresIntegrationTest.CALLER);
          var recovered =
              issuance.issue(
                  f.request(AccountControlUiOwnerWorkflowPostgresIntegrationTest.OTP),
                  environment)) {
        assertThat(recovered.compactBytes()).isEqualTo(originalCompact);
        assertThat(recovered.expiresAt()).isEqualTo(originalExpiry);
        assertThat(recovered.recoveryExpiresAt()).isEqualTo(originalRecoveryExpiry);
        assertThatThrownBy(() -> issuance.issue(f.request("changed-original-otp"), environment))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Control-ui issuance idempotency conflict");
      }
      assertThat(f.challenges.findByAccountId(f.account.getId())).isEmpty();
      var recoveredOperation = f.tx(() -> operations.findRequest(f.request));
      assertThat(recoveredOperation.operationId).isEqualTo(originalOperation.operationId);
      assertThat(recoveredOperation.status).isEqualTo("COMMITTED");
      assertThat(recoveredOperation.tokenHash).isEqualTo(originalOperation.tokenHash);
      assertThat(recoveredOperation.claims).isEqualTo(originalOperation.claims);
      var recoveredEnvelope = f.tx(() -> operations.envelope(recoveredOperation));
      assertThat(recoveredEnvelope.encrypted()).isEqualTo(originalEnvelope.encrypted());
      assertThat(recoveredEnvelope.binding()).isEqualTo(originalEnvelope.binding());
      assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_issuance_operations")))
          .isEqualTo(1);
      assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes"))).isEqualTo(1);
      var actor = actors.authenticate(compact, f.tenant, environment);
      assertThat(actor.accountId()).isEqualTo(f.account.getAccountUuid());
      var snapshot = f.tx(() -> f.authority.captureInitial(f.tenant, environment));
      var binding = originalBinding(f, snapshot.sources());
      var claimed = actors.claimOriginalDraft(compact, binding, environment);
      assertThat(claimed.ordering().name()).isEqualTo("COMMIT_ORDER");
      assertOrder(actors.claimOriginalDraft(compact, binding, environment), binding);
      assertOrder(f.tx(() -> f.fences.read(binding)), binding);
      assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_issuance_operations")))
          .isEqualTo(1);
      assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes"))).isEqualTo(1);
      String tokenHash =
          AccountControlUiIssuanceRepository.hash(compact.getBytes(StandardCharsets.US_ASCII));
      var retained = f.tx(() -> operations.findToken(tokenHash));
      assertThat(retained.status).isEqualTo("COMMITTED");
      assertThat(retained.signerReceipt).isEqualTo(originalSigner.receipt());
      var active = registry.readActive(tokenHash);
      assertThat(active).isNotEmpty();
      var committed = f.tx(() -> operations.requireCommitted(operations.findToken(tokenHash)));
      var insufficientAck =
          new AccountControlUiCoordination(
              () -> accountClient.connect(ByteArrayCodec.INSTANCE),
              new AccountCoordinationPinnedConnectionProvider.AcknowledgementRequirements(
                  1, 2, 1000),
              testCatalog());
      assertThatThrownBy(() -> insufficientAck.activate(committed))
          .isInstanceOf(IllegalStateException.class);
      assertThat(registry.readActive(tokenHash)).isEqualTo(active);
      // An exact actor cannot claim an original binding whose retained Account source is changed.
      var changed = new ArrayList<>(snapshot.sources());
      var first = changed.getFirst();
      changed.set(
          0,
          new DraftAuthorizationFenceBinding.SourceEvidence(
              first.kind(),
              first.scopeId(),
              first.generation(),
              first.sourceVersion(),
              first.checkpointStream(),
              first.checkpointSequence(),
              new byte[] {99}));
      var changedBinding = originalBinding(f, changed);
      assertThatThrownBy(() -> actors.claimOriginalDraft(compact, changedBinding, environment))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Exact current authenticated initial creator required");
      assertOrder(f.tx(() -> f.fences.read(binding)), binding);

      var startSessionAction =
          new StartSessionOperatorAction(
              StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_ID,
              StartSessionOperatorAction.ACTION_FAMILY_SCHEMA_VERSION,
              new StartSessionOperatorAction.Scope(f.tenant, "control-ui-owner-proof"),
              new StartSessionOperatorAction.Target(17L, actor.accountId()),
              StartSessionOperatorAction.ExpectedVersion.ABSENT,
              new StartSessionOperatorAction.Mutation(StartSessionOperatorAction.ClientIp.absent()),
              "test-only Account operator composition");
      assertThat(actor.tenantId()).isEqualTo(f.tenant);
      Map<String, List<String>> verifiedScopedRoles =
          actors.withCurrent(
              compact,
              f.tenant,
              environment,
              current -> {
                if (!current.stored().accountId.equals(actor.accountId())
                    || !current.stored().tenantId.equals(actor.tenantId())) {
                  throw new IllegalStateException(
                      "Current Account actor differs from the authenticated operator");
                }
                return verifiedScopedRoles(
                    AccountControlUiIssuanceRepository.object(current.stored().claims),
                    actor.tenantId());
              });
      assertThat(verifiedScopedRoles)
          .containsEntry(actor.tenantId().toString(), List.of("tenantAdmin"));
      SessionContext.setContext(actor.accountId().toString(), List.of(), verifiedScopedRoles);
      net.firedevops.firemud.loggingadmin.operator.StartSessionPreAuthorizationReservationTuple
          loggingTuple;
      try {
        loggingTuple =
            net.firedevops.firemud.loggingadmin.operator
                .StartSessionPreAuthorizationReservationTuple.fromCurrentTenantAdmin(
                "start-session-" + UUID.randomUUID(), startSessionAction);
      } finally {
        SessionContext.clear();
      }
      assertThat(loggingTuple.isAuthorityDerived()).isTrue();
      assertThat(loggingTuple.actor().accountId()).isEqualTo(actor.accountId());
      var tuple =
          StartSessionPreAuthorizationReservationTuple.fromCanonicalJson(
              loggingTuple.canonicalJson());
      byte[] tupleBytes = tuple.canonicalJson().getBytes(StandardCharsets.UTF_8);
      // Controlled test-only Game Session owner-attempt binding; no GS mutation workflow runs here.
      UUID ownerAttemptId = UUID.randomUUID();
      long ownerFence = 7L;
      String loggingSchema = "start_session_" + UUID.randomUUID().toString().replace("-", "");
      var loggingDataSource =
          new DriverManagerDataSource(
              postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
      loggingDataSource.setSchema(loggingSchema);
      Flyway.configure()
          .dataSource(loggingDataSource)
          .schemas(loggingSchema)
          .defaultSchema(loggingSchema)
          .placeholders(Map.of("serviceSchema", loggingSchema))
          .locations("filesystem:" + loggingMigrations())
          .load()
          .migrate();
      var reservationFixture =
          StartSessionReservationMutationTestFixtures.forRunOwnedPostgres(postgres, loggingSchema);
      var reservationService = reservationFixture.service();
      var loggingPki =
          AccountStartSessionReservationProofPki.create(
              temporary.resolve("logging-claim-pki"), "control-ui-owner-proof");
      String approvedAccountLeaf =
          java.util.HexFormat.of()
              .formatHex(
                  java.security.MessageDigest.getInstance("SHA-256")
                      .digest(loggingPki.accountIdentity().certificate().getEncoded()));
      Path approvedLeafFile =
          temporary.resolve("account-reservation-evidence-approved-test-leaf.txt");
      Files.writeString(
          approvedLeafFile, "active=" + approvedAccountLeaf + "\n", StandardCharsets.US_ASCII);
      loggingTransport =
          mtlsLoggingTransport(
              new StartSessionReservationEvidenceGrpcService(
                  reservationService,
                  new StartSessionReservationEvidenceLeafApproval(approvedLeafFile.toString()),
                  "control-ui-owner-proof"),
              loggingPki);

      var acquisition = reservationService.acquire(loggingTuple);
      assertThat(acquisition.newlyAcquired()).isTrue();
      var claim = acquisition.claim();
      var pending = reservationService.markAuthorizationPending(claim);
      assertThat(pending.mayDispatchAccountAuthorization()).isTrue();
      assertThat(pending.snapshot().tuple().canonicalJson())
          .isEqualTo(loggingTuple.canonicalJson());
      assertThat(pending.snapshot().mutationDigest()).isEqualTo(loggingTuple.mutationDigest());
      assertThat(pending.snapshot().phase()).isEqualTo(Phase.ACCOUNT_AUTHORIZATION);
      assertThat(pending.snapshot().state()).isEqualTo(State.AUTHORIZATION_PENDING);
      ClaimEvidence claimEvidence = claim.claimEvidence();
      assertThat(claimEvidence.reservationOwnerId()).isNotEqualTo(new UUID(0L, 0L));
      assertThat(claimEvidence.currentClaimOwnerId()).isEqualTo(claimEvidence.reservationOwnerId());
      assertThat(claimEvidence.currentClaimFence()).isEqualTo(pending.snapshot().claimFence());

      ReadCurrentClaimEvidenceResponse currentClaim =
          loggingTransport
              .accountClient()
              .readCurrentClaimEvidence(
                  tuple,
                  claimEvidence.reservationOwnerId(),
                  claimEvidence.reservationClaimFence(),
                  claimEvidence.currentClaimOwnerId(),
                  claimEvidence.currentClaimFence(),
                  StartSessionReservationEvidenceClient.Purpose.ISSUE);
      assertThat(currentClaim.getControlPlaneRequestId()).isEqualTo(tuple.controlPlaneRequestId());
      assertThat(currentClaim.getPreAuthorizationTupleJson().toByteArray()).isEqualTo(tupleBytes);
      assertThat(currentClaim.getMutationDigest()).isEqualTo(tuple.mutationDigest());
      assertThat(currentClaim.getReservationOwnerId())
          .isEqualTo(claimEvidence.reservationOwnerId().toString());
      assertThat(currentClaim.getReservationClaimFence())
          .isEqualTo(claimEvidence.reservationClaimFence());
      assertThat(currentClaim.getClaimOwnerId())
          .isEqualTo(claimEvidence.currentClaimOwnerId().toString());
      assertThat(currentClaim.getClaimFence()).isEqualTo(claimEvidence.currentClaimFence());
      assertThat(currentClaim.getPurpose())
          .isEqualTo(
              StartSessionReservationEvidencePurpose
                  .START_SESSION_RESERVATION_EVIDENCE_PURPOSE_ISSUE);
      assertThat(currentClaim.getClaimExpiresAtEpochMillis())
          .isGreaterThan(currentClaim.getObservedAtEpochMillis());
      assertThat(currentClaim.getClaimExpiresAtEpochMillis())
          .isEqualTo(pending.snapshot().claimExpiresAtEpochMillis());

      ReadCurrentClaimEvidenceRequest substitutedClaim =
          currentClaimRequest(tuple, claimEvidence, claimEvidence.currentClaimFence() + 1L);
      assertThatThrownBy(
              () -> loggingTransport.receiverStub().readCurrentClaimEvidence(substitutedClaim))
          .isInstanceOf(StatusRuntimeException.class)
          .extracting(failure -> ((StatusRuntimeException) failure).getStatus().getCode())
          .isEqualTo(Status.Code.FAILED_PRECONDITION);
      var storedPending = reservationService.find(tuple.controlPlaneRequestId()).orElseThrow();
      assertThat(storedPending.tuple().canonicalJson()).isEqualTo(loggingTuple.canonicalJson());
      assertThat(storedPending.state()).isEqualTo(State.AUTHORIZATION_PENDING);

      byte[] operatorFingerprintKey = new byte[32];
      Arrays.fill(operatorFingerprintKey, (byte) 0x5a);
      var fingerprintKey =
          new AccountOperatorAuthorizationFingerprintKeyring.KeyMaterial(
              "test-operator-key", new SecretKeySpec(operatorFingerprintKey, "HmacSHA256"));
      Arrays.fill(operatorFingerprintKey, (byte) 0);
      custody("operator-response-envelope", "test-envelope-key", 53);
      var operatorRepository = new AccountStartSessionOperatorAuthorizationRepository(f.dsl);
      String gameDesignPeer = "spiffe://firemud/ns/control-ui-owner-proof/sa/game-design-service";
      String gameSessionPeer = "spiffe://firemud/ns/control-ui-owner-proof/sa/game-session-service";
      try (var operatorContext =
          operatorAuthorizationContext(
              actors,
              operations,
              f.dsl,
              loggingTransport.accountClient(),
              operatorRepository,
              () ->
                  new AccountOperatorAuthorizationFingerprintKeyring.Snapshot(
                      fingerprintKey, List.of()),
              f.terms,
              f.manager,
              temporary.resolve("custody/operator-response-envelope"))) {
        var operatorAuthorization =
            operatorContext.getBean(AccountStartSessionOperatorAuthorizationService.class);
        var accountReceiver =
            new StartSessionOperatorAuthorizationGrpcService(
                operatorAuthorization, "control-ui-owner-proof");
        try (var accountTransport =
            inProcessAccountTransport(accountReceiver, "control-ui-owner-proof")) {
          var issueRequest =
              IssueHumanOperatorAuthorizationReferenceRequest.newBuilder()
                  .setCanonicalPreAuthorizationTupleBytes(ByteString.copyFrom(tupleBytes))
                  .setControlUiJwt(compact)
                  .setReservationOwnerId(claimEvidence.reservationOwnerId().toString())
                  .setReservationClaimFence(claimEvidence.reservationClaimFence())
                  .setCurrentClaimOwnerId(claimEvidence.currentClaimOwnerId().toString())
                  .setCurrentClaimFence(claimEvidence.currentClaimFence())
                  .build();

          assertThatThrownBy(() ->
                  accountTransport
                      .gameDesign()
                      .issueHumanOperatorAuthorizationReference(issueRequest))
              .isInstanceOf(StatusRuntimeException.class)
              .extracting(failure -> ((StatusRuntimeException) failure).getStatus().getCode())
              .isEqualTo(Status.Code.PERMISSION_DENIED);
          assertThat(
                  f.tx(() ->
                      operatorRepository.findByControlPlaneRequestId(
                          tuple.controlPlaneRequestId())))
              .isEmpty();

          var issuedOperator =
              accountTransport.logging().issueHumanOperatorAuthorizationReference(issueRequest);
          assertThat(issuedOperator.getAuthenticatedLoggingWorkloadIdentity())
              .isEqualTo(AccountControlUiOwnerWorkflowPostgresIntegrationTest.CALLER);

          var staleRecoveryRequest =
              RecoverOperatorAuthorizationReferenceRequest.newBuilder()
                  .setCanonicalPreAuthorizationTupleBytes(ByteString.copyFrom(tupleBytes))
                  .setReservationOwnerId(claimEvidence.reservationOwnerId().toString())
                  .setReservationClaimFence(claimEvidence.reservationClaimFence())
                  .setCurrentClaimOwnerId(claimEvidence.currentClaimOwnerId().toString())
                  .setCurrentClaimFence(claimEvidence.currentClaimFence())
                  .build();

          assertThatThrownBy(() ->
                  accountTransport
                      .logging()
                      .recoverOperatorAuthorizationReference(staleRecoveryRequest))
              .isInstanceOf(StatusRuntimeException.class)
              .extracting(failure -> ((StatusRuntimeException) failure).getStatus().getCode())
              .isEqualTo(Status.Code.INVALID_ARGUMENT);

          long originalClaimExpiresAt = pending.snapshot().claimExpiresAtEpochMillis();
          long remainingClaimMillis = originalClaimExpiresAt - System.currentTimeMillis();
          if (remainingClaimMillis >= 0L) {
            Thread.sleep(remainingClaimMillis + 5L);
          }
          var expiredClaim =
              reservationService.expireClaim(
                  claim, Phase.ACCOUNT_AUTHORIZATION, State.AUTHORIZATION_PENDING);
          assertThat(expiredClaim.phase()).isEqualTo(Phase.ACCOUNT_AUTHORIZATION);
          assertThat(expiredClaim.state()).isEqualTo(State.AUTHORIZATION_PENDING);
          assertThat(expiredClaim.claimState()).isEqualTo(ClaimState.EXPIRED);
          assertThat(expiredClaim.reservationClaimFence())
              .isEqualTo(claimEvidence.reservationClaimFence());
          assertThat(expiredClaim.claimFence()).isEqualTo(claimEvidence.currentClaimFence() + 1L);

          var recovery =
              reservationService.acquireAuthorizationRecoveryClaim(loggingTuple).orElseThrow();
          var recoveryEvidence = recovery.claim().claimEvidence();
          assertThat(recovery.snapshot().claimPurpose())
              .isEqualTo(ClaimPurpose.AUTHORIZATION_RECOVERY);
          assertThat(recovery.snapshot().claimState()).isEqualTo(ClaimState.ACTIVE);
          assertThat(recoveryEvidence.reservationOwnerId())
              .isEqualTo(claimEvidence.reservationOwnerId());
          assertThat(recoveryEvidence.reservationClaimFence())
              .isEqualTo(claimEvidence.reservationClaimFence());
          assertThat(recoveryEvidence.currentClaimOwnerId())
              .isNotEqualTo(recoveryEvidence.reservationOwnerId());
          assertThat(recoveryEvidence.currentClaimFence())
              .isEqualTo(expiredClaim.claimFence() + 1L);

          var recoverRequest =
              RecoverOperatorAuthorizationReferenceRequest.newBuilder()
                  .setCanonicalPreAuthorizationTupleBytes(ByteString.copyFrom(tupleBytes))
                  .setReservationOwnerId(recoveryEvidence.reservationOwnerId().toString())
                  .setReservationClaimFence(recoveryEvidence.reservationClaimFence())
                  .setCurrentClaimOwnerId(recoveryEvidence.currentClaimOwnerId().toString())
                  .setCurrentClaimFence(recoveryEvidence.currentClaimFence())
                  .build();
          var recoveredOperator =
              accountTransport.logging().recoverOperatorAuthorizationReference(recoverRequest);
          assertThat(recoveredOperator.getOperatorAuthorizationReference())
              .isEqualTo(issuedOperator.getOperatorAuthorizationReference());
          assertThat(recoveredOperator.getAuthorizationReferenceFingerprint())
              .isEqualTo(issuedOperator.getAuthorizationReferenceFingerprint());
          assertThat(recoveredOperator.getExpiresAt()).isEqualTo(issuedOperator.getExpiresAt());
          assertThat(recoveredOperator.getAuthorityEvidenceBundle())
              .isEqualTo(issuedOperator.getAuthorityEvidenceBundle());
          assertThat(recoveredOperator.getBundleReference())
              .isEqualTo(issuedOperator.getBundleReference());
          assertThat(recoveredOperator.getAuthenticatedLoggingWorkloadIdentity())
              .isEqualTo(issuedOperator.getAuthenticatedLoggingWorkloadIdentity());

          var issuedBundle =
              AccountStartSessionOperatorAuthorityBundle.decode(
                  issuedOperator.getAuthorityEvidenceBundle().toByteArray());
          assertThat(issuedBundle.jsonValue()).containsEntry("issuanceKind", "human_operator");
          assertThat(issuedBundle.jsonValue().get("issuanceEvidence"))
              .isInstanceOf(java.util.Map.class);
          var humanEvidence =
              (java.util.Map<?, ?>) issuedBundle.jsonValue().get("issuanceEvidence");
          assertThat(humanEvidence.get("evidenceType")).isEqualTo("HumanAuthorityEvidence/v1");
          assertThat(humanEvidence.get("role")).isEqualTo("tenantAdmin");
          assertThat(humanEvidence.containsKey("assurance")).isFalse();

          var redeemRequest =
              RedeemOperatorAuthorizationRequest.newBuilder()
                  .setCanonicalPreAuthorizationTupleBytes(ByteString.copyFrom(tupleBytes))
                  .setOperatorAuthorizationReference(
                      issuedOperator.getOperatorAuthorizationReference())
                  .setAuthorizationReferenceFingerprint(
                      issuedOperator.getAuthorizationReferenceFingerprint())
                  .setReservationOwnerId(claimEvidence.reservationOwnerId().toString())
                  .setReservationClaimFence(claimEvidence.reservationClaimFence())
                  .setOwnerAttemptId(ownerAttemptId.toString())
                  .setOwnerFence(ownerFence)
                  .build();
          var redeemed = accountTransport.gameSession().redeemOperatorAuthorization(redeemRequest);
          assertThat(redeemed.getReplay()).isFalse();
          assertThat(redeemed.getAuthorizationReferenceFingerprint())
              .isEqualTo(issuedOperator.getAuthorizationReferenceFingerprint());
          assertThat(redeemed.getAuthorityEvidenceBundle())
              .isEqualTo(issuedOperator.getAuthorityEvidenceBundle());

          var projectionRequest =
              ReadRedeemedOperationProjectionRequest.newBuilder()
                  .setCanonicalPreAuthorizationTupleBytes(ByteString.copyFrom(tupleBytes))
                  .setAuthorizationReferenceFingerprint(
                      issuedOperator.getAuthorizationReferenceFingerprint())
                  .setReservationOwnerId(claimEvidence.reservationOwnerId().toString())
                  .setReservationClaimFence(claimEvidence.reservationClaimFence())
                  .setOwnerAttemptId(ownerAttemptId.toString())
                  .setOwnerFence(ownerFence)
                  .build();
          var projection =
              accountTransport.gameDesign().readRedeemedOperationProjection(projectionRequest);
          var exactRetry =
              accountTransport.gameDesign().readRedeemedOperationProjection(projectionRequest);

          var changedAction =
              new StartSessionOperatorAction(
                  startSessionAction.actionFamilySchemaId(),
                  startSessionAction.actionFamilySchemaVersion(),
                  startSessionAction.scope(),
                  new StartSessionOperatorAction.Target(
                      startSessionAction.target().gameTemplateId() + 1L,
                      startSessionAction.target().ownerAccountId()),
                  startSessionAction.expectedVersion(),
                  startSessionAction.mutation(),
                  "test-only changed StartSession operation");
          var changedTuple =
              StartSessionPreAuthorizationReservationTuple.createHuman(
                  tuple.controlPlaneRequestId(), tuple.actor().accountId(), changedAction);
          var wrongOperationRead =
              projectionRequest.toBuilder()
                  .setCanonicalPreAuthorizationTupleBytes(
                      ByteString.copyFrom(
                          changedTuple.canonicalJson().getBytes(StandardCharsets.UTF_8)))
                  .build();
          assertThatThrownBy(() ->
                  accountTransport.gameDesign().readRedeemedOperationProjection(wrongOperationRead))
              .isInstanceOf(StatusRuntimeException.class)
              .extracting(failure -> ((StatusRuntimeException) failure).getStatus().getCode())
              .isEqualTo(Status.Code.FAILED_PRECONDITION);

          var storedAfterDeniedRead =
              f.tx(() ->
                  operatorRepository
                      .findByControlPlaneRequestId(tuple.controlPlaneRequestId())
                      .orElseThrow());
          assertThat(storedAfterDeniedRead.status())
              .isEqualTo(AccountStartSessionOperatorAuthorizationRepository.Status.REDEEMED);
          assertThat(storedAfterDeniedRead.redemptionRedeemerWorkloadUri())
              .isEqualTo(gameSessionPeer);
          assertThat(storedAfterDeniedRead.redemptionOwnerAttemptId()).isEqualTo(ownerAttemptId);
          assertThat(storedAfterDeniedRead.redemptionOwnerFence()).isEqualTo(ownerFence);
          assertThat(storedAfterDeniedRead.redemptionAuthorityEvidenceBundle())
              .isEqualTo(issuedOperator.getAuthorityEvidenceBundle().toByteArray());

          assertThat(projection.getControlPlaneRequestId())
              .isEqualTo(tuple.controlPlaneRequestId());
          assertThat(projection.getCanonicalPreAuthorizationTupleBytes().toByteArray())
              .isEqualTo(tupleBytes);
          assertThat(projection.getMutationDigest()).isEqualTo(tuple.mutationDigest());
          assertThat(projection.getAuthorizationReferenceFingerprint())
              .isEqualTo(issuedOperator.getAuthorizationReferenceFingerprint());
          assertThat(projection.getAuthenticatedRedeemerWorkloadIdentity())
              .isEqualTo(gameSessionPeer);
          assertThat(projection.getOwnerAttemptId()).isEqualTo(ownerAttemptId.toString());
          assertThat(projection.getOwnerFence()).isEqualTo(ownerFence);
          assertThat(projection.getReferenceExpiresAt()).isEqualTo(issuedOperator.getExpiresAt());
          assertThat(projection.getIssuanceOperationId())
              .isEqualTo(redeemed.getIssuanceOperationId());
          assertThat(projection.getIssuanceFence()).isEqualTo(redeemed.getIssuanceFence());
          assertThat(projection.getBundleReference())
              .isEqualTo(issuedOperator.getBundleReference());
          assertThat(projection.getAuthorityEvidenceBundle())
              .isEqualTo(issuedOperator.getAuthorityEvidenceBundle());
          assertThat(exactRetry).isEqualTo(projection);
        }
      }
      assertCertifiedAccountSignIn(f, lifecycle, registry, operations, actors, issuance, abuse);
    }
  }

  /**
   * Reuses the complete signer/physical Redis composition above. Category publications and the
   * inbound issuer peer context are controlled fixtures, not deployed policy custody or mTLS.
   */
  private static void assertCertifiedAccountSignIn(
      AccountControlUiOwnerSourcesFixture f,
      AccountControlUiSignerFixture lifecycle,
      AccountControlUiCoordination registry,
      AccountControlUiIssuanceRepository operations,
      AccountControlUiActorService actors,
      AccountControlUiIssuanceService issuance,
      AccountCredentialAbuseCacheFixture abuse)
      throws Exception {
    String password = "test-only-certified-account-password";
    String otp = "test-only-certified-account-otp";
    var account = f.createCertifiedGlobalAccount(password);
    var policyEvidenceBeforeSecondEnrollment = freshEnrollmentPolicyEvidence(f);
    var secondCertifiedAccount =
        f.createCertifiedGlobalAccount("test-only-second-certified-account-password");
    assertThat(secondCertifiedAccount.getId()).isNotEqualTo(account.getId());
    assertThat(secondCertifiedAccount.getAccountUuid()).isNotEqualTo(account.getAccountUuid());
    assertThat(secondCertifiedAccount.getRole()).isNull();
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT count(*) AS count FROM account_tenant_membership WHERE account_id = ?",
                    secondCertifiedAccount.getId())
                .get("count", Long.class))
        .isZero();
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT count(*) AS count FROM account_platform_restriction_current_projections"
                        + " WHERE account_uuid = ?",
                    secondCertifiedAccount.getAccountUuid())
                .get("count", Long.class))
        .isEqualTo(2L);
    assertThat(freshEnrollmentPolicyEvidence(f)).isEqualTo(policyEvidenceBeforeSecondEnrollment);
    assertThat(account.getRole()).isNull();
    UUID accountId = account.getAccountUuid();
    assertThat(accountId).isNotEqualTo(f.account.getAccountUuid());
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT count(*) AS count FROM account_tenant_membership WHERE account_id = ?",
                    account.getId())
                .get("count", Long.class))
        .isZero();
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT count(*) AS count FROM account_platform_restriction_current_projections"
                        + " WHERE account_uuid = ?",
                    accountId)
                .get("count", Long.class))
        .isEqualTo(2L);
    var originalSource = f.tx(() -> f.authority.captureAccount(accountId));
    assertThat(originalSource.scopeKind()).isEqualTo(AccountControlUiAuthority.ScopeKind.ACCOUNT);
    assertThat(originalSource.globalRoles()).isEmpty();
    var originalSigner = f.tx(lifecycle.signer::captureCurrent);
    int beforeOperations = f.dsl.fetchCount(DSL.table("account_control_ui_issuance_operations"));
    int beforeEnvelopes = f.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes"));
    var passwordRequest =
        new AccountControlUiIssuanceService.AccountSignInRequest(
            UUID.randomUUID(),
            account.getEmail(),
            password,
            UUID.randomUUID(),
            new SourceContext("192.0.2.10"));
    String passwordCompact;
    abuse.awaitAdmissionWindowHeadroom();
    try (var peer =
            AccountControlUiOwnerSourcesFixture.withPeer(
                AccountControlUiOwnerSourcesFixture.CALLER);
        var issued = issuance.issueAccount(passwordRequest)) {
      passwordCompact = new String(issued.compactBytes(), StandardCharsets.US_ASCII);
    }
    var passwordOperation = f.tx(() -> operations.findRequest(passwordRequest.requestId()));
    assertThat(passwordOperation.scopeKind())
        .isEqualTo(AccountControlUiAuthority.ScopeKind.ACCOUNT);
    assertThat(passwordOperation.optionalTenantId()).isEmpty();
    assertThat(passwordOperation.accountId).isEqualTo(accountId);
    assertThat(passwordOperation.status).isEqualTo("COMMITTED");
    assertThat(passwordOperation.sources).isEqualTo(originalSource.evidence());
    assertThat(passwordOperation.signerReceipt).isEqualTo(originalSigner.receipt());
    assertThat(registry.readActive(passwordOperation.tokenHash))
        .isEqualTo(passwordOperation.activeRegistry);
    var activeRegistry =
        AccountControlUiIssuanceRepository.object(passwordOperation.activeRegistry);
    assertThat(activeRegistry)
        .containsEntry("profile", "control-ui")
        .containsEntry("type", "control-ui")
        .containsEntry("audience", "control-ui")
        .containsEntry("state", "active")
        .containsEntry("accountId", accountId.toString())
        .containsEntry("operationId", passwordOperation.operationId.toString());
    assertThat(AccountControlUiAuthority.canonical(activeRegistry))
        .isEqualTo(passwordOperation.activeRegistry);
    var claims = AccountControlUiIssuanceRepository.object(passwordOperation.claims);
    var header =
        AccountControlUiIssuanceRepository.object(
            Base64.getUrlDecoder().decode(passwordCompact.split("\\.")[0]));
    assertThat(header).containsEntry("typ", "JWT").containsEntry("alg", "RS256");
    assertThat(claims)
        .containsEntry("iss", "firemud-account-service")
        .containsEntry("aud", "control-ui")
        .containsEntry("accountId", accountId.toString())
        .containsEntry("sub", accountId.toString())
        .containsEntry("membershipVersion", Map.of())
        .containsEntry("scopedRoles", Map.of());
    var authority = (Map<?, ?>) claims.get("authorityTuple");
    assertThat(authority.get("tenantAuthorityGeneration")).isEqualTo(Map.of());
    assertThat(authority.get("membershipAuthorityGeneration")).isEqualTo(Map.of());
    assertThat(authority.get("privateRealmGrantVersions")).isEqualTo(List.of());
    assertThat(AccountControlUiIssuanceRepository.object(passwordOperation.bundle))
        .containsEntry("profile", "control-ui")
        .containsEntry(
            "scope",
            Map.of("kind", "ACCOUNT", "accountId", accountId.toString(), "tenantIds", List.of()));
    var current = actors.authenticateAccount(passwordCompact);
    assertThat(current.accountId()).isEqualTo(accountId);
    assertThat(current.issuanceOperationId()).isEqualTo(passwordOperation.operationId);
    assertThat(current.tokenHash()).isEqualTo(passwordOperation.tokenHash);
    // Actual asymmetric signature verification is exercised by authenticateAccount; altered bytes
    // and an attempted tenant consumption must not cross either verification or scope boundary.
    String altered = passwordCompact.substring(0, passwordCompact.lastIndexOf('.') + 1) + "AA";
    assertThatThrownBy(() -> actors.authenticateAccount(altered))
        .isExactlyInstanceOf(AccountAsymmetricJwtVerifier.VerificationException.class);
    var environment = f.terms.captureCurrentEnvironmentBoundary();
    assertThatThrownBy(() -> actors.authenticate(passwordCompact, f.tenant, environment))
        .isExactlyInstanceOf(IllegalStateException.class);
    byte[] callbackSource =
        actors.withCurrentAccount(
            passwordCompact,
            actor -> {
              assertThat(
                      org.springframework.transaction.support.TransactionSynchronizationManager
                          .isActualTransactionActive())
                  .isTrue();
              assertThat(actor.accountId()).isEqualTo(accountId);
              return f.authority.captureAccount(actor.accountId()).evidence();
            });
    assertThat(callbackSource).isEqualTo(originalSource.evidence());
    // A mutation through the real Account owner shares the consumer transaction and rolls back
    // together with its generation, source, fence and outbox effects when the callback fails.
    assertThatThrownBy(() ->
            actors.withCurrentAccount(
                passwordCompact,
                actor -> {
                  var mutation = f.accounts.findByAccountUuid(actor.accountId()).orElseThrow();
                  mutation.setRole("admin");
                  f.accounts.save(mutation);
                  throw new IllegalStateException("test-only Account callback rollback");
                }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("test-only Account callback rollback");
    assertThat(f.accounts.findById(account.getId()).orElseThrow().getRole()).isNull();
    assertThat(f.tx(() -> f.authority.captureAccount(accountId)).evidence())
        .isEqualTo(originalSource.evidence());
    assertThat(actors.authenticateAccount(passwordCompact).accountId()).isEqualTo(accountId);

    f.installGlobalOtp(account, otp);
    var otpRequest =
        new AccountControlUiIssuanceService.AccountSignInRequest(
            UUID.randomUUID(),
            account.getEmail(),
            otp,
            UUID.randomUUID(),
            new SourceContext("192.0.2.10"));
    byte[] originalCompact;
    Instant expiry, recoveryExpiry;
    abuse.awaitAdmissionWindowHeadroom();
    try (var peer =
            AccountControlUiOwnerSourcesFixture.withPeer(
                AccountControlUiOwnerSourcesFixture.CALLER);
        var issued = issuance.issueAccount(otpRequest)) {
      originalCompact = issued.compactBytes();
      expiry = issued.expiresAt();
      recoveryExpiry = issued.recoveryExpiresAt();
    }
    assertThat(f.challenges.findByAccountId(account.getId())).isEmpty();
    var otpOperation = f.tx(() -> operations.findRequest(otpRequest.requestId()));
    var envelope = f.tx(() -> operations.envelope(otpOperation));
    try (var peer =
            AccountControlUiOwnerSourcesFixture.withPeer(
                AccountControlUiOwnerSourcesFixture.CALLER);
        var retry =
            issuance.issueAccount(
                new AccountControlUiIssuanceService.AccountSignInRequest(
                    otpRequest.requestId(),
                    otpRequest.email(),
                    otpRequest.secret(),
                    otpRequest.callerContextId(),
                    new SourceContext("198.51.100.20")))) {
      assertThat(retry.compactBytes()).isEqualTo(originalCompact);
      assertThat(retry.expiresAt()).isEqualTo(expiry);
      assertThat(retry.recoveryExpiresAt()).isEqualTo(recoveryExpiry);
      assertThat(f.tx(() -> operations.countReplayFailures(otpOperation))).isZero();
      assertThatThrownBy(() ->
              issuance.issueAccount(
                  new AccountControlUiIssuanceService.AccountSignInRequest(
                      otpRequest.requestId(),
                      account.getEmail(),
                      "changed-secret",
                      otpRequest.callerContextId(),
                      new SourceContext("192.0.2.10"))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Control-ui issuance idempotency conflict");
      assertThat(f.<Integer>tx(() -> operations.countReplayFailures(otpOperation))).isEqualTo(1);
      assertThatThrownBy(() ->
              issuance.issueAccount(
                  new AccountControlUiIssuanceService.AccountSignInRequest(
                      otpRequest.requestId(),
                      "changed@example.test",
                      otp,
                      otpRequest.callerContextId(),
                      new SourceContext("192.0.2.10"))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Control-ui issuance idempotency conflict");
      assertThat(f.<Integer>tx(() -> operations.countReplayFailures(otpOperation))).isEqualTo(2);
      assertThatThrownBy(() ->
              issuance.issueAccount(
                  new AccountControlUiIssuanceService.AccountSignInRequest(
                      otpRequest.requestId(),
                      account.getEmail(),
                      otp,
                      UUID.randomUUID(),
                      new SourceContext("192.0.2.10"))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Control-ui issuance idempotency conflict");
      assertThat(f.<Integer>tx(() -> operations.countReplayFailures(otpOperation))).isEqualTo(2);
      assertThatThrownBy(() ->
              issuance.issue(
                  new AccountControlUiIssuanceService.Request(
                      otpRequest.requestId(),
                      account.getEmail(),
                      otp,
                      f.tenant,
                      otpRequest.callerContextId()),
                  environment))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Control-ui issuance idempotency conflict");
      // Only the two credential-bearing mismatches above count. Foreign context and scope
      // conflicts cannot consume the original request's budget or its already-consumed OTP.
      assertThat(f.<Integer>tx(() -> operations.countReplayFailures(otpOperation))).isEqualTo(2);
      for (int failure = 3; failure <= 4; failure++) {
        assertThatThrownBy(() ->
                issuance.issueAccount(
                    new AccountControlUiIssuanceService.AccountSignInRequest(
                        otpRequest.requestId(),
                        account.getEmail(),
                        "wrong-replay-secret",
                        otpRequest.callerContextId(),
                        new SourceContext("192.0.2.10"))))
            .isInstanceOf(AccountControlUiIssuanceService.IdempotencyConflictException.class);
      }
      try (var afterFailures = issuance.issueAccount(otpRequest)) {
        assertThat(afterFailures.compactBytes()).isEqualTo(originalCompact);
        assertThat(afterFailures.expiresAt()).isEqualTo(expiry);
        assertThat(afterFailures.recoveryExpiresAt()).isEqualTo(recoveryExpiry);
      }
      assertThat(f.<Integer>tx(() -> operations.countReplayFailures(otpOperation))).isEqualTo(4);
      assertThatThrownBy(() ->
              issuance.issueAccount(
                  new AccountControlUiIssuanceService.AccountSignInRequest(
                      otpRequest.requestId(),
                      account.getEmail(),
                      "fifth-wrong-secret",
                      otpRequest.callerContextId(),
                      new SourceContext("198.51.100.20"))))
          .isInstanceOf(AccountControlUiIssuanceService.IdempotencyConflictException.class);
      assertThatThrownBy(() ->
              issuance.issueAccount(
                  new AccountControlUiIssuanceService.AccountSignInRequest(
                      otpRequest.requestId(),
                      otpRequest.email(),
                      otpRequest.secret(),
                      otpRequest.callerContextId(),
                      new SourceContext("203.0.113.30"))))
          .isInstanceOf(AccountControlUiIssuanceService.IdempotencyConflictException.class);
      assertThat(f.<Integer>tx(() -> operations.countReplayFailures(otpOperation))).isEqualTo(5);
    }
    assertThat(f.challenges.findByAccountId(account.getId())).isEmpty();
    var retryOperation = f.tx(() -> operations.findRequest(otpRequest.requestId()));
    assertThat(retryOperation.operationId).isEqualTo(otpOperation.operationId);
    assertThat(retryOperation.jti).isEqualTo(otpOperation.jti);
    assertThat(retryOperation.claims).isEqualTo(otpOperation.claims);
    assertThat(retryOperation.bundle).isEqualTo(otpOperation.bundle);
    assertThat(retryOperation.sources).isEqualTo(otpOperation.sources);
    assertThat(retryOperation.signerReceipt).isEqualTo(otpOperation.signerReceipt);
    assertThat(retryOperation.activeRegistry).isEqualTo(otpOperation.activeRegistry);
    assertThat(registry.readActive(retryOperation.tokenHash))
        .isEqualTo(retryOperation.activeRegistry);
    var retryEnvelope = f.tx(() -> operations.envelope(retryOperation));
    assertThat(retryEnvelope.encrypted()).isEqualTo(envelope.encrypted());
    assertThat(retryEnvelope.binding()).isEqualTo(envelope.binding());
    assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_issuance_operations")))
        .isEqualTo(beforeOperations + 2);
    assertThat(f.dsl.fetchCount(DSL.table("account_control_ui_response_envelopes")))
        .isEqualTo(beforeEnvelopes + 2);
    String otpCompact = new String(originalCompact, StandardCharsets.US_ASCII);
    assertThat(actors.authenticateAccount(otpCompact).accountId()).isEqualTo(accountId);
    try (var peer =
        AccountControlUiOwnerSourcesFixture.withPeer(
            "spiffe://firemud/ns/control-ui-owner-proof/sa/game-design-service")) {
      assertThatThrownBy(() -> issuance.issueAccount(otpRequest))
          .isExactlyInstanceOf(IllegalStateException.class);
    }
    var generations = new AccountAuthorityGenerationRepository(f.dsl);
    var beforeMutation = f.tx(() -> generations.read(AuthorityScope.account(accountId)));
    f.tx(() -> {
      var mutation = f.accounts.findById(account.getId()).orElseThrow();
      mutation.setRole("admin");
      return f.accounts.save(mutation);
    });
    // A generic scalar-role mutation advances the retained owner history, but it is not a
    // receipt-bearing operation or canonical global-role authority. Current-source use must deny.
    var advanced = f.tx(() -> generations.read(AuthorityScope.account(accountId)));
    assertThat(advanced.generation()).isGreaterThan(beforeMutation.generation());
    assertThat(advanced.sourceVersion()).isGreaterThan(beforeMutation.sourceVersion());
    assertThat(advanced.issuanceFence().value())
        .isGreaterThan(beforeMutation.issuanceFence().value());
    assertThat(advanced.issuanceFence().sourceVersion())
        .isGreaterThan(beforeMutation.issuanceFence().sourceVersion());
    var outbox = new AccountAuthorityOutboxRepository(f.dsl);
    var stream = "account:auth-authority:v1:account/" + accountId;
    var checkpoint = f.tx(() -> outbox.readCheckpoint(stream).orElseThrow());
    var event = f.tx(() -> outbox.findEvent(stream, checkpoint.outboxSequence()).orElseThrow());
    var verified =
        (AccountAuthoritySourceEventV1Codec.AccountEvent)
            AccountAuthoritySourceEventV1Codec.verify(
                new String(event.payload(), StandardCharsets.UTF_8));
    assertThat(verified.accountState().globalRole()).isEqualTo("admin");
    assertThat(verified.mutationKinds()).containsExactly("GLOBAL_ROLE_CHANGED");
    assertThat(verified.accountAuthorityGeneration())
        .isEqualTo(Long.toString(advanced.generation()));
    assertThat(verified.sourceVersion()).isEqualTo(Long.toString(advanced.sourceVersion()));
    assertThat(verified.issuanceFence()).isEqualTo(Long.toString(advanced.issuanceFence().value()));
    assertThat(verified.issuanceFenceSourceVersion())
        .isEqualTo(Long.toString(advanced.issuanceFence().sourceVersion()));
    assertThat(checkpoint.sourceEventId()).isEqualTo(event.eventId());
    assertThat(checkpoint.sourceEventDigest()).isEqualTo(event.eventDigest());
    assertThatThrownBy(() -> f.tx(() -> f.authority.captureAccount(accountId)))
        .isExactlyInstanceOf(SourceEvidenceUnavailableException.class);
    for (String compact : List.of(passwordCompact, otpCompact)) {
      var invoked = new java.util.concurrent.atomic.AtomicBoolean();
      assertThatThrownBy(() ->
              actors.withCurrentAccount(
                  compact,
                  actor -> {
                    invoked.set(true);
                    return actor.accountId();
                  }))
          .isExactlyInstanceOf(SourceEvidenceUnavailableException.class);
      assertThat(invoked).isFalse();
    }
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT count(*) AS count FROM account_tenant_membership WHERE account_id = ?",
                    account.getId())
                .get("count", Long.class))
        .isZero();
  }

  private static List<String> freshEnrollmentPolicyEvidence(
      AccountControlUiOwnerSourcesFixture fixture) {
    var publications =
        fixture
            .dsl
            .fetch(
                "SELECT category, revision::text AS revision, publication_id::text AS"
                    + " publication_id, policy_id::text AS policy_id, closure_id::text AS"
                    + " closure_id, policy_rule, closure_rule, source_identity, source_root,"
                    + " publication_digest, encode(publication_bytes, 'hex') AS"
                    + " publication_bytes_hex FROM account_fresh_enrollment_policy_publications"
                    + " ORDER BY category, revision")
            .stream()
            .map(record -> Arrays.toString(record.intoArray()))
            .toList();
    var current =
        fixture
            .dsl
            .fetch(
                "SELECT category, publication_id::text AS publication_id, revision::text AS"
                    + " revision FROM account_fresh_enrollment_policy_current ORDER BY category")
            .stream()
            .map(record -> Arrays.toString(record.intoArray()))
            .toList();
    return List.of(publications.toString(), current.toString());
  }

  private AnnotationConfigApplicationContext operatorAuthorizationContext(
      AccountControlUiActorService actors,
      AccountControlUiIssuanceRepository issuanceOperations,
      DSLContext accountDsl,
      StartSessionReservationEvidenceClient reservationEvidence,
      AccountStartSessionOperatorAuthorizationRepository repository,
      OwnerKeySource ownerKeySource,
      AccountHostedTermsService hostedTerms,
      PlatformTransactionManager transactions,
      Path operatorEnvelopeMount) {
    var context = new AnnotationConfigApplicationContext();
    context.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "positive-owner-test-operator-authorization",
                Map.of(
                    "firemud.account.start-session-operator-authorization.enabled",
                    "true",
                    "firemud.grpc.workload-namespace",
                    "control-ui-owner-proof",
                    "firemud.account.start-session-operator-authorization.fingerprint-post-expiry-retention",
                    "PT2M",
                    "firemud.account.start-session-operator-authorization.response-envelope.keyring-path",
                    operatorEnvelopeMount.toAbsolutePath().toString(),
                    "firemud.account.start-session-operator-authorization.reference-lifetime",
                    "PT5M",
                    "firemud.account.start-session-operator-authorization.response-recovery-window",
                    "PT1M")));
    context.registerBean(AccountControlUiActorService.class, () -> actors);
    context.registerBean(AccountControlUiIssuanceRepository.class, () -> issuanceOperations);
    context.registerBean(DSLContext.class, () -> accountDsl);
    context.registerBean(StartSessionReservationEvidenceClient.class, () -> reservationEvidence);
    context.registerBean(
        AccountStartSessionOperatorAuthorizationRepository.class, () -> repository);
    context.registerBean(OwnerKeySource.class, () -> ownerKeySource);
    context.registerBean(AccountHostedTermsService.class, () -> hostedTerms);
    context.registerBean(PlatformTransactionManager.class, () -> transactions);
    context.register(AccountStartSessionOperatorAuthorizationConfiguration.class);
    context.refresh();
    return context;
  }

  private static DraftAuthorizationFenceBinding originalBinding(
      AccountControlUiOwnerSourcesFixture f,
      List<DraftAuthorizationFenceBinding.SourceEvidence> sources) {
    var complete =
        DraftCommitBinding.create(
            new DraftCommitBinding.TargetProof(
                f.tenant,
                UUID.randomUUID(),
                1,
                "test-game-key",
                2,
                "test-game-key",
                "NEW_GAME_ROW"),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "test-only-base",
            List.of(
                new DraftCommitBinding.RevisionPayload(
                    "0",
                    UUID.randomUUID(),
                    DraftCommitBinding.Owner.WORLD_MANAGEMENT,
                    "test-only-world-input")),
            List.of(
                new DraftCommitBinding.AffectedUnit(
                    DraftCommitBinding.Owner.WORLD_MANAGEMENT,
                    "region",
                    "region-1",
                    "aggregate",
                    "region-1",
                    "0")));
    return new DraftAuthorizationFenceBinding(
        UUID.randomUUID(),
        complete.requestId(),
        complete.commitId(),
        UUID.randomUUID(),
        f.account.getAccountUuid(),
        f.tenant,
        complete.target().canonicalVersionId(),
        complete.baseCommitId(),
        "0",
        complete.canonicalBytes(),
        complete.canonicalBytes(),
        complete.digest(),
        sources);
  }

  private static Map<String, List<String>> verifiedScopedRoles(
      Map<String, Object> currentClaims, UUID tenantId) {
    Object rawRoles = currentClaims.get("scopedRoles");
    Map<String, List<String>> exactRoles = Map.of(tenantId.toString(), List.of("tenantAdmin"));
    if (!(rawRoles instanceof Map<?, ?> roles) || !roles.equals(exactRoles)) {
      throw new IllegalStateException("Exact current tenant-admin Account role evidence required");
    }
    return exactRoles;
  }

  private static ReadCurrentClaimEvidenceRequest currentClaimRequest(
      StartSessionPreAuthorizationReservationTuple tuple,
      ClaimEvidence claim,
      long observedClaimFence) {
    return ReadCurrentClaimEvidenceRequest.newBuilder()
        .setControlPlaneRequestId(tuple.controlPlaneRequestId())
        .setPreAuthorizationTupleJson(
            ByteString.copyFrom(tuple.canonicalJson(), StandardCharsets.UTF_8))
        .setReservationOwnerId(claim.reservationOwnerId().toString())
        .setReservationClaimFence(claim.reservationClaimFence())
        .setClaimOwnerId(claim.currentClaimOwnerId().toString())
        .setClaimFence(observedClaimFence)
        .setPurpose(
            StartSessionReservationEvidencePurpose.START_SESSION_RESERVATION_EVIDENCE_PURPOSE_ISSUE)
        .build();
  }

  private static Path loggingMigrations() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null) {
      Path migrations =
          current.resolve("services/logging-admin-service/src/main/resources/db/migration");
      if (Files.isDirectory(migrations)) {
        return migrations;
      }
      current = current.getParent();
    }
    throw new IllegalStateException("Exact Logging/Admin migration directory is required");
  }

  /**
   * Controlled Logging socket uses certificate-derived Account identity and actual approved leaf.
   */
  private static MtlsLoggingTransport mtlsLoggingTransport(
      StartSessionReservationEvidenceGrpcService receiver,
      AccountStartSessionReservationProofPki pki)
      throws Exception {
    var identity = pki.server("logging");
    Server server =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(identity.privateKey(), identity.certificate()))
                    .trustManager(pki.caCertificate())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build())
            .addService(ServerInterceptors.intercept(receiver, new GrpcPeerIdentityInterceptor()))
            .build()
            .start();
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setLoggingAdminService("localhost:" + server.getPort());
    var tls = pki.clientProperties();
    var factory = new GrpcChannelFactory();
    ManagedChannel receiverChannel =
        factory.buildChannel(endpoints.getLoggingAdminService(), 6565, tls, true);
    var accountClient =
        new StartSessionReservationEvidenceClient(
            endpoints, tls, factory, "control-ui-owner-proof");
    try {
      ReflectionTestUtils.invokeMethod(accountClient, "init");
      String loggingUri = "spiffe://firemud/ns/control-ui-owner-proof/sa/logging-admin-service";
      return new MtlsLoggingTransport(
          server,
          receiverChannel,
          accountClient,
          StartSessionReservationEvidenceServiceGrpc.newBlockingStub(receiverChannel)
              .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(loggingUri))
              .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(loggingUri)));
    } catch (RuntimeException | Error failure) {
      accountClient.close();
      receiverChannel.shutdownNow();
      try {
        assertThat(receiverChannel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        failure.addSuppressed(interrupted);
      } catch (AssertionError cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      } finally {
        server.shutdownNow();
      }
      throw failure;
    }
  }

  private static InProcessAccountTransport inProcessAccountTransport(
      StartSessionOperatorAuthorizationGrpcService receiver, String namespace) throws Exception {
    return new InProcessAccountTransport(
        inProcessAccountEndpoint(
            receiver, "spiffe://firemud/ns/" + namespace + "/sa/logging-admin-service"),
        inProcessAccountEndpoint(
            receiver, "spiffe://firemud/ns/" + namespace + "/sa/game-session-service"),
        inProcessAccountEndpoint(
            receiver, "spiffe://firemud/ns/" + namespace + "/sa/game-design-service"));
  }

  private static InProcessAccountEndpoint inProcessAccountEndpoint(
      StartSessionOperatorAuthorizationGrpcService receiver, String peerUri) throws Exception {
    String serverName = InProcessServerBuilder.generateName();
    var peer = GrpcPeerIdentity.parseUri(peerUri).orElseThrow();
    Server server =
        InProcessServerBuilder.forName(serverName)
            .directExecutor()
            .addService(
                ServerInterceptors.intercept(
                    receiver,
                    new ServerInterceptor() {
                      @Override
                      public <RequestT, ResponseT> ServerCall.Listener<RequestT> interceptCall(
                          ServerCall<RequestT, ResponseT> call,
                          Metadata headers,
                          ServerCallHandler<RequestT, ResponseT> next) {
                        Context peerContext =
                            Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
                        return Contexts.interceptCall(peerContext, call, headers, next);
                      }
                    }))
            .build()
            .start();
    ManagedChannel channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    return new InProcessAccountEndpoint(
        server, channel, StartSessionOperatorAuthorizationServiceGrpc.newBlockingStub(channel));
  }

  /**
   * Test-only peer-context composition. Each server injects one fixed expected workload identity;
   * this deliberately proves receiver authorization only, not transport TLS or mTLS.
   */
  private static final class InProcessAccountTransport implements AutoCloseable {
    private final InProcessAccountEndpoint logging;
    private final InProcessAccountEndpoint gameSession;
    private final InProcessAccountEndpoint gameDesign;

    private InProcessAccountTransport(
        InProcessAccountEndpoint logging,
        InProcessAccountEndpoint gameSession,
        InProcessAccountEndpoint gameDesign) {
      this.logging = logging;
      this.gameSession = gameSession;
      this.gameDesign = gameDesign;
    }

    private StartSessionOperatorAuthorizationServiceGrpc
            .StartSessionOperatorAuthorizationServiceBlockingStub
        logging() {
      return logging.stub();
    }

    private StartSessionOperatorAuthorizationServiceGrpc
            .StartSessionOperatorAuthorizationServiceBlockingStub
        gameSession() {
      return gameSession.stub();
    }

    private StartSessionOperatorAuthorizationServiceGrpc
            .StartSessionOperatorAuthorizationServiceBlockingStub
        gameDesign() {
      return gameDesign.stub();
    }

    @Override
    public void close() throws InterruptedException {
      try {
        logging.close();
      } finally {
        try {
          gameSession.close();
        } finally {
          gameDesign.close();
        }
      }
    }
  }

  private static final class InProcessAccountEndpoint implements AutoCloseable {
    private final Server server;
    private final ManagedChannel channel;
    private final StartSessionOperatorAuthorizationServiceGrpc
            .StartSessionOperatorAuthorizationServiceBlockingStub
        stub;

    private InProcessAccountEndpoint(
        Server server,
        ManagedChannel channel,
        StartSessionOperatorAuthorizationServiceGrpc
                .StartSessionOperatorAuthorizationServiceBlockingStub
            stub) {
      this.server = server;
      this.channel = channel;
      this.stub = stub;
    }

    private StartSessionOperatorAuthorizationServiceGrpc
            .StartSessionOperatorAuthorizationServiceBlockingStub
        stub() {
      return stub;
    }

    @Override
    public void close() throws InterruptedException {
      channel.shutdownNow();
      try {
        assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      } finally {
        server.shutdownNow();
      }
    }
  }

  /**
   * Controlled Logging socket composition with actual workload certificates and leaf approval.
   * Account's separate inbound owner transport remains explicitly controlled.
   */
  private static final class MtlsLoggingTransport implements AutoCloseable {
    private final Server server;
    private final ManagedChannel receiverChannel;
    private final StartSessionReservationEvidenceClient accountClient;
    private final StartSessionReservationEvidenceServiceGrpc
            .StartSessionReservationEvidenceServiceBlockingStub
        receiverStub;

    private MtlsLoggingTransport(
        Server server,
        ManagedChannel receiverChannel,
        StartSessionReservationEvidenceClient accountClient,
        StartSessionReservationEvidenceServiceGrpc
                .StartSessionReservationEvidenceServiceBlockingStub
            receiverStub) {
      this.server = server;
      this.receiverChannel = receiverChannel;
      this.accountClient = accountClient;
      this.receiverStub = receiverStub;
    }

    private StartSessionReservationEvidenceClient accountClient() {
      return accountClient;
    }

    private StartSessionReservationEvidenceServiceGrpc
            .StartSessionReservationEvidenceServiceBlockingStub
        receiverStub() {
      return receiverStub;
    }

    @Override
    public void close() throws Exception {
      accountClient.close();
      receiverChannel.shutdownNow();
      try {
        assertThat(receiverChannel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      } finally {
        server.shutdownNow();
      }
    }
  }

  private static RedisClient redisClient(boolean application) {
    var uri = RedisURI.Builder.redis(redis.getHost(), redis.getMappedPort(6379));
    if (application) uri.withAuthentication("account_coord_app", PASSWORD);
    var result = RedisClient.create(uri.build());
    result.setOptions(ClientOptions.builder().autoReconnect(false).build());
    return result;
  }

  private static RedisScriptCatalog testCatalog() {
    return RedisScriptCatalog.fromContributions(
        List.of(
            new RedisScriptContribution() {
              @Override
              public String ownerId() {
                return "account-service";
              }

              @Override
              public Collection<RedisScriptDescriptor> descriptors() {
                return List.of(AccountControlUiRegistryContract.descriptor());
              }
            }));
  }

  private void custody(String purpose, String id, int value) throws Exception {
    byte[] key = new byte[32];
    java.util.Arrays.fill(key, (byte) value);
    var directory = Files.createDirectories(temporary.resolve("custody").resolve(purpose));
    Files.writeString(
        directory.resolve("keyring"),
        "firemud-account-response-envelope-keyring-v1\nactive "
            + id
            + " "
            + Base64.getUrlEncoder().withoutPadding().encodeToString(key)
            + "\n");
  }

  private static void assertOrder(
      net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository
              .FenceSnapshot
          observed,
      DraftAuthorizationFenceBinding binding) {
    assertThat(observed.ordering().name()).isEqualTo("COMMIT_ORDER");
    assertThat(observed.binding()).isEqualTo(binding.canonicalBytes());
    assertThat(observed.orderedAt()).isNotNull();
  }

  private static final class RedisFixture implements AutoCloseable {
    final RedisClient admin = redisClient(false), account = redisClient(true);

    @Override
    public void close() {
      account.shutdown();
      admin.shutdown();
    }
  }

  private static void awaitLocalAndReplicaAof(
      io.lettuce.core.api.sync.RedisCommands<byte[], byte[]> commands) throws InterruptedException {
    byte[] probeKey =
        ("test-only:positive-account-coordination-aof-probe:" + UUID.randomUUID())
            .getBytes(StandardCharsets.US_ASCII);
    commands.set(probeKey, "test-only-replication-probe".getBytes(StandardCharsets.US_ASCII));
    long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
    while (System.nanoTime() < deadline) {
      List<Object> counts =
          commands.dispatch(
              TestWaitAof.INSTANCE,
              new io.lettuce.core.output.ArrayOutput<>(ByteArrayCodec.INSTANCE),
              new io.lettuce.core.protocol.CommandArgs<>(ByteArrayCodec.INSTANCE)
                  .add(1)
                  .add(1)
                  .add(500));
      if (counts != null
          && counts.size() == 2
          && counts.get(0) instanceof Long local
          && counts.get(1) instanceof Long replicas
          && local >= 1
          && replicas >= 1) {
        return;
      }
      Thread.sleep(50);
    }
    throw new IllegalStateException("Test Coordination Redis replica did not acknowledge AOF");
  }

  private enum TestWaitAof implements io.lettuce.core.protocol.ProtocolKeyword {
    INSTANCE;

    @Override
    public byte[] getBytes() {
      return "WAITAOF".getBytes(StandardCharsets.US_ASCII);
    }
  }

  private enum TestAclCommand implements io.lettuce.core.protocol.ProtocolKeyword {
    INSTANCE;

    @Override
    public byte[] getBytes() {
      return "ACL".getBytes(StandardCharsets.US_ASCII);
    }
  }
}
