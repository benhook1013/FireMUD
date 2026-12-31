package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import io.lettuce.core.AclSetuserArgs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.protocol.CommandKeyword;
import io.lettuce.core.protocol.CommandType;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.command.CommandIntake.Admission;
import net.firedevops.firemud.common.command.CommandTransitions.EndReason;
import net.firedevops.firemud.common.command.CommandTransitions.State;
import net.firedevops.firemud.common.command.RegionCommandExamples;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Candidate;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Target;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.dto.InitialGameplayLoginAttemptCoordinates;
import net.firedevops.firemud.gamesession.region.CommandHistory;
import net.firedevops.firemud.gamesession.region.PostgresRegionCommands;
import net.firedevops.firemud.gamesession.region.RegionCommands;
import net.firedevops.firemud.gamesession.region.RegionIntake;
import net.firedevops.firemud.gamesession.region.RegionLeases;
import net.firedevops.firemud.gamesession.security.CanonicalGameplayAdmissionDecisionReadWorkloadGuard;
import net.firedevops.firemud.gamesession.security.CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountInitialBarrierRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountMemberRepairRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewCandidateRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionBindingBridgeRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayAdmissionDecisionReadGrpcService;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService;
import net.firedevops.firemud.gamesession.v1.CommandHolder;
import net.firedevops.firemud.gamesession.v1.CommandRegion;
import net.firedevops.firemud.gamesession.v1.CommandTurn;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.MoveAnswer;
import net.firedevops.firemud.worldmanagement.v1.MoveBatchAnswers;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.DefaultExecuteListener;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;

/**
 * Test-only access to the package-private final coordinator. Every GS physical owner uses one
 * run-owned Redis role/database. Actual owners mint the candidate, member/issuer acknowledgements,
 * region grant, final CAS and SQL receipt. PKI, upstream World/Entity responses, initial response
 * delivery, signer custody, issuer checkpoint and incarnation observation remain controlled inputs.
 * The actual original region owner/private grant stays live across recreated coordinator calls.
 */
@SuppressWarnings("resource")
public final class CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture
    implements AutoCloseable {
  private static final Clock CLOCK = Clock.systemUTC();
  private static final String SECOND_ADMISSION_SEED = "after-quota-recovery";
  private static final int TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS = 128;
  private static final long TEST_CAPACITY_EVIDENCE_BYTES_PER_RECORD = 1_048_576L;
  private final GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);
  private final String namespace;
  private final AtomicInteger finalReadCalls = new AtomicInteger();
  private final Set<UUID> requestIds = ConcurrentHashMap.newKeySet();
  private final Object secondAdmissionMonitor = new Object();
  private boolean secondAdmissionClaimed;
  private RedisClient administrator;
  private StatefulRedisConnection<byte[], byte[]> administration;
  private RedisClient coordination;
  private RedisURI coordinationUri;
  private RedisStandaloneConfiguration schedulerRedis;
  private OrdinaryGameplayRegionCustody restartedCustody;
  private RegionLeases.Lease schedulerLease;
  private CanonicalGameplayAdmissionAbortCompositionFixture binding;
  private CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources sources;
  private CanonicalGameplayTenantGameplayTagRepository tags;
  private volatile RedisScriptCatalog scripts;
  private CanonicalGameplayControlledInitialObservationFixture attestor;
  private CanonicalGameplayAccountInitialBarrierInitializerRepository initialRepository;
  private CanonicalGameplayRegionLeaseOwner regionLeases;
  private CanonicalGameplayRegionBindingBridgeOwner region;
  private CanonicalGameplayRegionLeaseOwner.Installation regionInstallation;
  private CanonicalGameplayOriginalNewCandidateRedisOwner.Installation candidateInstallation;
  private CanonicalGameplayAdmissionDecision decision;
  private CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult lastResult;
  private String initialBarrierKey;
  private Server server;
  private volatile boolean originReceivingEnabled;
  private volatile long sessionDurationMillis = 120_000L;
  private volatile ConnectedAdmissions connected = java.util.Set::of;

  public static CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture open(
      DriverManagerDataSource accountDataSource,
      Candidate candidate,
      CanonicalGameplayLoginResult initialLogin,
      Path directory,
      String namespace)
      throws Exception {
    var fixture = new CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture(namespace);
    try {
      fixture.prepare(accountDataSource, candidate, initialLogin, directory);
      return fixture;
    } catch (Exception | Error failure) {
      try {
        fixture.close();
      } catch (Exception cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture(String namespace) {
    this.namespace = namespace;
  }

  private void prepare(
      DriverManagerDataSource accountDataSource,
      Candidate candidate,
      CanonicalGameplayLoginResult initialLogin,
      Path directory)
      throws Exception {
    redis.start();
    administrator = RedisClient.create(RedisURI.create(redis.getHost(), redis.getMappedPort(6379)));
    administration = administrator.connect(ByteArrayCodec.INSTANCE);
    String password = UUID.randomUUID().toString();
    schedulerRedis = new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379));
    schedulerRedis.setUsername("gamesession_coord_app");
    schedulerRedis.setPassword(password);
    administration
        .sync()
        .aclSetuser(
            "gamesession_coord_app",
            new AclSetuserArgs()
                .reset()
                .on()
                .addPassword(password)
                .keyPattern("session:game:*")
                .keyPattern("tick:*")
                .keyPattern("tick-executor-lease:*")
                .addCommand(CommandType.HELLO)
                .addCommand(CommandType.PING)
                .addCommand(CommandType.CLIENT, CommandKeyword.SETINFO)
                .addCommand(CommandType.ACL, CommandKeyword.WHOAMI)
                .addCommand(CommandType.SCRIPT, CommandKeyword.LOAD)
                .addCommand(CommandType.EVALSHA)
                .addCommand(CommandType.EVALSHA_RO)
                .addCommand(CommandType.DEL)
                .addCommand(CommandType.SREM)
                .addCommand(CommandType.TYPE)
                .addCommand(CommandType.PTTL)
                .addCommand(CommandType.GET)
                .addCommand(CommandType.SET)
                .addCommand(CommandType.SADD)
                .addCommand(CommandType.SISMEMBER)
                .addCommand(CommandType.HGET)
                .addCommand(CommandType.HGETALL)
                .addCommand(CommandType.HSET)
                .addCommand(CommandType.HLEN)
                .addCommand(CommandType.HDEL)
                .addCommand(CommandType.PEXPIRE)
                .addCommand(CommandType.TIME));
    coordinationUri =
        RedisURI.Builder.redis(redis.getHost(), redis.getMappedPort(6379))
            .withAuthentication("gamesession_coord_app", password)
            .build();
    coordination = PinnedRedisClient.create(coordinationUri);
    coordination.setOptions(ClientOptions.builder().autoReconnect(false).build());
    binding =
        new CanonicalGameplayAdmissionAbortCompositionFixture(
            accountDataSource, candidate, coordination, namespace);
    tags = new CanonicalGameplayTenantGameplayTagRepository(binding.dsl(), namespace, 1);
    scripts =
        RedisScriptCatalog.fromContributions(
            List.of(
                new CanonicalGameplayAccountInitialBarrierRedisScriptContribution(),
                new CanonicalGameplayAccountMemberRepairRedisScriptContribution(),
                new CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution(),
                new CanonicalGameplayOriginalNewCandidateRedisScriptContribution(),
                new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution(),
                new CanonicalGameplayRegionLeaseRedisScriptContribution(),
                new CanonicalGameplayRegionBindingBridgeRedisScriptContribution()));
    // This pre-lease description is used only to prepare controlled World/Entity response servers.
    // No controlled lease reaches candidate installation, finalization, or the final coordinator.
    sources =
        new CanonicalGameplayOriginalNewFinalAdmissionTestFixture.ControlledRegionSources(
            binding.dsl(), binding.originalPreparedDecisionWithControlledAccountLease(), directory);
    regionLeases = composeRegionLeaseOwner("actual-final-composition");
    region = new CanonicalGameplayRegionBindingBridgeOwner(regionLeases, sources.entity);
    attestor = new CanonicalGameplayControlledInitialObservationFixture();
    initialRepository =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository(binding.dsl());
    recordInitialLogin(accountDataSource, initialLogin);
    var evidence = initialLogin.evidence();
    var original =
        new InitialGameplayLoginAttemptCoordinates(
            evidence.requestId(), evidence.callerContextId(), 1L);
    var opened =
        initialOwner()
            .initializeOnce(
                original,
                initialLogin,
                binding.candidate().tenantId(),
                binding.candidate().playableStateNamespaceId());
    if (!(opened instanceof CanonicalGameplayAccountInitialOpenProof.CurrentOpen actual)) {
      throw new IllegalStateException("Actual INITIAL owner did not establish current OPEN");
    }
    initialBarrierKey = actual.key();
  }

  private void recordInitialLogin(
      DriverManagerDataSource accountDataSource, CanonicalGameplayLoginResult initialLogin) {
    String schema = binding.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    var dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName("org.postgresql.Driver");
    dataSource.setUrl(
        java.util.Objects.requireNonNull(accountDataSource.getUrl())
            .replaceAll("currentSchema=[^&]+", "currentSchema=" + schema));
    dataSource.setUsername(accountDataSource.getUsername());
    dataSource.setPassword(accountDataSource.getPassword());
    var transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    var journal =
        new InitialGameplayLoginCoordinationJournalRepository(
            DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES));
    var evidence = initialLogin.evidence();
    var original =
        new InitialGameplayLoginAttemptCoordinates(
            evidence.requestId(), evidence.callerContextId(), 1L);
    transaction.executeWithoutResult(status -> journal.reserve(original));
    if (journal.readCommitted(original).isEmpty())
      throw new IllegalStateException("Original journal reservation absent");
    transaction.executeWithoutResult(
        status -> journal.recordVerifiedResult(original, initialLogin));
    if (journal.readCommitted(original).orElseThrow().verifiedWitness().isEmpty()) {
      throw new IllegalStateException("Actual verified initial LOGIN witness absent");
    }
  }

  private CanonicalGameplayAccountInitialBarrierRedisOwner initialOwner() {
    return new CanonicalGameplayAccountInitialBarrierRedisOwner(
        coordination, scripts, initialRepository, tags, attestor.receiver(initialRepository, tags));
  }

  public Server startServer(KeyManagerFactory keys, TrustManagerFactory trust, UUID requestId)
      throws Exception {
    requestIds.add(requestId);
    var factory =
        new BoundedGrpcServerFactory(
            "127.0.0.1:0",
            List.of(),
            keys,
            trust,
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            Math.max(
                CanonicalGameplayAdmissionDecisionReadGrpcCodec.MAX_REQUEST_WIRE_BYTES,
                net.firedevops.firemud.common.account.capacity
                    .OriginalNewCapacityExecutionReadGrpcCodec.MAX_REQUEST_BYTES));
    var decisionGuard = new CanonicalGameplayAdmissionDecisionReadWorkloadGuard(namespace);
    var actualDecisionReceiver =
        new CanonicalGameplayAdmissionDecisionReadGrpcService(
            new CanonicalGameplayBindingInventoryRepository(binding.dsl()),
            decisionGuard,
            namespace);
    // Only the upstream published-target purpose is controlled. Exact lease-bound provisional
    // reads delegate unchanged to the actual production receiver/repository.
    var controlledPublishedSource =
        new net.firedevops.firemud.gamesession.v1.CanonicalGameplayAdmissionDecisionReadServiceGrpc
            .CanonicalGameplayAdmissionDecisionReadServiceImplBase() {
          @Override
          public void getCanonicalGameplayAdmissionDecision(
              net.firedevops.firemud.gamesession.v1.GetCanonicalGameplayAdmissionDecisionRequest
                  request,
              io.grpc.stub.StreamObserver<
                      net.firedevops.firemud.gamesession.v1
                          .GetCanonicalGameplayAdmissionDecisionResponse>
                  observer) {
            actualDecisionReceiver.getCanonicalGameplayAdmissionDecision(request, observer);
          }

          @Override
          public void resolvePublishedRealmAdmissionTarget(
              net.firedevops.firemud.gamesession.v1.ResolvePublishedRealmAdmissionTargetRequest
                  request,
              io.grpc.stub.StreamObserver<
                      net.firedevops.firemud.gamesession.v1
                          .ResolvePublishedRealmAdmissionTargetResponse>
                  observer) {
            decisionGuard.requireAccountCaller();
            final CanonicalGameplayAdmissionDecisionReadGrpcCodec.RetainedTargetSelector parsed;
            try {
              parsed =
                  CanonicalGameplayAdmissionDecisionReadGrpcCodec.parseTargetResolutionRequest(
                      request);
            } catch (IllegalArgumentException malformed) {
              observer.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException());
              return;
            }
            if (!requestIds.contains(parsed.readRequestId())
                || !candidate().accountId().equals(parsed.accountId())) {
              observer.onError(io.grpc.Status.FAILED_PRECONDITION.asRuntimeException());
              return;
            }
            try {
              CanonicalGameplayAdmissionDecisionReadGrpcCodec.requireRetainedTargetMatches(
                  parsed, target());
            } catch (IllegalArgumentException changedTarget) {
              observer.onError(io.grpc.Status.FAILED_PRECONDITION.asRuntimeException());
              return;
            }
            observer.onNext(
                CanonicalGameplayAdmissionDecisionReadGrpcCodec.toTargetResolutionResponse(
                    parsed, target()));
            observer.onCompleted();
          }

          @Override
          public void getPublishedRealmAdmissionOwnerRead(
              net.firedevops.firemud.gamesession.v1.GetPublishedRealmAdmissionOwnerReadRequest
                  request,
              io.grpc.stub.StreamObserver<
                      net.firedevops.firemud.gamesession.v1
                          .GetPublishedRealmAdmissionOwnerReadResponse>
                  observer) {
            decisionGuard.requireAccountCaller();
            var parsed =
                CanonicalGameplayAdmissionDecisionReadGrpcCodec.parsePublishedRealmRequest(request);
            UUID selectedRequestId = parsed.selector().requestUuid();
            var expected = publishedSelector(selectedRequestId);
            if (!requestIds.contains(selectedRequestId) || !expected.equals(parsed.selector())) {
              observer.onError(io.grpc.Status.FAILED_PRECONDITION.asRuntimeException());
              return;
            }
            observer.onNext(
                CanonicalGameplayAdmissionDecisionReadGrpcCodec.toPublishedRealmResponse(
                    parsed,
                    controlledPublishedEvidence(expected),
                    target(),
                    controlledWorldLifecycle(expected)));
            observer.onCompleted();
          }
        };
    // Every handler authenticates first. The upstream publication and World lifecycle captures
    // remain explicitly controlled; the actual retained-decision receiver is unchanged.
    factory.addService(
        ServerInterceptors.interceptForward(
            controlledPublishedSource, new GrpcPeerIdentityInterceptor()));
    var finalGuard = new CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard(namespace);
    factory.addService(
        ServerInterceptors.interceptForward(
            new CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService(
                new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
                    binding.dsl(), coordination, tags, namespace, CLOCK),
                finalGuard,
                namespace),
            new GrpcPeerIdentityInterceptor(),
            finalGuard,
            new FinalReadCounter()));
    var capacityGuard =
        new net.firedevops.firemud.gamesession.security
            .CanonicalGameplayOriginalNewCapacityExecutionReadWorkloadGuard(namespace);
    factory.addService(
        ServerInterceptors.interceptForward(
            new net.firedevops.firemud.gamesession.service.impl
                .CanonicalGameplayOriginalNewCapacityExecutionReadGrpcService(
                new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                    binding.dsl(), coordination, scripts, CLOCK, tags),
                capacityGuard,
                namespace),
            new GrpcPeerIdentityInterceptor(),
            capacityGuard));
    server = factory.createServer().start();
    return server;
  }

  private net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence.Request
      publishedSelector(UUID requestId) {
    var target = target();
    return new net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence.Request(
        requestId,
        candidate().accountId(),
        namespace,
        target.canonicalTenantId(),
        target.worldSlug(),
        target.realmId(),
        target.realmSlug(),
        target.playableStateNamespaceId(),
        target.playableStateScope(),
        target.canonicalGameInstanceId(),
        target.canonicalVersionId(),
        target.catalogRevision(),
        target.pointerVersion(),
        target.activeWorldEpoch());
  }

  private net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence
      controlledPublishedEvidence(
          net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence.Request
              selector) {
    var target = target();
    var holdRequest =
        new net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.Request(
            namespace,
            target.canonicalTenantId(),
            target.worldSlug(),
            target.realmId(),
            target.playableStateNamespaceId(),
            target.playableStateScope(),
            target.canonicalGameInstanceId(),
            target.canonicalVersionId(),
            target.activeWorldEpoch(),
            target.initialAdmissionRequestId(),
            target.initialAdmissionRequestDigest(),
            net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold
                .InitialAdmissionOrigin.NO_PRIOR_POINTER,
            target.catalogRevision(),
            null);
    var hold =
        new net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity(
            holdRequest, target.holdId(), target.holdFence());
    var controlledProof =
        new net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof(
            hold,
            net.firedevops.firemud.common.world.GameSessionCanonicalInitialAdmissionOwnerProof
                .Outcome.COMMITTED,
            target.pointerVersion(),
            target.auditEventId(),
            target.ownerProofDigest(),
            false,
            target.ownerProofTerminalAt());
    byte[] retained =
        binding
            .dsl()
            .fetchSingle(
                "SELECT complete_policy_set_evidence FROM "
                    + "game_session_canonical_realm_catalog WHERE realm_id = ?",
                target.realmId())
            .get(0, byte[].class);
    var published =
        net.firedevops.firemud.common.gamedesign.RealmPolicyPublishedEvidenceCodec.decode(retained);
    var policies =
        published.policies().stream()
            .map(policy ->
                new net.firedevops.firemud.common.publication.PublishedRealmEntryPolicyEvidence(
                    policy.policyId(),
                    policy.source().commitId(),
                    policy.source().revisionId(),
                    policy.source().logicalRevisionId(),
                    policy.source().policy(),
                    policy.policyDigest()))
            .toList();
    var complete =
        new net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence(
            published.target(),
            published.versionNumber(),
            published.sourceCommitId(),
            published.sourceEpoch(),
            published.publishedReleaseBundleRef(),
            published.publishedReleaseBundleDigest(),
            published.publishWorkflowId(),
            published.manifestHash(),
            published.publicationVersionStateEpoch(),
            published.operationBytes(),
            published.captureBytes(),
            published.terminalEvidenceBytes(),
            published.policyCount(),
            published.policySetDigest(),
            policies);
    return new net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence(
        selector, target.admissionPointerSnapshotDigest(), controlledProof, complete);
  }

  /** Retained launch descriptor and publication selector with controlled World capture facts. */
  private net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence
      controlledWorldLifecycle(
          net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadEvidence.Request
              selector) {
    var target = target();
    var launch =
        new CanonicalGameInstanceLaunchAssociationRepository(binding.dsl(), namespace)
            .readForInitialAdmission(
                namespace,
                target.canonicalTenantId(),
                target.realmId(),
                target.canonicalGameInstanceId())
            .orElseThrow()
            .association();
    var descriptor = launch.launchBindingEvidence().descriptor();
    // The stored Game Session launch release is intentionally minimal. Rebuild the controlled
    // World binding from this target's retained complete publication, keeping the actual launch
    // descriptor and using its retained start-location selector rather than a guessed room.
    byte[] policyBytes =
        java.util.Objects.requireNonNull(
            binding
                .dsl()
                .fetchSingle(
                    "SELECT complete_policy_set_evidence FROM game_session_canonical_realm_catalog "
                        + "WHERE target_namespace = ? AND canonical_tenant_id = ? AND realm_id = ?",
                    namespace,
                    target.canonicalTenantId(),
                    target.realmId())
                .get(0, byte[].class),
            "Controlled complete publication fixture is required");
    var publishedSet =
        net.firedevops.firemud.common.gamedesign.RealmPolicyPublishedEvidenceCodec.decode(
            policyBytes);
    var publishedRelease =
        net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalEvidence.fromStored(
                publishedSet.terminalEvidenceBytes())
            .releaseContent();
    var worldSelector = publishedRelease.worldStartLocationEvidence();
    var participants =
        publishedRelease.participantDigests().stream()
            .map(participant ->
                new net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence
                    .Participant(
                    participant.participantKey(),
                    participant.scopeValue(),
                    false,
                    null,
                    participant.appliedCommitId(),
                    participant.contentDigest(),
                    participant.digestSchemaVersion(),
                    participant.abilitySchemaDigest() != null,
                    participant.abilitySchemaDigest()))
            .toList();
    var release =
        net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence.create(
            descriptor.targetNamespace(),
            descriptor.resultDigest(),
            descriptor.canonicalTenantId(),
            publishedRelease.canonicalVersionId(),
            descriptor.worldSlug(),
            descriptor.authoredWorldSourceOperationId(),
            descriptor.authoredWorldSourceEvidenceDigest(),
            descriptor.launchDescriptorId(),
            descriptor.publishedReleaseBundleRef(),
            descriptor.versionStateEpoch(),
            publishedRelease.publishWorkflowId(),
            worldSelector.request().appliedCommitId(),
            participants,
            publishedRelease.manifestHash(),
            publishedRelease.manifestSchemaVersion(),
            publishedRelease.requiredManifestAssetKeys(),
            publishedRelease.artifactDigests(),
            publishedRelease.commandDefinitions(),
            descriptor.generationConfigRevision(),
            worldSelector);
    var complete =
        new net.firedevops.firemud.common.gamedesign.CompleteLaunchBindingEvidence(
            descriptor, release);
    var start =
        net.firedevops.firemud.common.world.WorldDraftStartLocationEvidence.fromStored(
            worldSelector.selectorReceiptBytes());
    var request =
        new net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence.Request(
            1,
            selector.requestUuid(),
            namespace,
            target.canonicalTenantId(),
            target.worldSlug(),
            target.canonicalGameInstanceId(),
            target.playableStateNamespaceId(),
            target.playableStateScope(),
            true,
            launch.controlPlaneRequestId(),
            target.canonicalVersionId(),
            descriptor.requestDigest(),
            descriptor.resultDigest(),
            release.evidenceDigest());
    return new net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence(
        request,
        complete,
        start.startLocation(),
        1L,
        "ACTIVE",
        target.activeWorldEpoch(),
        1L,
        UUID.nameUUIDFromBytes(
            ("controlled-world-capture:" + selector.requestUuid())
                .getBytes(StandardCharsets.UTF_8)),
        start.graphDigest().substring(7),
        "sha256:" + "a".repeat(64),
        java.util.Map.of(
            UUID.fromString("11111111-1111-4111-8111-111111111111"),
            UUID.fromString("22222222-2222-4222-8222-222222222222")));
  }

  public void installActualCandidate(AccountGameplayAdmissionLeaseEvidence actualLease) {
    installActualCandidate(
        actualLease,
        TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS,
        TEST_CAPACITY_EVIDENCE_MAXIMUM_RECORDS);
  }

  public void installActualCandidate(
      AccountGameplayAdmissionLeaseEvidence actualLease,
      int maximumActiveRecords,
      int maximumRetainedRecords) {
    decision = originalDecision(binding.transitionId(), actualLease);
    candidateInstallation = installCandidateAndRepairAccountMember(decision);
    binding.acknowledgeOriginalIssuer();
    regionInstallation = region.installForTransition(binding.transitionId(), sources.request);
    region.bridge(regionInstallation);
    var assignment = tags.assignmentForTransition(binding.transitionId());
    binding
        .dsl()
        .execute(
            "INSERT INTO game_session_capacity_evidence_budget"
                + " (tenant_id,maximum_records,maximum_binding_bytes,maximum_retained_records)"
                + " VALUES (?,?,?,?)"
                + " ON CONFLICT DO NOTHING",
            assignment.tenantId(),
            maximumActiveRecords,
            maximumActiveRecords * TEST_CAPACITY_EVIDENCE_BYTES_PER_RECORD,
            maximumRetainedRecords);
    binding
        .dsl()
        .execute(
            "INSERT INTO game_session_region_transfer_history_budget"
                + " (tenant_id,maximum_transfers,maximum_items) VALUES (?,256,1024)"
                + " ON CONFLICT DO NOTHING",
            assignment.tenantId());
  }

  private CanonicalGameplayAdmissionDecision originalDecision(
      UUID transitionId, AccountGameplayAdmissionLeaseEvidence actualLease) {
    var transition =
        new CanonicalGameplayBindingInventoryRepository(binding.dsl())
            .readProvisionalCasEvidence(transitionId)
            .transition();
    return new CanonicalGameplayAdmissionDecision(
        transitionId,
        actualLease,
        transition.candidate(),
        transition.bindingGeneration(),
        null,
        binding.originalPreparedDecisionWithControlledAccountLease().targetEvidence());
  }

  private CanonicalGameplayOriginalNewCandidateRedisOwner.Installation
      installCandidateAndRepairAccountMember(CanonicalGameplayAdmissionDecision originalDecision) {
    var installation =
        new CanonicalGameplayOriginalNewCandidateRedisOwner(
                coordination,
                scripts,
                new CanonicalGameplayBindingInventoryRepository(binding.dsl()),
                tags)
            .installOnce(originalDecision);
    new CanonicalGameplayAccountMemberRepairOwner(binding.dsl(), coordination, scripts)
        .repair(originalDecision.bindingDecisionId());
    return installation;
  }

  public SecondAdmission prepareSecondAdmission() {
    synchronized (secondAdmissionMonitor) {
      if (secondAdmissionClaimed) {
        throw new IllegalStateException("Second admission has already been prepared");
      }
      secondAdmissionClaimed = true;
      var admission = new SecondAdmission(SECOND_ADMISSION_SEED, false);
      requestIds.add(admission.requestId());
      return admission;
    }
  }

  /** A new PLAY of the original character, refused while its earlier binding still occupies it. */
  public SecondAdmission prepareReturningAdmission(String seed) {
    var admission = new SecondAdmission(seed, true);
    requestIds.add(admission.requestId());
    return admission;
  }

  /** The only admissions whose players count as connected to teardown owners composed from now. */
  public void connectedPlayers(UUID... transitionIds) {
    connected = () -> java.util.Set.of(transitionIds);
  }

  /**
   * Start after the caller retained its intent and disappeared. Only the 5,000 other FINALs are
   * projections: one indexed PostgreSQL read per unknown outcome and no artificial network delay.
   * Both orders run the real logout through Redis and terminal commit on the original database.
   */
  public long timeRecoveredLogout(boolean bounded) throws Exception {
    var id = decisionId();
    var work = new CanonicalGameplayAdmittedTeardownRepository(dsl()).read(id);
    if (work == null) throw new AssertionError("Expected a retained admission before logout");
    new CanonicalGameplayOriginalNewAdmittedLogoutIntentRepository(dsl())
        .prepare(
            UUID.nameUUIDFromBytes(work.execution().canonicalBytes()),
            work.candidate(),
            work.finalSessionSha256(),
            work.execution(),
            physicalSession());
    var released = new java.util.concurrent.atomic.AtomicLong();
    var owner =
        teardown(
            receipt -> {
              released.set(System.nanoTime());
              throw new IllegalStateException("Controlled unacknowledged receipt");
            },
            CLOCK,
            true);

    // The selector's connection sees the actual admitted row plus synthetic FINAL coordinates.
    // Its temporary tables disappear on close. The owners use their own unmodified pool.
    var db = binding.databaseSettings();
    try (var connection =
        new DriverManagerDataSource(db.url(), db.username(), db.password()).getConnection()) {
      connection.setSchema(dsl().fetchSingle("SELECT current_schema()").get(0, String.class));
      var selection = DSL.using(connection, SQLDialect.POSTGRES);
      selection.execute(
          """
          CREATE TEMP TABLE game_session_canonical_binding_transition AS
          SELECT transition_id, created_at, status, admission_lease_kind, candidate_binding_ref,
                 original_new_capacity_execution_digest, original_new_continuity_expires_at_ms
          FROM game_session_canonical_binding_transition WHERE transition_id=?
          UNION ALL
          SELECT gen_random_uuid(), now(), 'PROVISIONAL', 'NEW_BINDING', NULL, NULL, NULL
          FROM generate_series(1,5000)
          """,
          id);
      selection.execute(
          """
          CREATE TEMP TABLE game_session_original_new_capacity_execution AS
          SELECT transition_id,'AUTHORIZED' AS status FROM game_session_canonical_binding_transition
          WHERE status='PROVISIONAL'
          """);
      selection.execute(
          "CREATE UNIQUE INDEX ON game_session_canonical_binding_transition(transition_id)");
      selection.execute(
          "CREATE UNIQUE INDEX ON game_session_original_new_capacity_execution(transition_id)");
      var claims = new CanonicalGameplayAdmittedTeardownRepository(selection);
      long start = System.nanoTime();
      if (bounded) {
        var completed = new CompletableFuture<Void>();
        new AdmittedTeardownSweep(
                duty ->
                    duty == AdmittedTeardownSweep.Duty.RELEASE
                            && released.get() == 0
                            && !completed.isDone()
                        ? claims.claim(duty, CLOCK.millis(), java.util.Set.of())
                        : null,
                (duty, selected) -> {
                  try {
                    if (!selected.equals(id))
                      throw new AssertionError("Expected the admitted logout");
                    boolean ended = owner.end(selected) == AdmittedGameplayTeardown.Outcome.ENDED;
                    completed.complete(null);
                    return ended;
                  } catch (RuntimeException | Error failure) {
                    completed.completeExceptionally(failure);
                    throw failure;
                  }
                },
                Duration.ofSeconds(4))
            .run();
        // A timed-out duty may still be finishing its real owner attempt. Keep the fixture open
        // and propagate its failure before observing the release timestamp.
        completed.get(15, TimeUnit.SECONDS);
      } else {
        // Previous order: recover every FINAL in pages of 50 before visiting retained intents.
        UUID after = new UUID(0, 0);
        int visited = 0;
        while (true) {
          var page =
              selection
                  .fetch(
                      """
                      SELECT t.transition_id FROM game_session_canonical_binding_transition t
                      JOIN game_session_original_new_capacity_execution e USING (transition_id)
                      WHERE t.status='PROVISIONAL' AND t.admission_lease_kind='NEW_BINDING'
                        AND e.status NOT IN ('COMMITTED','CLOSED') AND t.transition_id>?
                      ORDER BY t.transition_id LIMIT 50
                      """,
                      after)
                  .getValues(0, UUID.class);
          for (var original : page) {
            selection.fetchSingle(
                """
                SELECT e.status FROM game_session_canonical_binding_transition t
                JOIN game_session_original_new_capacity_execution e USING (transition_id)
                WHERE t.transition_id=? AND t.status='PROVISIONAL'
                """,
                original);
            visited++;
          }
          if (page.size() < 50) break;
          after = page.getLast();
        }
        if (visited != 5000) throw new AssertionError("Incomplete projection");
        owner.end(
            selection
                .fetchSingle(
                    """
                    SELECT i.transition_id FROM game_session_original_new_admitted_logout_intent i
                    LEFT JOIN game_session_original_new_admitted_teardown d USING (logout_id)
                    WHERE d.state IS DISTINCT FROM 'RETIRED'
                    """)
                .get(0, UUID.class));
      }
      if (released.get() == 0) throw new AssertionError("Logout did not release its character");
      return released.get() - start;
    }
  }

  /** Seal a real step and leave the next one waiting. The caller controls World's reply. */
  public Runnable sealBeforeExpiry(boolean disconnect) {
    var player = candidate();
    var region =
        CommandRegion.newBuilder()
            .setTenantId(player.tenantId().toString())
            .setGameInstanceId(player.gameInstanceId().toString())
            .setRegionId(player.regionId().toString())
            .build();
    long epoch = player.regionEpoch().longValueExact();
    var owner =
        RegionCommandExamples.SEVEN.toBuilder()
            .setRegion(region)
            .setRegionEpoch(epoch)
            .setOwnerCount(1)
            .build();
    var holder =
        CommandHolder.newBuilder()
            .setSessionId(player.sessionId().toString())
            .setBindingGeneration(generation().toString())
            .setFrontEndGeneration(1)
            .build();
    var address = new RegionCommands.Address(region, "holder", holder);
    var target = new RegionCommands.Target(region, epoch, Optional.empty(), 250);
    var allowance = Duration.ofSeconds(5);
    new CommandHistory(dsl(), allowance).prepare();
    var store = new PostgresRegionCommands(dsl(), "server", () -> List.of(target), allowance);
    store.install(target, owner, "a".repeat(64));
    assertThat(store.activate(owner, Map.of())).isTrue();
    Runnable open =
        () ->
            store.open(
                owner,
                address,
                player.playableStateNamespaceId().toString(),
                player.characterId().toString(),
                player.accountId().toString(),
                2);
    open.run();
    var command =
        RegionCommandExamples.FIRST.toBuilder()
            .setPlayer(
                RegionCommandExamples.FIRST.getPlayer().toBuilder()
                    .setTenantId(region.getTenantId())
                    .setGameInstanceId(region.getGameInstanceId())
                    .setPlayableStateNamespaceId(player.playableStateNamespaceId().toString())
                    .setPlayableStateScope(player.playableStateScope())
                    .setSessionId(holder.getSessionId())
                    .setCharacterId(player.characterId().toString())
                    .setAccountId(player.accountId().toString())
                    .clearRealmId())
            .setBindingGeneration(holder.getBindingGeneration())
            .setExpectedOwner(owner);
    for (int sequence = 1; sequence <= 2; sequence++) {
      command
          .setSessionSequence(sequence)
          .setCommandId(dsl().fetchSingle("select uuidv7()").get(0, String.class));
      var reply = store.save(List.of(RegionIntake.Input.move(command.build(), 1000)));
      assertThat(reply.getFirst().orElseThrow().decision()).isEqualTo(Admission.ACCEPT);
    }
    var turn = CommandTurn.newBuilder().setOwner(owner).setTickId(0).build();
    var picked =
        store.pickOrAdvance(List.of(turn), new RegionCommands.Budget(2, 2, 1, 1, 1)).get(turn);
    var plan =
        PlanMovesResponse.newBuilder()
            .setTurn(turn)
            .addPlans(RegionCommandExamples.ROUTE.toBuilder().setMove(picked.getMoves(0)))
            .build();
    var batch = store.seal(picked, plan).orElseThrow();
    var waitingId = UUID.fromString(command.getCommandId());
    if (disconnect) {
      store.end(address, EndReason.DISCONNECTED);
      var closed = dsl().fetchSingle("select end_reason,places_used from gs_command_session");
      assertThat(closed.get("end_reason", String.class)).isEqualTo("DISCONNECTED");
      assertThat(closed.get("places_used", Integer.class)).isEqualTo(2);
      assertThat(
              dsl()
                  .fetchSingle("select state from gs_region_command where command_id=?", waitingId)
                  .get(0, String.class))
          .isEqualTo("WAITING");
    }
    return () -> {
      // Expiry independently ends the admission, even if the connection went away first.
      var session = dsl().fetchSingle("select end_reason,places_used from gs_command_session");
      assertThat(session.get("end_reason", String.class)).isEqualTo("CONTINUITY_OVER");
      assertThat(session.get("places_used", Integer.class)).isOne();
      var cancelled =
          dsl()
              .fetchSingle(
                  "select state,reason from gs_command_history where command_id=?", waitingId);
      assertThat(cancelled.get("state", String.class)).isEqualTo("NOT_APPLIED");
      assertThat(cancelled.get("reason", String.class)).isEqualTo("CONTINUITY_OVER");
      // Even a caller that skips the sweep's preflight cannot start settlement yet.
      assertThatThrownBy(() ->
              dsl()
                  .execute(
                      """
                      insert into game_session_original_new_admitted_teardown(logout_id,transition_id,state)
                      select logout_id,transition_id,'SETTLING' from game_session_original_new_admitted_logout_intent
                      where transition_id=?
                      """,
                      decisionId()))
          .isInstanceOfSatisfying(
              DataAccessException.class,
              failure -> assertThat(failure.sqlState()).isEqualTo("55006"));
      var world = batch.world().orElseThrow();
      var member = world.getMembers(0);
      var answer =
          MoveBatchAnswers.newBuilder()
              .setBatchId(world.getBatchId())
              .setDigest(world.getDigest())
              .addAnswers(
                  MoveAnswer.newBuilder()
                      .setCommandId(member.getMove().getCommandId())
                      .setOrdinal(member.getOrdinal())
                      .setEffectId(member.getEffectId())
                      .setAppliedVersion(member.getRoute().getFromLocationVersion() + 1))
              .build();
      assertThat(store.finish(owner, batch, Optional.of(answer)).getFirst().state())
          .isEqualTo(State.APPLIED);
      assertThat(store.drained()).containsExactly(address);
      assertThat(
              dsl()
                  .fetchSingle("select gs_admitted_effects_unsettled(?)", decisionId())
                  .get(0, Boolean.class))
          .isFalse();
      store.acknowledgeTeardown(address);
      assertThatThrownBy(open::run).isInstanceOf(IllegalStateException.class);
    };
  }

  /** A separately composed owner stands for a restarted process. It shares no memory. */
  public CanonicalGameplayAdmittedTeardownOwner teardown(
      CanonicalGameplayAdmittedTeardownOwner.ReceiptDelivery account,
      Clock clock,
      boolean withRegionRetirement) {
    var contributions =
        new java.util.ArrayList<
            net.firedevops.firemud.common.redis.contracts.RedisScriptContribution>(
            List.of(
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayOriginalNewAdmittedLogoutRedisScriptContribution(),
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution(),
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayIssuerBindingLocalRedisScriptContribution(),
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayIssuerBindingLocalReleaseRedisScriptContribution(),
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayIssuerBindingLocalRetirementRedisScriptContribution()));
    if (withRegionRetirement) {
      contributions.add(
          new net.firedevops.firemud.gamesession.service
              .CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution());
    }
    return new CanonicalGameplayAdmittedTeardownOwner(
        binding.dsl(),
        coordination,
        RedisScriptCatalog.fromContributions(contributions),
        tags,
        binding.currentIssuerSource(),
        account,
        connected,
        clock);
  }

  /** The region executor outlives a lost PLAY attempt, as ordinary region custody keeps it. */
  public void renewRegion() {
    // During a simulated restart the prior installation has already lost its grant.
    if (schedulerLease != null) {
      if (!schedulerLease.renew())
        throw new IllegalStateException("Scheduler lease lost during expiry wait");
      return;
    }
    regionLeases.renewRegionGrant(regionInstallation);
  }

  /** The owner of expired attempts, composed as a restarted process composes it. */
  public ExpiredSettlement expiredSettlement(
      net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient account) {
    return expiredSettlement(account, () -> {});
  }

  /** {@code beforeAccount} runs after Game Session decided and before Account is called. */
  public ExpiredSettlement expiredSettlement(
      net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient account,
      Runnable beforeAccount) {
    var finals = teardown(receipt -> {}, CLOCK, true);
    return new ExpiredSettlement(
        new ExpiredGameplayAdmissionSettlementOwner(
            namespace,
            binding.dsl(),
            coordination,
            RedisScriptCatalog.fromContributions(
                List.of(
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayOriginalNewCandidateClosureRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayOriginalNewAdmittedLogoutRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayIssuerBindingLocalRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayIssuerBindingLocalReleaseRedisScriptContribution(),
                    new net.firedevops.firemud.gamesession.service
                        .CanonicalGameplayIssuerBindingLocalRetirementRedisScriptContribution())),
            tags,
            binding.currentIssuerSource(),
            finals::resolveFinal,
            (lease, transitionId, settlementId) -> {
              beforeAccount.run();
              account.settleExpired(lease, transitionId, settlementId);
            }));
  }

  /** Names the package-private owner for the Account composition. */
  public static final class ExpiredSettlement {
    private final ExpiredGameplayAdmissionSettlementOwner owner;

    private ExpiredSettlement(ExpiredGameplayAdmissionSettlementOwner owner) {
      this.owner = owner;
    }

    public void settle(UUID transitionId) {
      owner.settle(transitionId);
    }

    public void settleExpired(Candidate candidate) {
      owner.settleExpired(
          candidate.tenantId(), candidate.playableStateNamespaceId(), candidate.characterId());
    }

    public void sweep() {
      owner.sweep(new UUID(0, 0));
    }

    public boolean excludesAdmission(UUID transitionId) {
      return owner.excludesAdmission(transitionId);
    }
  }

  /** Whether a region handoff can still read this committed admission as retained topology. */
  public boolean isRegionTopologyReadable(UUID transitionId) {
    return new CanonicalGameplayBindingInventoryRepository(binding.dsl())
            .readRegionTransferOriginal(transitionId, null)
            .committedSource()
        != null;
  }

  /** Whether a region handoff can still read this settled attempt as retained topology. */
  public boolean isSettledRegionTopologyReadable(UUID transitionId) {
    var inventory = new CanonicalGameplayBindingInventoryRepository(binding.dsl());
    var pinned = inventory.readRegionTransferOriginal(transitionId, null).topologyCandidate();
    return inventory
        .readRegionTransferAbortedSource(pinned.candidate())
        .candidate()
        .equals(pinned.candidate());
  }

  /** The current Account members and region bindings, for exact index assertions. */
  public Set<String> servingIndexImage() {
    var commands = administration.sync();
    Set<String> image = new java.util.TreeSet<>();
    for (byte[] key :
        commands.keys("session:game:index:account:????????-????-????-????-????????????")) {
      String index = new String(key, StandardCharsets.US_ASCII);
      commands
          .smembers(key)
          .forEach(member -> image.add(index + "=" + new String(member, StandardCharsets.UTF_8)));
    }
    for (byte[] key : commands.keys("tick:*:session-binding:*")) {
      image.add(
          new String(key, StandardCharsets.US_ASCII)
              + "="
              + new String(commands.hget(key, ascii("session_id")), StandardCharsets.US_ASCII));
    }
    return image;
  }

  public final class SecondAdmission {
    private final CanonicalGameplayIssuerBindingLocalOperation operation;
    private final Candidate candidate;
    private final CanonicalInitialPlayerLocationRequest worldRequest;
    private CanonicalGameplayAdmissionDecision secondDecision;
    private CanonicalGameplayRegionLeaseOwner.Installation secondRegionInstallation;
    private CanonicalGameplayOriginalNewCandidateRedisOwner.Installation
        secondCandidateInstallation;

    private final String seed;

    private SecondAdmission(String seed, boolean sameCharacter) {
      this.seed = seed;
      // Request and transition IDs must be high-entropy UUIDv4 values; name-based (v3) seed IDs
      // are refused by the admission contract, so they stay random here.
      if (sameCharacter) {
        binding.prepareReturningControllerNew(seed, UUID.randomUUID(), UUID.randomUUID());
      } else {
        binding.prepareOtherControllerNew(seed, UUID.randomUUID(), UUID.randomUUID());
      }
      operation = binding.otherOperation(seed);
      var other = operation.request().candidate();
      candidate =
          new Candidate(
              other.accountId(),
              other.tenantId(),
              other.playableStateNamespaceId(),
              other.characterId(),
              other.playableStateScope(),
              other.gameInstanceId(),
              other.runtimeGameInstanceId(),
              UUID.fromString(other.sessionId()),
              other.regionId(),
              other.regionEpoch(),
              other.issuerId(),
              other.issuerAuthGeneration(),
              other.issuerIndexLayoutVersion(),
              other.issuerIndexPartitionCount(),
              other.issuerIndexPartitionCapacity());
      worldRequest = sources.registerSecondPlacement(other.characterId());
      binding.projectOtherControllerNew(seed);
    }

    public UUID requestId() {
      return operation.request().requestId();
    }

    public UUID decisionId() {
      return operation.request().transitionId();
    }

    public AccountGameplayAdmissionLeaseEvidence lease() {
      return secondDecision.leaseEvidence();
    }

    public BigInteger generation() {
      return operation.preparedTransition().bindingGeneration();
    }

    public Candidate candidate() {
      return candidate;
    }

    public void install(AccountGameplayAdmissionLeaseEvidence actualLease) {
      secondDecision = originalDecision(decisionId(), actualLease);
      secondCandidateInstallation = installCandidateAndRepairAccountMember(secondDecision);
      new CanonicalGameplayIssuerBindingLocalAcknowledgementRepository(
              binding.dsl(), binding.currentIssuerSource())
          .acknowledge(binding.projectOtherControllerNew(seed));
      secondRegionInstallation =
          restartedCustody == null
              ? region.installForTransition(regionInstallation, decisionId(), worldRequest)
              : restartedCustody.install(
                  secondDecision.candidate(), decisionId(), worldRequest, CLOCK.millis() + 5000);
      region.bridge(secondRegionInstallation);
    }

    public byte[] physicalSession() {
      return administration.sync().get(ascii(secondCandidateInstallation.sessionKey()));
    }
  }

  public Receipt complete(
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest) {
    return complete(
        decision,
        regionInstallation,
        account,
        jwks,
        originalLoginJwt,
        deadline,
        capacityClient,
        capacityRequest,
        CLOCK);
  }

  /** Lineage retained by Game Session from the latest actual coordinator result. */
  public OriginalNewLineage lastLineage() {
    return lastResult.lineage();
  }

  public Receipt completeWithCoordinatorClock(
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest,
      Clock coordinatorClock) {
    return complete(
        decision,
        regionInstallation,
        account,
        jwks,
        originalLoginJwt,
        deadline,
        capacityClient,
        capacityRequest,
        coordinatorClock);
  }

  public Receipt complete(
      SecondAdmission second,
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest) {
    return complete(
        second.secondDecision,
        second.secondRegionInstallation,
        account,
        jwks,
        originalLoginJwt,
        deadline,
        capacityClient,
        capacityRequest,
        CLOCK);
  }

  public Receipt completeAfterInitialOpenWindow(
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest) {
    removeInitialBarrierForFault();
    if (!initialBarrierAbsent())
      throw new IllegalStateException("Controlled INITIAL OPEN barrier was not removed");
    // The controlled attestor can refresh its 30-second proof on each read. Advance only the
    // admission coordinator. The barrier stays absent, so the retained Account denial must be
    // settled before the coordinator could depend on a refreshed INITIAL OPEN proof.
    var expiredClock = Clock.offset(CLOCK, Duration.ofMinutes(2));
    return complete(
        decision,
        regionInstallation,
        account,
        jwks,
        originalLoginJwt,
        Math.max(System.currentTimeMillis(), expiredClock.millis()) + 10_000L,
        capacityClient,
        capacityRequest,
        expiredClock);
  }

  private Receipt complete(
      CanonicalGameplayAdmissionDecision admission,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest,
      Clock coordinatorClock) {
    var result =
        coordinator(account, jwks, capacityClient, coordinatorClock)
            .completeOriginalNew(
                admission,
                originalLoginJwt,
                installation,
                sessionDurationMillis,
                deadline,
                capacityRequest);
    lastResult = result;
    return new Receipt(
        result.transitionId(),
        result.admissionAtMillis(),
        result.continuityExpiresAtMillis(),
        result.canonicalSessionDurationMillis(),
        result.finalSessionSha256());
  }

  public net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal
      settlePredecessorDenial(
          AccountGameplayAdmissionLeaseClient account,
          AccountPublicJwksCache jwks,
          net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
          net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
          Clock coordinatorClock) {
    return coordinator(account, jwks, capacityClient, coordinatorClock)
        .settlePredecessorDenial(decision, request, coordinatorClock.millis() + 5_000L);
  }

  private CanonicalGameplayOriginalNewFinalAdmissionCoordinator coordinator(
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      Clock coordinatorClock) {
    return coordinator(binding.dsl(), account, jwks, capacityClient, coordinatorClock);
  }

  private Receipt complete(
      DSLContext inventoryDsl,
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest) {
    var result =
        coordinator(inventoryDsl, account, jwks, capacityClient, CLOCK)
            .completeOriginalNew(
                decision,
                originalLoginJwt,
                regionInstallation,
                120_000L,
                deadline,
                capacityRequest);
    return new Receipt(
        result.transitionId(),
        result.admissionAtMillis(),
        result.continuityExpiresAtMillis(),
        result.canonicalSessionDurationMillis(),
        result.finalSessionSha256());
  }

  private CanonicalGameplayOriginalNewFinalAdmissionCoordinator coordinator(
      DSLContext inventoryDsl,
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      Clock coordinatorClock) {
    return coordinator(inventoryDsl, account, jwks, capacityClient, coordinatorClock, coordination);
  }

  private CanonicalGameplayOriginalNewFinalAdmissionCoordinator coordinator(
      DSLContext inventoryDsl,
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      AccountTenantCapacityClient capacityClient,
      Clock coordinatorClock,
      RedisClient finalClient) {
    // Recreate the coordinator and its SQL/INITIAL/issuer/final owners on every invocation.
    var issuerSource = binding.currentIssuerSource();
    var issuer =
        new CanonicalGameplayIssuerAdmissionBarrierRedisOwner(
            coordination,
            scripts,
            new CanonicalGameplayIssuerAdmissionBarrierRepository(
                binding.dsl(), tags, issuerSource));
    return new CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
        new CanonicalGameplayBindingInventoryRepository(inventoryDsl),
        account,
        initialOwner(),
        issuer,
        region,
        new CanonicalGameplayOriginalNewBoundCredentialVerifier(jwks, CLOCK),
        new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(finalClient, scripts, CLOCK, tags),
        coordinatorClock,
        capacityClient,
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            binding.dsl(), coordination, scripts, CLOCK, tags),
        originReceivingEnabled);
  }

  public void completeWithLostOriginalAdmissionCommit(
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest) {
    var injected = new AtomicBoolean();
    DSLContext faultDsl =
        DSL.using(
            binding
                .dsl()
                .configuration()
                .deriveAppending(
                    new DefaultExecuteListener() {
                      @Override
                      public void executeEnd(org.jooq.ExecuteContext context) {
                        String query = context.sql();
                        if (query != null
                            && query
                                .toLowerCase(java.util.Locale.ROOT)
                                .replaceAll("\\s+", " ")
                                .contains(
                                    "update game_session_canonical_binding_transition set status = 'committed'")) {
                          if (!injected.compareAndSet(false, true)) return;
                          throw new IllegalStateException(
                              "Controlled loss of original admission SQL commit reply");
                        }
                      }
                    }));
    complete(faultDsl, account, jwks, originalLoginJwt, deadline, capacityClient, capacityRequest);
    throw new IllegalStateException(
        injected.get()
            ? "Controlled loss of original admission SQL commit reply"
            : "Original admission SQL commit fault was not reached");
  }

  /** The caller is lost after FINAL's execution was authorized and before Redis ever saw FINAL. */
  public void completeWithCallerLostBeforeFinalRan(
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest) {
    completeObserving(
        step -> {
          if ("capacity_authorize".equals(step)) {
            throw new IllegalStateException("Controlled loss of the caller before FINAL");
          }
        },
        account,
        jwks,
        originalLoginJwt,
        deadline,
        capacityClient,
        capacityRequest);
  }

  /** Lets a test hold or lose FINAL's caller after an exact completed step. */
  public void completeObserving(
      java.util.function.Consumer<String> steps,
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient capacityClient,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request
          capacityRequest) {
    lastResult =
        coordinator(account, jwks, capacityClient, CLOCK)
            .reportingSteps(steps)
            .completeOriginalNew(
                decision,
                originalLoginJwt,
                regionInstallation,
                120_000L,
                deadline,
                capacityRequest);
  }

  /** The issuer owners as ordinary admission composes them, for this admission's own barrier. */
  public IssuerCutoff issuerCutoff() {
    return new IssuerCutoff();
  }

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The fixture that opened it owns this inner view.")
  public final class IssuerCutoff {
    private final CanonicalGameplayIssuerAdmissionBarrierRepository repository =
        new CanonicalGameplayIssuerAdmissionBarrierRepository(
            binding.dsl(), tags, binding.currentIssuerSource());
    private final UUID admissionOperationId =
        binding
            .dsl()
            .fetchSingle(
                "SELECT operation_id FROM game_session_canonical_issuer_binding_local_acknowledgement WHERE transition_id = ?",
                decisionId())
            .get(0, UUID.class);
    private final UUID cutoffOperationId = UUID.randomUUID();

    private CanonicalGameplayIssuerAdmissionBarrierRedisOwner owner(RedisClient client) {
      return new CanonicalGameplayIssuerAdmissionBarrierRedisOwner(client, scripts, repository);
    }

    /** The exact read that every ordinary command repeats. */
    public String readExistingOpen() {
      return readExistingOpen(coordination);
    }

    private String readExistingOpen(RedisClient client) {
      return owner(client)
          .readExistingOpen(
              admissionOperationId,
              CLOCK,
              net.firedevops.firemud.gamesession.OperationDeadline.start(
                  CLOCK, CLOCK.millis() + 2_000L))
          .exactDigest();
    }

    public String readExistingOpenWithoutRedis() {
      var unreachable =
          PinnedRedisClient.create(
              RedisURI.builder()
                  .withHost("127.0.0.1")
                  .withPort(1)
                  .withTimeout(java.time.Duration.ofMillis(500))
                  .build());
      try {
        return readExistingOpen(unreachable);
      } finally {
        unreachable.shutdown();
      }
    }

    public void begin() {
      repository.beginCutoff(cutoffOperationId, UUID.randomUUID());
    }

    public void closeEveryTarget() {
      for (var target : repository.readPreparedCutoffTargets(cutoffOperationId)) {
        owner(coordination)
            .closeAndRead(
                cutoffOperationId,
                target.closedValue().tenantId(),
                target.closedValue().playableStateNamespaceId());
      }
      repository.completeCutoff(cutoffOperationId);
    }
  }

  /** Hold the exact FINAL command after its last local dispatch check, without sending it. */
  public void completeCapturingFinal(
      java.util.function.Consumer<DelayedFinal> captured,
      AccountGameplayAdmissionLeaseClient account,
      AccountPublicJwksCache jwks,
      String originalLoginJwt,
      long deadline,
      AccountTenantCapacityClient capacityClient,
      TenantCapacityAdmission.Request capacityRequest) {
    var clientDelegate = org.mockito.AdditionalAnswers.delegatesTo(coordination);
    var interceptingClient =
        org.mockito.Mockito.mock(
            RedisClient.class,
            invocation -> {
              if ("connect".equals(invocation.getMethod().getName())
                  && invocation.getArguments().length == 1
                  && invocation.getArgument(0) == ByteArrayCodec.INSTANCE) {
                return captureFinalConnection(captured);
              }
              return clientDelegate.answer(invocation);
            });
    coordinator(binding.dsl(), account, jwks, capacityClient, CLOCK, interceptingClient)
        .completeOriginalNew(
            decision, originalLoginJwt, regionInstallation, 120_000L, deadline, capacityRequest);
  }

  @SuppressWarnings("unchecked")
  private StatefulRedisConnection<byte[], byte[]> captureFinalConnection(
      java.util.function.Consumer<DelayedFinal> captured) {
    var connection = coordination.connect(ByteArrayCodec.INSTANCE);
    var commands = org.mockito.AdditionalAnswers.delegatesTo(connection.async());
    var recordingCommands =
        (io.lettuce.core.api.async.RedisAsyncCommands<byte[], byte[]>)
            org.mockito.Mockito.mock(
                io.lettuce.core.api.async.RedisAsyncCommands.class,
                invocation -> {
                  if ("evalsha".equals(invocation.getMethod().getName())) {
                    Object[] raw = invocation.getRawArguments();
                    byte[][] args = (byte[][]) raw[3];
                    if ("FINAL".equals(new String(args[17], StandardCharsets.US_ASCII))) {
                      captured.accept(new DelayedFinal((String) raw[0], (byte[][]) raw[2], args));
                      throw new IllegalStateException("Controlled hold of exact FINAL dispatch");
                    }
                  }
                  return commands.answer(invocation);
                });
    var connectionDelegate = org.mockito.AdditionalAnswers.delegatesTo(connection);
    return (StatefulRedisConnection<byte[], byte[]>)
        org.mockito.Mockito.mock(
            StatefulRedisConnection.class,
            invocation ->
                "async".equals(invocation.getMethod().getName())
                    ? recordingCommands
                    : connectionDelegate.answer(invocation));
  }

  /** Exact captured bytes survive caller cleanup; delivery uses the same real Coordination role. */
  public final class DelayedFinal implements AutoCloseable {
    private final String sha;
    private final byte[][] keys;
    private final byte[][] args;

    private DelayedFinal(String sha, byte[][] keys, byte[][] args) {
      this.sha = sha;
      this.keys = java.util.Arrays.stream(keys).map(byte[]::clone).toArray(byte[][]::new);
      this.args = java.util.Arrays.stream(args).map(byte[]::clone).toArray(byte[][]::new);
    }

    public long dispatch() {
      try (var connection = coordination.connect(ByteArrayCodec.INSTANCE)) {
        return connection
            .sync()
            .<Long>evalsha(sha, io.lettuce.core.ScriptOutputType.INTEGER, keys, args);
      }
    }

    @Override
    public void close() {
      for (byte[] key : keys) java.util.Arrays.fill(key, (byte) 0);
      for (byte[] arg : args) java.util.Arrays.fill(arg, (byte) 0);
    }
  }

  /** Performs the real Account fence acquisition, retaining any exact physical pre-intent FINAL. */
  public UUID acquireAccountFenceAndCaptureFinal(
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result reservation,
      long deadline) {
    if (!(request.context()
        instanceof
        net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.PlayerContext
            player))
      throw new IllegalArgumentException("Original NEW player capacity request is required");
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            binding.dsl(), coordination, scripts, CLOCK, tags);
    return new CanonicalGameplayAccountAdmissionBarrierRepository(binding.dsl(), CLOCK)
        .beginFenceIntentWithFinalObservation(
            player.accountId(), UUID.randomUUID(), owner, request, reservation, deadline)
        .operationId();
  }

  /** Compose the origin recovery scripts for the controlled receiver. */
  public void enableOriginReceiving() {
    scripts =
        RedisScriptCatalog.fromContributions(
            List.of(
                new CanonicalGameplayAccountInitialBarrierRedisScriptContribution(),
                new CanonicalGameplayAccountMemberRepairRedisScriptContribution(),
                new CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution(),
                new CanonicalGameplayOriginalNewCandidateRedisScriptContribution(),
                new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution(),
                new CanonicalGameplayRegionLeaseRedisScriptContribution(),
                new CanonicalGameplayRegionBindingBridgeRedisScriptContribution(),
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayCapacityOriginCustodyRedisScriptContribution(),
                new net.firedevops.firemud.gamesession.service
                    .CanonicalGameplayOriginalNewOriginFinalAdmissionRedisScriptContribution()));
    originReceivingEnabled = true;
  }

  /** Admits with the longest session, which outlives the bound token issued just before it. */
  public void useLongestSession() {
    sessionDurationMillis = 300_000L;
  }

  public void useOrdinaryFinalAdmission() {
    originReceivingEnabled = false;
  }

  public void prepareReceivingOrigin(
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request) {
    prepareReceivingOrigin(request, CLOCK, CLOCK.millis() + 5000);
  }

  public void prepareReceivingOrigin(
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
      Clock clock,
      long deadline) {
    var source =
        new CanonicalGameplayBindingInventoryRepository(binding.dsl())
            .readOriginalNewFinalAdmissionSource(decision);
    var owner = originExecutionOwner(clock);
    if (request.evidence().permitsCreation()) {
      owner.precharge(
          source, request, owner.requireRequestBinding(source, request, deadline), deadline);
    }
    owner.prepareOrigin(source, request, deadline);
  }

  public void prepareReceivingOriginOnly(TenantCapacityAdmission.Request request) {
    prepareReceivingOriginOnly(request, CLOCK, CLOCK.millis() + 5_000L);
  }

  public void prepareReceivingOriginOnly(
      TenantCapacityAdmission.Request request, Clock clock, long deadline) {
    var source =
        new CanonicalGameplayBindingInventoryRepository(binding.dsl())
            .readOriginalNewFinalAdmissionSource(decision);
    originExecutionOwner(clock).prepareOrigin(source, request, deadline);
  }

  public TenantCapacityAdmission.Result commitWithReceivingOrigin(
      AccountTenantCapacityClient client, TenantCapacityAdmission.Request request) {
    var source =
        new CanonicalGameplayBindingInventoryRepository(binding.dsl())
            .readOriginalNewFinalAdmissionSource(decision);
    var owner = originExecutionOwner(CLOCK);
    var deadline = OperationDeadline.start(CLOCK, CLOCK.millis() + 5_000L);
    var origin = owner.prepareOrigin(source, request, deadline);
    var selected = owner.requireRequestBinding(source, request, deadline);
    return client.commitWithOwnedSendBoundary(
        request,
        deadline,
        sendDeadline ->
            owner.authorizeAccountSendOwned(source, request, selected, sendDeadline, origin));
  }

  private CanonicalGameplayOriginalNewCapacityExecutionOwner originExecutionOwner(Clock clock) {
    return new CanonicalGameplayOriginalNewCapacityExecutionOwner(
        binding.dsl(), coordination, scripts, clock, tags);
  }

  public net.firedevops.firemud.gamesession.service.impl
          .CanonicalGameplayCapacityOriginRecoveryReceiver
      originReceiver(Clock clock) {
    return new net.firedevops.firemud.gamesession.service.impl
        .CanonicalGameplayCapacityOriginRecoveryReceiver(
        originExecutionOwner(clock), namespace, clock);
  }

  public java.util.Map<String, Object> originBudgetImage() {
    var row =
        binding
            .dsl()
            .fetchSingle(
                "SELECT recovery_deadline,recovery_max_observations,recovery_observations,last_observation_deadline,last_observation_custody_fence,reservation_policy_applied,custody_owner_id,custody_owner_fence,state FROM game_session_original_new_capacity_origin");
    return new java.util.LinkedHashMap<>(row.intoMap());
  }

  /** Observes the original marker without requiring a retained origin row. */
  public long originMarkerTtl(TenantCapacityAdmission.Request request) {
    var assignment = tags.assignmentForTransition(binding.transitionId());
    String key =
        "session:game:capacity-origin:{"
            + assignment.tenantGameplayTag()
            + "}:"
            + request.admissionAttemptId();
    return administration.sync().pttl(ascii(key));
  }

  public java.util.Map<String, String> originPhysicalImage() {
    var row =
        binding
            .dsl()
            .fetchSingle(
                "SELECT tenant_gameplay_tag,admission_attempt_id FROM game_session_original_new_capacity_origin");
    return redisHashImage(
        "session:game:capacity-origin:{"
            + row.get("tenant_gameplay_tag", String.class)
            + "}:"
            + row.get("admission_attempt_id", UUID.class));
  }

  public java.util.Map<String, String> capacityExecutionPhysicalImage(UUID attemptId) {
    return redisHashImage(
        CanonicalGameplaySessionRedisKeys.capacityExecution(
            tags.assignmentForTransition(decisionId()).tenantGameplayTag(), attemptId));
  }

  private java.util.Map<String, String> redisHashImage(String key) {
    var result = new java.util.LinkedHashMap<String, String>();
    administration
        .sync()
        .hgetall(ascii(key))
        .forEach((k, v) ->
            result.put(
                new String(k, StandardCharsets.UTF_8), new String(v, StandardCharsets.UTF_8)));
    result.put("pttl", Long.toString(administration.sync().pttl(ascii(key))));
    return result;
  }

  public String originSqlImage() {
    return binding
        .dsl()
        .fetchSingle(
            "SELECT (to_jsonb(t) || jsonb_build_object('_original_xmin', t.xmin::text))::text "
                + "AS image FROM game_session_original_new_capacity_origin t")
        .get("image", String.class);
  }

  public void removeOriginMarkerForFault() {
    var row =
        binding
            .dsl()
            .fetchSingle(
                "SELECT tenant_gameplay_tag,admission_attempt_id FROM game_session_original_new_capacity_origin");
    String key =
        "session:game:capacity-origin:{"
            + row.get("tenant_gameplay_tag", String.class)
            + "}:"
            + row.get("admission_attempt_id", java.util.UUID.class);
    if (administration.sync().pttl(ascii(key)) != -1L
        || administration.sync().del(ascii(key)) != 1L) {
      throw new IllegalStateException("Expected one installed persistent origin marker");
    }
  }

  public void corruptOriginDigestForFault() {
    var row =
        binding
            .dsl()
            .fetchSingle(
                "SELECT tenant_gameplay_tag,admission_attempt_id FROM game_session_original_new_capacity_origin");
    String key =
        "session:game:capacity-origin:{"
            + row.get("tenant_gameplay_tag", String.class)
            + "}:"
            + row.get("admission_attempt_id", java.util.UUID.class);
    administration.sync().hset(ascii(key), ascii("origin"), ascii("sha256:" + "0".repeat(64)));
  }

  public void handoffReceivingOrigin() throws Exception {
    handoffReceivingOrigin(OriginHandoffFault.NONE, null);
  }

  public void handoffReceivingOriginAfterLostConfirmation() throws Exception {
    handoffReceivingOrigin(OriginHandoffFault.AFTER_COMPLETION, null);
  }

  public void handoffReceivingOriginAfterLostConfirmation(
      java.util.concurrent.Callable<Void> beforeRecovery) throws Exception {
    handoffReceivingOrigin(OriginHandoffFault.AFTER_COMPLETION, beforeRecovery);
  }

  public void handoffReceivingOriginAfterFailedCapture() throws Exception {
    handoffReceivingOrigin(OriginHandoffFault.BEFORE_CAPTURE, null);
  }

  private enum OriginHandoffFault {
    NONE,
    BEFORE_CAPTURE,
    AFTER_COMPLETION
  }

  private void handoffReceivingOrigin(
      OriginHandoffFault fault, java.util.concurrent.Callable<Void> beforeRecovery)
      throws Exception {
    var fail = new java.util.concurrent.atomic.AtomicBoolean(fault != OriginHandoffFault.NONE);
    var sql = binding.dsl();
    var transferSql =
        fault != OriginHandoffFault.NONE
            ? org.jooq.impl.DSL.using(
                sql.configuration()
                    .deriveAppending(
                        new org.jooq.impl.DefaultExecuteListener() {
                          @Override
                          public void executeStart(org.jooq.ExecuteContext context) {
                            var query = context.sql();
                            if (fault == OriginHandoffFault.BEFORE_CAPTURE
                                && query != null
                                && query.contains(
                                    "INSERT INTO game_session_capacity_origin_transfer_item")
                                && fail.compareAndSet(true, false)) {
                              throw new IllegalStateException(
                                  "Controlled failure before origin capture");
                            }
                            if (fault == OriginHandoffFault.AFTER_COMPLETION
                                && fail.get()
                                && query != null
                                && query.contains("JOIN game_session_region_runtime_status r")
                                && sql.fetchExists(
                                    org.jooq
                                        .impl
                                        .DSL
                                        .selectOne()
                                        .from("game_session_region_owner_transfer")
                                        .where("state='COMPLETED'"))
                                && fail.compareAndSet(true, false)) {
                              throw new IllegalStateException(
                                  "Controlled loss of completed origin observation");
                            }
                          }
                        }))
            : sql;
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(transferSql, CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var origins = new CanonicalGameplayCapacityOriginTransferRepository(repository);
    var originReceiver =
        new CanonicalGameplayControlledOriginTransferObservationFixture().receiver(origins, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            transferSql, CLOCK, repository, originExecutionOwner(CLOCK), receiver, originReceiver);
    var original = regionInstallation;
    administration.sync().pexpire(ascii(original.grant.key()), 0);
    var successor = composeRegionLeaseOwner("final-owner-handoff");
    CanonicalGameplayRegionLeaseOwner.Installation installed;
    if (fault == OriginHandoffFault.BEFORE_CAPTURE) {
      var beforeOwner = sql.fetch("SELECT * FROM game_session_region_runtime_status");
      var unconfirmed =
          org.junit.jupiter.api.Assertions.assertThrows(
              CanonicalGameplayRegionLeaseOwner.FrozenTransferUnconfirmed.class,
              () ->
                  successor.installForTransition(
                      null,
                      original.transitionId,
                      original.worldRequest,
                      transfer,
                      CLOCK.millis() + 5000));
      org.assertj.core.api.Assertions.assertThat(fail).isFalse();
      var frozen = sql.fetchSingle("SELECT * FROM game_session_region_owner_transfer");
      org.assertj.core.api.Assertions.assertThat(frozen.get("state", String.class))
          .isEqualTo("FROZEN");
      org.assertj.core.api.Assertions.assertThat(
              sql.fetch("SELECT * FROM game_session_capacity_origin_transfer_item"))
          .isEmpty();
      org.assertj.core.api.Assertions.assertThat(
              sql.fetch("SELECT * FROM game_session_region_runtime_status"))
          .isEqualTo(beforeOwner);
      byte[] leaseKey = ascii(original.grant.key());
      byte[] retainedGrant = administration.sync().get(leaseKey);
      org.assertj.core.api.Assertions.assertThat(retainedGrant).isNotEmpty();
      String retainedCorrelation =
          CanonicalGameplayIssuerMemberV2Codec.sha256(retainedGrant).substring("sha256:".length());
      org.assertj.core.api.Assertions.assertThat(retainedCorrelation)
          .isNotEqualTo(original.grant.tokenCorrelation());
      installed = successor.resumeFrozenTransfer(unconfirmed, CLOCK.millis() + 5000);
      org.assertj.core.api.Assertions.assertThat(installed.grant.tokenCorrelation())
          .isEqualTo(retainedCorrelation);
      org.assertj.core.api.Assertions.assertThat(administration.sync().get(leaseKey))
          .containsExactly(retainedGrant);
      var completed = sql.fetchSingle("SELECT * FROM game_session_region_owner_transfer");
      org.assertj.core.api.Assertions.assertThat(completed.get("state", String.class))
          .isEqualTo("COMPLETED");
      org.assertj.core.api.Assertions.assertThat(completed.get("transfer_id", UUID.class))
          .isEqualTo(frozen.get("transfer_id", UUID.class));
    } else if (fault == OriginHandoffFault.AFTER_COMPLETION) {
      var unconfirmed =
          org.junit.jupiter.api.Assertions.assertThrows(
              CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed.class,
              () ->
                  successor.installForTransition(
                      null,
                      original.transitionId,
                      original.worldRequest,
                      transfer,
                      CLOCK.millis() + 5000));
      org.assertj.core.api.Assertions.assertThat(fail).isFalse();
      var before = sql.fetchSingle("SELECT * FROM game_session_region_owner_transfer");
      var retainedItems = sql.fetch("SELECT * FROM game_session_capacity_origin_transfer_item");
      org.assertj.core.api.Assertions.assertThat(before.get("state", String.class))
          .isEqualTo("COMPLETED");
      if (beforeRecovery != null) beforeRecovery.call();
      byte[] leaseKey = ascii(original.grant.key());
      byte[] retainedGrant = administration.sync().get(leaseKey);
      long retainedExpiry = administration.sync().pexpiretime(leaseKey);
      org.assertj.core.api.Assertions.assertThat(retainedGrant).isNotEmpty();
      org.assertj.core.api.Assertions.assertThat(retainedExpiry).isGreaterThan(CLOCK.millis());
      String retainedCorrelation =
          CanonicalGameplayIssuerMemberV2Codec.sha256(retainedGrant).substring("sha256:".length());
      org.assertj.core.api.Assertions.assertThat(retainedCorrelation)
          .isEqualTo(before.get("new_lease_correlation", String.class));
      installed = successor.resumeCompletedTransfer(unconfirmed, CLOCK.millis() + 5000);
      org.assertj.core.api.Assertions.assertThat(installed.grant.tokenCorrelation())
          .isEqualTo(retainedCorrelation);
      org.assertj.core.api.Assertions.assertThat(administration.sync().get(leaseKey))
          .containsExactly(retainedGrant);
      org.assertj.core.api.Assertions.assertThat(administration.sync().pexpiretime(leaseKey))
          .isEqualTo(retainedExpiry);
      org.assertj.core.api.Assertions.assertThat(
              sql.fetchSingle("SELECT * FROM game_session_region_owner_transfer"))
          .isEqualTo(before);
      org.assertj.core.api.Assertions.assertThat(
              sql.fetch("SELECT * FROM game_session_capacity_origin_transfer_item"))
          .isEqualTo(retainedItems);
    } else {
      installed =
          successor.installForTransition(
              null, original.transitionId, original.worldRequest, transfer, CLOCK.millis() + 5000);
    }
    var successorRegion = new CanonicalGameplayRegionBindingBridgeOwner(successor, sources.entity);
    regionInstallation = installed;
    region = successorRegion;
    regionLeases = successor;
  }

  public Candidate candidate() {
    return binding.candidate();
  }

  /** Runs the readiness check that precedes issuer preparation on a returning PLAY. */
  public void awaitRestart(long millis) {
    restartedCustody.awaitRestart(
        regionInstallation.source,
        regionInstallation.status.regionEpoch(),
        io.grpc.Deadline.after(millis, TimeUnit.MILLISECONDS));
  }

  /** A fresh process has no PLAY installation. Its scheduler can win the lease before PLAY. */
  public void withSchedulerFirstAfterRestart(
      java.util.concurrent.Callable<Void> beforeActivation,
      java.util.concurrent.Callable<Void> play)
      throws Exception {
    var prior = regionInstallation;
    var source = prior.source;
    var scope =
        CommandRegion.newBuilder()
            .setTenantId(source.tenantId().toString())
            .setGameInstanceId(source.gameInstanceId().toString())
            .setRegionId(source.regionId().toString())
            .build();
    var connections = new LettuceConnectionFactory(schedulerRedis);
    connections.afterPropertiesSet();
    var recovery = org.mockito.Mockito.mock(RegionCommands.Recovery.class);
    try (var scheduler = new RegionalLeaseOwner(new StringRedisTemplate(connections), recovery)) {
      administration.sync().pexpire(ascii(prior.grant.key()), 0);
      var lease = scheduler.acquire(scope, prior.status.regionEpoch(), 60000).orElseThrow();
      var installedOwner =
          RegionOwner.newBuilder()
              .setRegion(scope)
              .setRegionEpoch(prior.status.regionEpoch())
              .setExecutorFence(UUID.randomUUID().toString())
              .setOwnerCount(2)
              .build();
      org.mockito.Mockito.when(
              recovery.active(installedOwner, lease.correlation(), "after-restart"))
          .thenReturn(true);
      var repository =
          new CanonicalGameplayRegionOwnerTransferRepository(binding.dsl(), CLOCK, tags);
      var receiver =
          new CanonicalGameplayControlledRegionTransferObservationFixture()
              .receiver(repository, tags);
      var execution =
          new CanonicalGameplayOriginalNewCapacityExecutionOwner(
              binding.dsl(), coordination, scripts, CLOCK, tags);
      var transfers =
          new CanonicalGameplayRegionOwnerTransferCoordinator(
              binding.dsl(), CLOCK, repository, execution, receiver);
      regionLeases = composeRegionLeaseOwner("after-restart").scheduledBy(scheduler);
      region = new CanonicalGameplayRegionBindingBridgeOwner(regionLeases, sources.entity);
      try (var custody = new OrdinaryGameplayRegionCustody(regionLeases, transfers, CLOCK)) {
        restartedCustody = custody;
        schedulerLease = lease;
        beforeActivation.call();
        lease.activated(installedOwner);
        play.call();
        var installed =
            custody
                .serving(
                    new OrdinaryGameplayRegionCustody.Region(
                        source.tenantId(), source.gameInstanceId(), source.regionId()))
                .orElseThrow();
        custody.admitted(installed);
        if (!lease.current() || !installed.grant.tokenCorrelation().equals(lease.correlation())) {
          throw new IllegalStateException("PLAY replaced the scheduler lease");
        }
      } finally {
        restartedCustody = null;
        schedulerLease = null;
        lease.retire();
      }
    } finally {
      connections.destroy();
    }
  }

  /** Replaces the original executor through the real acquire and transfer protocol. */
  public void handoffOriginalRegion(long deadline) throws Exception {
    var repository = new CanonicalGameplayRegionOwnerTransferRepository(binding.dsl(), CLOCK, tags);
    var receiver =
        new CanonicalGameplayControlledRegionTransferObservationFixture()
            .receiver(repository, tags);
    var executionOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            binding.dsl(), coordination, scripts, CLOCK, tags);
    var transfer =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            binding.dsl(), CLOCK, repository, executionOwner, receiver);
    var original = regionInstallation;
    var successor = composeRegionLeaseOwner("final-owner-handoff");
    if (CLOCK.millis() >= deadline)
      throw new IllegalStateException("Region handoff deadline elapsed");
    administration.sync().pexpire(ascii(original.grant.key()), 0);
    regionInstallation =
        successor.installForTransition(
            null, original.transitionId, original.worldRequest, transfer, deadline);
    region = new CanonicalGameplayRegionBindingBridgeOwner(successor, sources.entity);
    regionLeases = successor;
  }

  private CanonicalGameplayRegionLeaseOwner composeRegionLeaseOwner(String instanceId) {
    return CanonicalGameplayRegionLeaseOwnerFactory.compose(
        binding.dsl(),
        coordination,
        coordinationUri,
        scripts,
        CanonicalGameplayOriginalNewFinalAdmissionCompositionFixture::controlledRegionIncarnation,
        sources.resolver,
        new RuntimeIdentity(
            "game-session-service",
            instanceId,
            "localhost",
            Instant.now(),
            "test",
            "test",
            "controlled-test-image"),
        Duration.ofSeconds(30),
        CLOCK);
  }

  public Target target() {
    return binding.target();
  }

  public java.math.BigInteger generation() {
    return binding.generation();
  }

  public UUID decisionId() {
    return binding.transitionId();
  }

  public DSLContext dsl() {
    return binding.dsl();
  }

  public int finalReadCalls() {
    return finalReadCalls.get();
  }

  public byte[] physicalSession() {
    return administration.sync().get(ascii(candidateInstallation.sessionKey()));
  }

  /** Retains the exact precharge for the original Account request. */
  public void prechargeCapacityForControlledRecovery(
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
      Clock prechargeClock) {
    prepareCapacityForControlledRecovery(request, prechargeClock, false);
  }

  /** Claims the exact creating send before controlled delay of the original Account request. */
  public void claimCapacitySendForControlledRecovery(
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
      Clock prechargeClock) {
    prepareCapacityForControlledRecovery(request, prechargeClock, true);
  }

  private void prepareCapacityForControlledRecovery(
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
      Clock prechargeClock,
      boolean claimSend) {
    var source =
        new CanonicalGameplayBindingInventoryRepository(binding.dsl())
            .readOriginalNewFinalAdmissionSource(decision);
    var owner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            binding.dsl(), coordination, scripts, prechargeClock, tags);
    long deadline = prechargeClock.millis() + 5_000L;
    var selectedOwner = owner.requireRequestBinding(source, request, deadline);
    var retained = owner.precharge(source, request, selectedOwner, deadline);
    if (retained != null && retained.accountDenial() != null) {
      throw new IllegalStateException("Exact retained capacity charge is terminally denied");
    }
    if (claimSend
        && owner.authorizeAccountSend(source, request, selectedOwner, deadline)
            != net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition
                .AUTHORIZE_NEW) {
      throw new IllegalStateException("Expected a newly claimed exact Account send");
    }
  }

  /** Actual Account commit and a test-owned attempt to replace the unsettled selected owner. */
  public OwnerMovementFault commitBeforeOwnerReplacement(
      net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient client,
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request request,
      long deadline) {
    var source =
        new CanonicalGameplayBindingInventoryRepository(binding.dsl())
            .readOriginalNewFinalAdmissionSource(decision);
    var executionOwner =
        new CanonicalGameplayOriginalNewCapacityExecutionOwner(
            binding.dsl(), coordination, scripts, CLOCK, tags);
    var selected = executionOwner.requireRequestBinding(source, request, deadline);
    executionOwner.precharge(source, request, selected, deadline);
    var result =
        client.commitWithOwnedSendBoundary(
            request,
            deadline,
            (wall, monotonic) ->
                executionOwner.claimAccountSend(source, request, selected, wall, monotonic));
    var identity = source.candidate().bindingIdentity();
    return new OwnerMovementFault(
        result,
        () -> {
          int updated =
              binding
                  .dsl()
                  .execute(
                      "UPDATE game_session_region_runtime_status SET executor_fence = executor_fence + 1"
                          + " WHERE tenant_id = ? AND game_instance_id = ? AND region_id = ?",
                      identity.tenantId(),
                      identity.gameInstanceId(),
                      identity.regionId());
          if (updated != 1) {
            throw new AssertionError("Expected the owner replacement to update exactly one row");
          }
        });
  }

  public record OwnerMovementFault(
      net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result reservation,
      Runnable replaceOwner) {}

  /** Read-only images of the isolated fixture's actual admission SQL and Redis state. */
  public java.util.Map<String, String> capacityStateImage() {
    var result = new java.util.TreeMap<String, String>();
    for (String table :
        java.util.List.of(
            "game_session_canonical_binding_transition",
            "game_session_capacity_evidence_charge",
            "game_session_original_new_capacity_execution",
            "game_session_region_runtime_status")) {
      String rows =
          binding
              .dsl()
              .fetch(
                  "SELECT (to_jsonb(t) || jsonb_build_object('_xmin', t.xmin::text))::text AS image FROM "
                      + table
                      + " t ORDER BY 1")
              .getValues("image", String.class)
              .toString();
      result.put(
          "sql:" + table,
          net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution.sha256(
              rows.getBytes(StandardCharsets.UTF_8)));
    }
    var commands = administration.sync();
    for (byte[] key : commands.keys("*")) {
      result.put(
          // ISO-8859-1 maps each byte to one char, so distinct non-UTF-8 keys stay distinct.
          "redis:" + new String(key, StandardCharsets.ISO_8859_1),
          net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution.sha256(
              CanonicalGameplayOriginalNewFinalAdmissionPhysicalImageFixture.image(commands, key)));
    }
    return java.util.Map.copyOf(result);
  }

  /** Exact owner tokens for this isolated fixture's region lease keys, excluding renewal TTL. */
  public java.util.Map<String, String> accountAdmissionFenceImage() {
    var result = new java.util.TreeMap<String, String>();
    for (String table :
        java.util.List.of(
            "game_session_canonical_account_coverage_control",
            "game_session_canonical_account_admission_fence_intent",
            "game_session_canonical_account_admission_fence_intent_cohort_row",
            "game_session_canonical_account_admission_fence_intent_barrier_target",
            "game_session_account_fence_final_observation")) {
      String rows =
          binding
              .dsl()
              .fetch(
                  "SELECT (to_jsonb(t) || jsonb_build_object('_xmin', t.xmin::text))::text AS image FROM "
                      + table
                      + " t ORDER BY 1")
              .getValues("image", String.class)
              .toString();
      result.put(
          "sql:" + table,
          net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution.sha256(
              rows.getBytes(StandardCharsets.UTF_8)));
    }
    return java.util.Map.copyOf(result);
  }

  public java.util.Map<String, String> capacityLeaseOwnerImage() {
    var result = new java.util.TreeMap<String, String>();
    var commands = administration.sync();
    for (byte[] key : commands.keys("tick-executor-lease:*")) {
      byte[] token = commands.get(key);
      if (token == null)
        throw new IllegalStateException("Region lease disappeared during owner readback");
      result.put(
          new String(key, StandardCharsets.ISO_8859_1),
          new String(token, StandardCharsets.US_ASCII));
    }
    return java.util.Map.copyOf(result);
  }

  /** Controlled TTL-only fault used to prove the composition image observes absolute expiry. */
  public String setPhysicalSessionExpiryForFault() {
    var commands = administration.sync();
    byte[] key = ascii(candidateInstallation.sessionKey());
    long expiresAt = Math.addExact(CLOCK.millis(), 60_000L);
    if (commands.pexpiretime(key) != -1L
        || !commands.pexpireat(key, expiresAt)
        || commands.pexpiretime(key) != expiresAt)
      throw new IllegalStateException(
          "Expected a persistent candidate with only its expiry changed");
    return "redis:" + candidateInstallation.sessionKey();
  }

  /** Controlled post-retention serving loss only, not proof of actual runtime teardown ordering. */
  public void removeServingIndexesAfterCapacityRetentionForFault() {
    String state =
        binding
            .dsl()
            .fetchSingle(
                "SELECT execution.status FROM game_session_canonical_binding_transition transition"
                    + " JOIN game_session_original_new_capacity_execution execution ON"
                    + " execution.execution_digest ="
                    + " transition.original_new_capacity_execution_digest"
                    + " WHERE transition.transition_id = ? AND execution.status = 'COMMITTED'",
                decisionId())
            .get(0, String.class);
    if (!"COMMITTED".equals(state))
      throw new IllegalStateException("Immutable actual outcome must precede this fixture fault");
    var commands = administration.sync();
    byte[] sessionId = ascii(candidateInstallation.candidate().bindingIdentity().sessionId());
    commands.del(
        new byte[][] {
          ascii(candidateInstallation.sessionKey()),
          ascii(candidateInstallation.characterIndexKey())
        });
    commands.srem(ascii(candidateInstallation.accountTenantIndexKey()), sessionId);
    commands.srem(ascii(candidateInstallation.tenantIndexKey()), sessionId);
  }

  public void expirePrivateRegionGrantForFault() {
    administration.sync().pexpire(ascii(regionInstallation.grant.key()), 0);
  }

  public void removeInitialBarrierForFault() {
    administration.sync().del(new byte[][] {ascii(initialBarrierKey)});
  }

  public boolean initialBarrierAbsent() {
    return administration.sync().exists(ascii(initialBarrierKey)) == 0L;
  }

  public record Receipt(
      UUID transitionId,
      long admissionAtMillis,
      long continuityExpiresAtMillis,
      long canonicalSessionDurationMillis,
      String finalSessionSha256) {}

  private final class FinalReadCounter implements ServerInterceptor {
    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call,
        io.grpc.Metadata headers,
        ServerCallHandler<ReqT, RespT> next) {
      finalReadCalls.incrementAndGet();
      return next.startCall(call, headers);
    }
  }

  /** Controlled stable deployment source; never used to reconstruct a private region grant. */
  private static CanonicalGameplayRegionIncarnationSource.StableEvidence
      controlledRegionIncarnation(CanonicalGameplayRegionIncarnationSource.RegionScope scope) {
    var deployment =
        new CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence(
            "controlled-final-region",
            "generation-1",
            List.of("node-a"),
            "redis-build-1",
            "registry-v1",
            "sha256:" + "a".repeat(64),
            "READY",
            "boot-1",
            "startup-1",
            "storage-1",
            "aof-1");
    return CanonicalGameplayRegionIncarnationSource.StableEvidence.fromCurrentSource(
        scope,
        "controlled-final-region-attestor",
        "b".repeat(64),
        deployment,
        "c".repeat(64),
        "d".repeat(64),
        true,
        "controlled-non-reset-profile-v1",
        "e".repeat(64),
        true,
        "f".repeat(64),
        true,
        "1".repeat(64));
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  @Override
  public void close() throws Exception {
    try {
      if (server != null) {
        server.shutdownNow();
        if (!server.awaitTermination(5, TimeUnit.SECONDS))
          throw new IllegalStateException("GS final server teardown timed out");
      }
    } finally {
      try {
        if (sources != null) sources.close();
      } finally {
        try {
          if (binding != null) binding.close();
        } finally {
          try {
            if (administration != null) administration.close();
          } finally {
            try {
              if (coordination != null) coordination.shutdown();
            } finally {
              try {
                if (administrator != null) administrator.shutdown();
              } finally {
                redis.stop();
              }
            }
          }
        }
      }
    }
  }
}
