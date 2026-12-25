package net.firedevops.firemud.accountservice.service.session;

import com.google.protobuf.Empty;
import com.google.protobuf.StringValue;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.BindableService;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import net.firedevops.firemud.account.v1.ReadinessReceiverLocalIdentity;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessProbeOwnerWorkloadGuard;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtReadinessTrustBinding.PeerIdentity;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository.ReadinessProbePlan;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.StorageUnavailableException;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository.TrustFence;
import net.firedevops.firemud.accountservice.service.session.AccountFixtureJwtReadinessProbeEngine.ProtectedObservation;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessProbeOwnerSelector.LocalIdentity;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessReceiverInvocationPort.ReceiverUnavailableException;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One-shot signer-readiness delivery through the actual Account and Game Session listeners. The
 * supplied scope decides whether it serves an ordinary deployment or the installed fixture.
 */
public final class AccountInstalledFixtureReadiness {
  public static final String ENABLED = "FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED";
  public static final String PROFILE =
      "installed-play-kind & !prod & !production & !isolated-checkout-receiving";
  private static final String ACCOUNT = "account-service";
  private static final String SERVICE = "account.v1.AccountFixtureReadinessDeliveryService";
  public static final String DELIVERY_METHOD = SERVICE + "/DeliverCurrentPlan";
  private static final Context.Key<PeerIdentity> HARNESS = Context.key("account-fixture-harness");
  private static final MethodDescriptor<StringValue, Empty> DELIVERY =
      MethodDescriptor.<StringValue, Empty>newBuilder()
          .setType(MethodDescriptor.MethodType.UNARY)
          .setFullMethodName(DELIVERY_METHOD)
          .setRequestMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
          .setResponseMarshaller(ProtoUtils.marshaller(Empty.getDefaultInstance()))
          .build();

  private final AccountJwtReadinessProbeService probes;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "The injected readiness repository owns the shared database connection.")
  private final AccountJwtReadinessProbeRepository repository;

  private final AccountJwtValidatorInventorySource inventory;
  private final AccountJwtJwksTrustedSource jwks;
  private final AccountJwtSignerMaterializerTrustBinding materializer;
  private final AccountJwtReadinessTrustBinding readiness;
  private final TransactionTemplate transaction;
  private final LocalPod pod;
  private final BooleanSupplier serving;
  private final AccountSignerReadinessScope scope;
  private final Path certificate;
  private final Clock clock = Clock.systemUTC();
  private final AccountJwtReadinessProbeOwnerProtoMapper mapper =
      new AccountJwtReadinessProbeOwnerProtoMapper();
  private final AccountFixtureReadinessReceiverRouter router;
  private final AccountFixtureJwtReadinessReceiverGrpcService.ObservationVerifier verifier;

  public AccountInstalledFixtureReadiness(
      AccountSignerReadinessScope scope,
      AccountJwtReadinessProbeService probes,
      AccountJwtReadinessProbeRepository repository,
      AccountJwtValidatorInventorySource inventory,
      AccountJwtJwksTrustedSource jwks,
      AccountJwtSignerMaterializerTrustBinding materializer,
      AccountJwtReadinessTrustBinding readiness,
      TransactionTemplate transaction,
      LocalPod pod,
      BooleanSupplier serving,
      Path certificate,
      Path privateKey,
      Path ca,
      int controlUiTenantLimit)
      throws IOException, GeneralSecurityException {
    this.scope = scope;
    this.probes = probes;
    this.repository = repository;
    this.inventory = inventory;
    this.jwks = jwks;
    this.materializer = materializer;
    this.readiness = readiness;
    this.transaction = new TransactionTemplate(transaction.getTransactionManager(), transaction);
    this.pod = pod;
    this.serving = serving;
    this.certificate = certificate;
    var accountTls =
        GrpcSslContexts.forClient()
            .trustManager(ca.toFile())
            .keyManager(certificate.toFile(), privateKey.toFile())
            .build();
    var account =
        new AccountFixtureOwnPodInvocationPort(
            new AccountFixtureOwnPodReadinessClient(accountTls, clock),
            this::requireServing,
            target -> {
              var local = observeLocal();
              if (!target.podUid().equals(local.identity().getPodUid())
                  || !target.podIp().equals(local.identity().getPodIp())
                  || !target
                      .inventorySnapshotDigest()
                      .equals(local.identity().getSourceInventoryDigest())) {
                throw unavailable();
              }
              return local.identity();
            });
    var gameSession =
        new AccountFixtureGameSessionReadinessClient(
            this::requireServing,
            pod.namespace(),
            "game-session-service." + pod.namespace() + ".svc.cluster.local",
            certificate,
            privateKey,
            ca);
    router = new AccountFixtureReadinessReceiverRouter(account, gameSession);
    verifier =
        (selector, compact, wire) -> {
          var keyCache =
              new AccountPublicJwksCache(
                  jwks, observeLocal().observation().source(), clock, Duration.ofSeconds(60));
          var crypto =
              new AccountFixtureJwtReadinessProbeCrypto(
                  new AccountAsymmetricJwtVerifier(keyCache, clock), controlUiTenantLimit);
          return new AccountFixtureJwtReadinessProbeEngine(
                  probes, materializer, () -> observeLocal().observation(), crypto, clock)
              .verify(selector, compact, wire);
        };
  }

  public BindableService ownReceiver(AccountJwtJwksApiBinding api) {
    var guard = new AccountJwtReadinessProbeOwnerWorkloadGuard(materializer, api, pod.namespace());
    return () -> AccountFixtureJwtReadinessReceiverGrpcService.bindFixture(guard, mapper, verifier);
  }

  public BindableService deliveryReceiver() {
    return () ->
        ServerInterceptors.intercept(
            ServerServiceDefinition.builder(SERVICE)
                .addMethod(DELIVERY, ServerCalls.asyncUnaryCall(this::deliver))
                .build(),
            new io.grpc.ServerInterceptor() {
              @Override
              public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                  ServerCall<ReqT, RespT> call,
                  Metadata headers,
                  ServerCallHandler<ReqT, RespT> next) {
                return authenticateHarness(call, headers, next);
              }
            });
  }

  private <ReqT, RespT> ServerCall.Listener<ReqT> authenticateHarness(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    PeerIdentity peer;
    try {
      requireServing();
      if (!(call.getAttributes().get(Grpc.TRANSPORT_ATTR_LOCAL_ADDR)
              instanceof InetSocketAddress listener)
          || listener.getPort() != pod.port()) {
        throw unavailable();
      }
      var tls = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
      peer = AccountJwtReadinessTrustBinding.identifyPeer(tls.getPeerCertificates());
      requireHarness(peer);
    } catch (IOException | RuntimeException denied) {
      call.close(Status.PERMISSION_DENIED, new Metadata());
      return new ServerCall.Listener<>() {};
    }
    return Contexts.interceptCall(Context.current().withValue(HARNESS, peer), call, headers, next);
  }

  private AccountJwtReadinessTrustBinding.Binding requireHarness(PeerIdentity peer) {
    requireServing();
    var expected = readiness.current().orElseThrow(AccountInstalledFixtureReadiness::unavailable);
    scope.requireHarnessBinding(expected);
    if (peer == null
        || !pod.namespace().equals(expected.namespace())
        || !peer.uri()
            .equals("spiffe://firemud/ns/" + pod.namespace() + "/sa/account-jwt-readiness-harness")
        || !expected.matches(peer)) {
      throw unavailable();
    }
    return expected;
  }

  /** Maintains the bounded plan lifecycle before any authenticated caller claims delivery. */
  public void maintainPlan() {
    try {
      requireServing();
      var state = currentOperation();
      try {
        var plan = probes.readCurrentPlan(state.binding(), state.fence(), state.operationId());
        if (clock.instant().getEpochSecond() >= plan.expiresAtEpochSecond()) {
          probes.expireAndClean(state.binding(), state.fence(), state.operationId());
        }
      } catch (AccountJwtReadinessProbeRepository.MissingPlanException missing) {
        // The fixture releases Game Session after JWKS prepublication. Planning before its
        // rollout completes would bind the one-shot plan to superseded Kubernetes revisions.
        probes.planCurrentWithReadyInventory(state.binding(), state.fence());
      }
    } catch (RuntimeException notReady) {
      // The exact protected inputs or prepublication may not have converged yet.
      org.slf4j.LoggerFactory.getLogger(AccountInstalledFixtureReadiness.class)
          .debug("Installed signer readiness planning unavailable: {}", notReady.getClass());
    }
  }

  private void deliver(StringValue request, StreamObserver<Empty> response) {
    boolean claimTransactionStarted = false;
    String phase = "current-operation";
    try {
      if (!request.getUnknownFields().asMap().isEmpty()
          || !request
              .getValue()
              .matches(
                  "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}:[0-9a-f]{64}")) {
        response.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        return;
      }
      var state = currentOperation();
      phase = "current-validator-inventory";
      var local = observeLocal(state);
      phase = "delivery-preconditions";
      var plan = local.plan();
      if (!request.getValue().equals(plan.operationId() + ":" + plan.planDigest())) {
        throw unavailable();
      }
      router.requireAvailable();
      var peer = HARNESS.get();
      var harness = requireHarness(peer);
      phase = "claim-delivery";
      claimTransactionStarted = true;
      var claim =
          transaction.execute(ignored ->
              repository.claimSingleDelivery(
                  state.binding(),
                  state.fence(),
                  plan,
                  harness,
                  peer,
                  Instant.ofEpochSecond(clock.instant().getEpochSecond())));
      phase = "issue-and-observe-delivery";
      var entries =
          probes.issueProtectedFixturePlan(
              state.binding(), state.fence(), state.operationId(), claim, router);
      if (entries.isEmpty()
          || entries.stream().anyMatch(entry -> entry.verificationReceipt().isEmpty())) {
        throw unavailable();
      }
      response.onNext(Empty.getDefaultInstance());
      response.onCompleted();
    } catch (RuntimeException unavailable) {
      org.slf4j.LoggerFactory.getLogger(AccountInstalledFixtureReadiness.class)
          .warn(
              "Installed readiness delivery failed phase={} error={}",
              phase,
              unavailable.getClass().getName());
      response.onError(
          deliveryFailureStatus(claimTransactionStarted, unavailable).asRuntimeException());
    }
  }

  static Status deliveryFailureStatus(boolean claimTransactionStarted, RuntimeException failure) {
    // Once the claim transaction is entered, even a storage failure can be ambiguous.
    return !claimTransactionStarted && isStorageUnavailable(failure)
        ? Status.UNAVAILABLE
        : Status.FAILED_PRECONDITION;
  }

  private Operation currentOperation() {
    var protectedBinding =
        materializer.current().orElseThrow(AccountInstalledFixtureReadiness::unavailable);
    if (!pod.namespace().equals(protectedBinding.namespace())) throw unavailable();
    var binding = protectedBinding.accountBinding();
    var fence =
        new TrustFence(
            protectedBinding.expectedClusterIncarnationUid(),
            protectedBinding.expectedNamespaceUid(),
            protectedBinding.bindingDigest(),
            protectedBinding.configRevision());
    var context = probes.readCurrentInventoryObservationContext(binding, fence);
    return new Operation(binding, fence, context.operationId());
  }

  private LocalEvidence observeLocal() {
    return observeLocal(currentOperation());
  }

  private LocalEvidence observeLocal(Operation operation) {
    requireServing();
    var context =
        probes.readCurrentInventoryObservationContext(
            operation.binding(), operation.fence(), operation.operationId());
    var plan =
        probes.readCurrentPlan(operation.binding(), operation.fence(), operation.operationId());
    var observation = inventory.observe(context);
    if (!plan.validatorInventoryComplete()
        || !observation.namespace().equals(pod.namespace())
        || !plan.inventorySnapshotDigest().filter(observation.digest()::equals).isPresent()) {
      throw unavailable();
    }
    var validator =
        observation.validators().stream()
            .filter(value -> ACCOUNT.equals(value.validatorId()))
            .findFirst()
            .orElseThrow(AccountInstalledFixtureReadiness::unavailable);
    // This installed fixture has exactly one Account owner and only that Pod's serving key.
    var podObservation = validator.pods().getFirst();
    var localLeaf = localServingLeaf();
    if (validator.pods().size() != 1
        || !pod.uid().equals(podObservation.uid())
        || !pod.ip().equals(podObservation.podIp())
        || podObservation.endpoint().getPort() != pod.port()
        || !localLeaf.uri().equals(podObservation.receiverServiceUri())
        || !localLeaf.spkiSha256().equals(podObservation.leafSpkiSha256())) {
      throw unavailable();
    }
    var source = jwks.sourceIdentity();
    var snapshot = jwks.load();
    if (!source.equals(snapshot.sourceIdentity())) throw unavailable();
    var digest = sha256(snapshot.jwksBytes());
    var identity =
        mapper
            .toReceiverMetadataResponse(
                plan, observation, validator, podObservation, snapshot.sourceIdentity(), digest)
            .getCurrentIdentity();
    var localIdentity =
        new LocalIdentity(
            identity.getValidatorId(),
            identity.getDeploymentUid(),
            identity.getPodUid(),
            identity.getPodIp(),
            identity.getDirectPodEndpoint(),
            identity.getCanonicalServiceUri(),
            identity.getImage(),
            identity.getVerifierConfigSha256(),
            identity.getApplicabilityMatrixDigest(),
            identity.getSourceInventoryRevision(),
            identity.getSourceInventoryDigest(),
            identity.getServerLeafSpkiSha256());
    return new LocalEvidence(
        plan, identity, new ProtectedObservation(localIdentity, snapshot.sourceIdentity(), digest));
  }

  private PeerIdentity localServingLeaf() {
    try (var input = Files.newInputStream(certificate)) {
      var chain = CertificateFactory.getInstance("X.509").generateCertificates(input);
      return AccountJwtReadinessTrustBinding.identifyPeer(chain.toArray(Certificate[]::new));
    } catch (IOException | GeneralSecurityException invalid) {
      throw unavailable();
    }
  }

  public void requireServing() {
    if (!serving.getAsBoolean()) throw unavailable();
    scope.requireCurrent();
  }

  /** Authenticates the current selected Pod behind a workload RPC on this listener. */
  public void requireReceiverPeer(String validatorId, int listenerPort, PeerIdentity peer) {
    requireServing();
    if (listenerPort != pod.port()
        || peer == null
        || !("spiffe://firemud/ns/" + pod.namespace() + "/sa/" + validatorId).equals(peer.uri())) {
      throw unavailable();
    }
    var operation = currentOperation();
    var context =
        probes.readCurrentInventoryObservationContext(
            operation.binding(), operation.fence(), operation.operationId());
    var plan =
        probes.readCurrentPlan(operation.binding(), operation.fence(), operation.operationId());
    var observed = inventory.observe(context);
    if (!plan.validatorInventoryComplete()
        || plan.inventorySnapshotDigest().filter(observed.digest()::equals).isEmpty()
        || observed.validators().stream()
            .filter(validator -> validatorId.equals(validator.validatorId()))
            .flatMap(validator -> validator.pods().stream())
            .noneMatch(candidate ->
                peer.uri().equals(candidate.receiverServiceUri())
                    && peer.spkiSha256().equals(candidate.leafSpkiSha256()))) {
      throw unavailable();
    }
  }

  /** Classifies only recognized storage outages, never a fixture identity mismatch. */
  public static boolean isStorageUnavailable(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
      if (cause instanceof StorageUnavailableException
          || cause instanceof CannotCreateTransactionException
          || cause instanceof DataAccessResourceFailureException
          || (cause instanceof SQLException sql
              && sql.getSQLState() != null
              && sql.getSQLState().startsWith("08"))) {
        return true;
      }
    }
    return false;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (GeneralSecurityException unavailable) {
      throw unavailable();
    }
  }

  private static ReceiverUnavailableException unavailable() {
    return new ReceiverUnavailableException();
  }

  public record LocalPod(String namespace, String uid, String ip, int port) {
    public LocalPod {
      if (!net.firedevops.firemud.common.grpc.GrpcPeerIdentity.isValidNamespace(namespace)
          || !UUID.fromString(uid).toString().equals(uid)
          || !net.firedevops.firemud.accountservice.config.AccountJwtValidatorInventoryBinding
              .canonicalPodIp(ip)
              .equals(ip)
          || port < 1
          || port > 65535) {
        throw new IllegalArgumentException("Installed readiness requires the exact local Pod");
      }
    }
  }

  private record Operation(
      net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository
              .Binding
          binding,
      TrustFence fence,
      UUID operationId) {}

  private record LocalEvidence(
      ReadinessProbePlan plan,
      ReadinessReceiverLocalIdentity identity,
      ProtectedObservation observation) {}
}
