package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javax.crypto.spec.SecretKeySpec;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.AuthorizeFirstWalkLaunchResponse;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchRequest;
import net.firedevops.firemud.account.v1.SettleFirstWalkLaunchResponse;
import net.firedevops.firemud.accountservice.client.StartSessionReservationEvidenceClient;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionAdmissionProtectionRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionOperatorAuthorizationRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldOriginalAttemptEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountStartSessionWorldParticipationRepository;
import net.firedevops.firemud.accountservice.service.impl.StartSessionOperatorAuthorizationGrpcService;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevOperatorTerminal;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.gamesession.OriginalStartSessionCurrentAttemptClient;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundle;
import net.firedevops.firemud.common.operator.StartSessionOperatorAction;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.operator.StartSessionPreAuthorizationReservationTuple;
import net.firedevops.firemud.gamesession.v1.ReadFirstWalkLaunchReceiptResponse;
import net.firedevops.firemud.loggingadmin.v1.ReadCurrentClaimEvidenceResponse;
import net.firedevops.firemud.loggingadmin.v1.StartSessionReservationEvidencePurpose;
import org.jooq.DSLContext;
import org.jooq.Record;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Test-only proof fixture for Account's original human StartSession issuer, one-time redemption,
 * and real World participation acquisition composition.
 *
 * <p>Logging's current-claim read response remains stipulated in the default constructor; a
 * composed proof may inject its actual authenticated claim reader explicitly. The Account actor,
 * source capture, issuance, reference custody, redemption, and later projection read use the real
 * Account owners and retained PostgreSQL rows. A test may supply a Game Session owner-attempt
 * lifecycle so it can reserve the exact issued tuple before redemption and attach the redeemed
 * projection after redemption, without introducing Game Session classes into this fixture artifact.
 * The peer scopes around issue and redemption are in-process test stipulations, not authenticated
 * producer or mTLS proof.
 */
public final class AccountOriginalStartSessionAuthorizationProofFixture {
  private static final Duration REFERENCE_LIFETIME = Duration.ofMinutes(5);
  private static final Duration RESPONSE_RECOVERY_WINDOW = Duration.ofSeconds(30);
  private static final String LOGGING_SERVICE = "logging-admin-service";
  private static final String GAME_SESSION_SERVICE = "game-session-service";
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final Set<String> attemptedControlPlaneRequestIds = new HashSet<>();
  private final AccountControlUiOwnerSourcesFixture accountSources;
  private final AccountControlUiOriginalOrderFixture.IssuedCreator creator;
  private final String namespace;
  private final String loggingPeerUri;
  private final String gameSessionPeerUri;
  private final AccountStartSessionOperatorAuthorizationRepository repository;
  private final AccountStartSessionAuthorityCaptureRepository captureRepository;
  private final AccountStartSessionOperatorAuthorizationService authorizationService;
  private final StartSessionOperatorAuthorizationGrpcService grpcService;
  // One tenant is created once, however many launches it asks for.
  private UUID completedCreation;
  private String completedCreationReceipt;

  public AccountOriginalStartSessionAuthorizationProofFixture(
      AccountControlUiOriginalOrderFixture controlUi, Path temporary, String namespace)
      throws Exception {
    this(controlUi, temporary, namespace, REFERENCE_LIFETIME);
  }

  /** The same stipulated Logging claim with a chosen lifetime of Account's authorization. */
  public AccountOriginalStartSessionAuthorizationProofFixture(
      AccountControlUiOriginalOrderFixture controlUi,
      Path temporary,
      String namespace,
      Duration referenceLifetime)
      throws Exception {
    this(controlUi, temporary, namespace, stipulatedLoggingClaimClient(), referenceLifetime);
  }

  /**
   * Supplies the actual authenticated Logging claim reader for a composed owner proof. Existing
   * callers retain their explicitly stipulated default; this overload adds no production bypass.
   */
  public AccountOriginalStartSessionAuthorizationProofFixture(
      AccountControlUiOriginalOrderFixture controlUi,
      Path temporary,
      String namespace,
      StartSessionReservationEvidenceClient claimClient)
      throws Exception {
    this(controlUi, temporary, namespace, claimClient, REFERENCE_LIFETIME);
  }

  private AccountOriginalStartSessionAuthorizationProofFixture(
      AccountControlUiOriginalOrderFixture controlUi,
      Path temporary,
      String namespace,
      StartSessionReservationEvidenceClient claimClient,
      Duration referenceLifetime)
      throws Exception {
    Objects.requireNonNull(controlUi, "Account control-ui fixture is required");
    Objects.requireNonNull(temporary, "temporary test directory is required");
    this.namespace = requireNamespace(namespace);
    creator = controlUi.preparedOriginalCreator();
    accountSources = creator.sources();

    loggingPeerUri = peerUri(namespace, LOGGING_SERVICE);
    gameSessionPeerUri = peerUri(namespace, GAME_SESSION_SERVICE);
    Objects.requireNonNull(claimClient, "exact Logging claim client is required");
    repository = new AccountStartSessionOperatorAuthorizationRepository(accountSources.dsl);
    captureRepository = new AccountStartSessionAuthorityCaptureRepository(accountSources.dsl);
    authorizationService =
        new AccountStartSessionOperatorAuthorizationService(
            creator.actors(),
            new AccountControlUiIssuanceRepository(accountSources.dsl),
            captureRepository,
            claimClient,
            repository,
            fingerprintKeys(),
            responseCryptography(temporary),
            accountSources.terms,
            accountSources.manager,
            Clock.systemUTC(),
            new SecureRandom(),
            loggingPeerUri,
            gameSessionPeerUri,
            referenceLifetime,
            RESPONSE_RECOVERY_WINDOW);
    grpcService = new StartSessionOperatorAuthorizationGrpcService(authorizationService, namespace);
  }

  /**
   * Performs one real Account issue and one real Account redemption for a supplied typed action.
   *
   * <p>The action's tenant and namespace must match this retained Account fixture, and its target
   * owner account must be the authenticated creator. The reservation owner/fence identify the
   * stipulated Logging claim; the Game Session attempt/fence are also stipulated. This method
   * returns the exact original post-authorization tuple and durable owner identities, never the
   * opaque authorization reference or key material.
   */
  public synchronized OriginalStartSession issueAndRedeemOriginal(
      String controlPlaneRequestId,
      StartSessionOperatorAction action,
      UUID reservationOwnerId,
      long reservationClaimFence,
      UUID gameSessionOwnerAttemptId,
      long gameSessionOwnerFence) {
    requireOwner(gameSessionOwnerAttemptId, "gameSessionOwnerAttemptId");
    requirePositive(gameSessionOwnerFence, "gameSessionOwnerFence");
    return issueAndRedeemOriginal(
        controlPlaneRequestId,
        action,
        reservationOwnerId,
        reservationClaimFence,
        new OwnerAttemptLifecycle() {
          @Override
          public OwnerClaim reserve(StartSessionPostAuthorizationExecutionTuple originalTuple) {
            return new OwnerClaim(
                gameSessionOwnerAttemptId, UUID.randomUUID(), gameSessionOwnerFence);
          }

          @Override
          public void attachAccountRedemptionProjection(
              OwnerClaim ownerClaim, StartSessionPostAuthorizationExecutionTuple originalTuple) {
            // Existing callers may continue to use this fixture with a stipulated owner attempt.
          }
        });
  }

  /**
   * Performs real Account issue and redemption around a test-supplied Game Session owner attempt.
   *
   * <p>The callback reserves the exact post-authorization tuple after issue and before Account
   * redemption. Once redemption succeeds, the callback receives that same claim and tuple so the
   * owning Game Session repository can attach the exact Account projection. Logging claim evidence
   * remains stipulated unless the actual reader is injected; the issue/redemption peer identities
   * remain stipulated by this Account fixture.
   */
  public synchronized OriginalStartSession issueAndRedeemOriginal(
      String controlPlaneRequestId,
      StartSessionOperatorAction action,
      UUID reservationOwnerId,
      long reservationClaimFence,
      OwnerAttemptLifecycle ownerAttemptLifecycle) {
    Objects.requireNonNull(action, "canonical StartSession action is required");
    Objects.requireNonNull(ownerAttemptLifecycle, "Game Session owner attempt lifecycle required");
    requireActionBinding(action);
    requireOwner(reservationOwnerId, "reservationOwnerId");
    requirePositive(reservationClaimFence, "reservationClaimFence");

    var preTuple =
        StartSessionPreAuthorizationReservationTuple.createHuman(
            controlPlaneRequestId, accountSources.account.getAccountUuid(), action);
    if (!attemptedControlPlaneRequestIds.add(preTuple.controlPlaneRequestId())) {
      throw new IllegalStateException(
          "This proof fixture already attempted the original StartSession request");
    }
    byte[] preTupleBytes = preTuple.canonicalJson().getBytes(StandardCharsets.UTF_8);
    var authorization =
        withPeer(
            loggingPeerUri,
            () ->
                authorizationService.issue(
                    new AccountStartSessionOperatorAuthorizationService.IssueRequest(
                        creator.compact(),
                        preTupleBytes,
                        reservationOwnerId,
                        reservationClaimFence,
                        reservationOwnerId,
                        reservationClaimFence)));

    var sharedReference =
        new StartSessionAuthorityEvidenceBundle.BundleReference(
            authorization.bundleReference().bundleVersion(),
            authorization.bundleReference().sourceVersion(),
            authorization.bundleReference().sourceFence(),
            authorization.bundleReference().linearization());
    var originalTuple =
        StartSessionPostAuthorizationExecutionTuple.createHuman(
            preTuple,
            loggingPeerUri,
            authorization.authorizationReferenceFingerprint(),
            reservationOwnerId,
            reservationClaimFence,
            authorization.authorityEvidenceBundle(),
            sharedReference);

    OwnerClaim ownerClaim =
        Objects.requireNonNull(
            ownerAttemptLifecycle.reserve(originalTuple),
            "Game Session owner attempt reservation returned no claim");

    var redemption =
        withPeer(
            gameSessionPeerUri,
            () ->
                authorizationService.redeem(
                    new AccountStartSessionOperatorAuthorizationService.RedeemRequest(
                        preTupleBytes,
                        authorization.operatorAuthorizationReference(),
                        authorization.authorizationReferenceFingerprint(),
                        reservationOwnerId,
                        reservationClaimFence,
                        ownerClaim.ownerAttemptId(),
                        ownerClaim.ownerFence())));
    assertThat(redemption.replay()).isFalse();
    ownerAttemptLifecycle.attachAccountRedemptionProjection(ownerClaim, originalTuple);

    var retained =
        accountSources.tx(
            () -> repository.findByControlPlaneRequestId(controlPlaneRequestId).orElseThrow());
    assertThat(retained.status())
        .isEqualTo(AccountStartSessionOperatorAuthorizationRepository.Status.REDEEMED);
    assertThat(retained.preAuthorizationTuple()).containsExactly(preTupleBytes);
    assertThat(retained.reservationOwnerId()).isEqualTo(reservationOwnerId);
    assertThat(retained.reservationClaimFence()).isEqualTo(reservationClaimFence);
    assertThat(retained.redemptionRedeemerWorkloadUri()).isEqualTo(gameSessionPeerUri);
    assertThat(retained.redemptionOwnerAttemptId()).isEqualTo(ownerClaim.ownerAttemptId());
    assertThat(retained.redemptionOwnerFence()).isEqualTo(ownerClaim.ownerFence());
    assertThat(retained.redemptionReferenceFingerprint())
        .isEqualTo(authorization.authorizationReferenceFingerprint());
    assertThat(retained.issuanceOperationId()).isNotNull();
    assertThat(retained.issuanceFence()).isPositive();
    assertThat(retained.bundleReference().bundleVersion())
        .isEqualTo(authorization.bundleReference().bundleVersion());
    assertThat(retained.bundleReference().sourceVersion())
        .isEqualTo(authorization.bundleReference().sourceVersion());
    assertThat(retained.bundleReference().sourceFence())
        .isEqualTo(authorization.bundleReference().sourceFence());
    assertThat(retained.bundleReference().linearization())
        .isEqualTo(authorization.bundleReference().linearization());
    assertThat(retained.authorityEvidenceBundle())
        .containsExactly(authorization.authorityEvidenceBundle());
    assertThat(retained.authorityEvidenceBundle())
        .containsExactly(originalTuple.authorityEvidenceBundleBytes());
    assertThat(retained.authorizationReferenceFingerprint())
        .isEqualTo(originalTuple.authorizationReferenceFingerprint());
    assertThat(retained.redemptionAuthorityEvidenceBundle())
        .containsExactly(authorization.authorityEvidenceBundle());
    assertPersistedCapture(
        preTuple,
        reservationOwnerId,
        reservationClaimFence,
        authorization,
        originalTuple,
        retained);

    return new OriginalStartSession(
        preTuple,
        originalTuple,
        reservationOwnerId,
        reservationClaimFence,
        ownerClaim.ownerAttemptId(),
        ownerClaim.ownerFence(),
        retained.issuanceOperationId(),
        retained.issuanceFence(),
        retained.referenceExpiresAt());
  }

  /**
   * Issues and redeems the held version 2 tuple of an ordinary first-walk launch: the creator's
   * real custody holds {@code launch}, Account's first-walk receiver authorizes it for Game Session
   * and the same issuer redeems it once. The completed tenant creation is stipulated.
   */
  public synchronized StartSessionPostAuthorizationExecutionTuple issueAndRedeemFirstWalkLaunch(
      OrdinaryFirstWalkLaunchRequest launch, OwnerAttemptLifecycle ownerAttemptLifecycle) {
    if (completedCreation == null) {
      completedCreation = UUID.randomUUID();
      completedCreationReceipt = seedCompletedTenant(completedCreation);
    }
    byte[] request = launch.canonicalBytes();
    var custody =
        launchAuthority(30_000L, () -> null)
            .claim(
                creator.compact(),
                creator.environment(),
                launch.operatorAction(completedCreation, completedCreationReceipt),
                request,
                request);
    assertThat(custody.outcome()).isEqualTo(DevOperatorCustody.Outcome.HELD);
    var answer = new AtomicReference<AuthorizeFirstWalkLaunchResponse>();
    var refused = new AtomicReference<Throwable>();
    withPeer(
        gameSessionPeerUri,
        () -> {
          new AccountFirstWalkLaunchAuthorizationGrpcService(
                  launchAuthority(30_000L, () -> null), authorizationService, accountSources.terms)
              .authorizeFirstWalkLaunch(
                  AuthorizeFirstWalkLaunchRequest.newBuilder()
                      .setSchemaVersion(1)
                      .setOperatorOperationId(launch.operatorOperationId().toString())
                      .build(),
                  new StreamObserver<>() {
                    @Override
                    public void onNext(AuthorizeFirstWalkLaunchResponse next) {
                      answer.set(next);
                    }

                    @Override
                    public void onError(Throwable failure) {
                      refused.set(failure);
                    }

                    @Override
                    public void onCompleted() {}
                  });
          return null;
        });
    assertThat(refused.get()).isNull();
    var tuple =
        StartSessionPostAuthorizationExecutionTuple.decode(
            answer.get().getOriginalAccountPostAuthorizationTuple().toByteArray());
    var owner = ownerAttemptLifecycle.reserve(tuple);
    var redemption =
        withPeer(
            gameSessionPeerUri,
            () ->
                authorizationService.redeem(
                    new AccountStartSessionOperatorAuthorizationService.RedeemRequest(
                        tuple
                            .preAuthorizationTuple()
                            .canonicalJson()
                            .getBytes(StandardCharsets.UTF_8),
                        answer.get().getOperatorAuthorizationReference(),
                        tuple.authorizationReferenceFingerprint(),
                        tuple.reservationOwnerId(),
                        tuple.reservationClaimFence(),
                        owner.ownerAttemptId(),
                        owner.ownerFence())));
    assertThat(redemption.replay()).isFalse();
    ownerAttemptLifecycle.attachAccountRedemptionProjection(owner, tuple);
    return tuple;
  }

  /** Settles the held launch with Game Session's own receipt, as the launch operator does last. */
  public synchronized void settleFirstWalkLaunch(OrdinaryFirstWalkLaunchResult launched) {
    var receipt =
        ReadFirstWalkLaunchReceiptResponse.newBuilder()
            .setSchemaVersion(1)
            .setOperatorOperationId(launched.operatorOperationId().toString())
            .setCanonicalLaunchReceipt(ByteString.copyFrom(launched.canonicalBytes()))
            .build();
    var settled = new AtomicReference<SettleFirstWalkLaunchResponse>();
    var refused = new AtomicReference<Throwable>();
    withPeer(
        gameSessionPeerUri,
        () -> {
          new AccountFirstWalkLaunchAuthorizationGrpcService(
                  launchAuthority(30_000L, () -> receipt),
                  authorizationService,
                  accountSources.terms)
              .settleFirstWalkLaunch(
                  SettleFirstWalkLaunchRequest.newBuilder()
                      .setSchemaVersion(1)
                      .setOperatorOperationId(launched.operatorOperationId().toString())
                      .build(),
                  new StreamObserver<>() {
                    @Override
                    public void onNext(SettleFirstWalkLaunchResponse next) {
                      settled.set(next);
                    }

                    @Override
                    public void onError(Throwable failure) {
                      refused.set(failure);
                    }

                    @Override
                    public void onCompleted() {}
                  });
          return null;
        });
    assertThat(refused.get()).isNull();
    assertThat(settled.get().getReceiptDigest()).isEqualTo(launched.digest());
  }

  /**
   * One sweep of the real creator custody, without the creator, against Game Session's real private
   * listener. Its clock is past the grace period. Returns the settled outcome, or null while held.
   */
  @org.springframework.lang.Nullable
  public synchronized String sweepExpiredLaunch(
      UUID operation,
      ManagedChannel gameSession,
      AccountOrdinaryDevLaunchProtectionRegistration.OwnerClients clients) {
    var expired =
        new AccountExpiredLaunchProtections(
            accountSources.dsl,
            accountSources.manager,
            clients.preparationTerminals(),
            clients.activationTerminals());
    launchAuthority(
            30_000L,
            new AccountDevOperatorTargetReadback(
                gameSession, gameSession, gameSession, expired::settleAndExcludeActivation),
            Clock.offset(Clock.systemUTC(), Duration.ofSeconds(90)))
        .settleExpired(new UUID(0L, 0L), 32);
    var settled =
        accountSources.dsl.fetchOne(
            "SELECT outcome FROM account_dev_operator_settlements WHERE operator_operation_id = ?",
            operation);
    return settled == null ? null : settled.get(0, String.class);
  }

  /** The real creator custody; only Game Session's launch receipt is supplied by the test. */
  AccountDevOperatorAuthority launchAuthority(
      long lifetimeMillis, Supplier<ReadFirstWalkLaunchReceiptResponse> launchReceipt) {
    return launchAuthority(lifetimeMillis, launchReceipt, Clock.systemUTC());
  }

  AccountDevOperatorAuthority launchAuthority(
      long lifetimeMillis,
      Supplier<ReadFirstWalkLaunchReceiptResponse> launchReceipt,
      Clock clock) {
    // Only the static exact-request codec of the real readback runs; no channel is ever used.
    ManagedChannel unused = NettyChannelBuilder.forAddress("127.0.0.1", 1).usePlaintext().build();
    unused.shutdownNow();
    var codec = new AccountDevOperatorTargetReadback(unused, unused, unused, request -> false);
    return launchAuthority(
        lifetimeMillis,
        new AccountDevOperatorAuthority.TargetReadback() {
          @Override
          public void requireExactRequest(
              DevOperatorAction action, byte[] canonicalRequest, byte[] ownerRequest) {
            codec.requireExactRequest(action, canonicalRequest, ownerRequest);
          }

          @Override
          public void resolveExpired(
              DevOperatorGrant held, byte[] canonicalRequest, byte[] ownerRequest) {
            // Game Session's decision is whatever the test supplies for the readback.
          }

          @Override
          public DevOperatorTerminal readOriginal(
              DevOperatorGrant held, byte[] canonicalRequest, byte[] ownerRequest) {
            var receipt = launchReceipt.get();
            if (receipt == null) throw new IllegalStateException("receipt unavailable");
            return AccountDevOperatorTargetReadback.launchTerminal(
                held, OrdinaryFirstWalkLaunchRequest.decode(ownerRequest), receipt);
          }
        },
        clock);
  }

  private AccountDevOperatorAuthority launchAuthority(
      long lifetimeMillis, AccountDevOperatorAuthority.TargetReadback readback, Clock clock) {
    return new AccountDevOperatorAuthority(
        true,
        namespace,
        accountSources.dsl,
        creator.actors(),
        accountSources.fences,
        readback,
        accountSources.manager,
        clock,
        lifetimeMillis);
  }

  /** Stipulates only the already completed creation; every later guard reads it for real. */
  String seedCompletedTenant(UUID creationOperation) {
    byte[] payload = "stipulated".getBytes(StandardCharsets.UTF_8);
    String digest = DevOperatorAction.sha256(payload);
    UUID intent = UUID.randomUUID();
    accountSources.tx(() -> {
      DSLContext dsl = accountSources.dsl;
      dsl.execute("SET LOCAL session_replication_role = replica");
      insert(
          dsl,
          "account_tenant_creation_original_intents",
          row -> {
            row.put("request_id", intent);
            row.put("creation_operation_id", creationOperation);
            row.put("game_design_creation_request_id", UUID.randomUUID());
            row.put("initiating_account_uuid", accountSources.account.getAccountUuid());
            row.put("target_namespace", namespace);
            row.put("source_game_tenant_key", UUID.randomUUID().toString());
            row.put("name", "Two rooms");
            row.put("recent_reauthentication_evidence_id", UUID.randomUUID());
            row.put("creator_party_id", UUID.randomUUID());
            row.put("consent_operation_id", UUID.randomUUID());
            row.put("consent_statement_version", 1);
            row.put("affirmative_consent", true);
            row.put("game_design_request_digest", digest);
            row.put("request_payload", payload);
            row.put("request_digest", digest);
          });
      insert(
          dsl,
          "account_dev_nonpaid_tenant_creation_completions",
          row -> {
            row.put("creation_operation_id", creationOperation);
            row.put("intent_request_id", intent);
            row.put("tenant_uuid", accountSources.tenant);
            row.put("policy_operation_id", UUID.randomUUID());
            row.put("policy_version", "dev-nonpaid-tenant/v1");
            row.put("max_active_sessions", 2L);
            row.put("max_concurrent_game_instances", 1L);
            row.put("max_storage_bytes", 1_048_576L);
            row.put("maximum_refusals", 2);
            row.put("terminal_payload", payload);
            row.put("terminal_digest", digest);
            row.put("result_payload", payload);
            row.put("result_digest", digest);
            row.put("audit_event_id", UUID.randomUUID());
            row.put("valid_before", java.sql.Timestamp.from(Instant.now().plusSeconds(300L)));
          });
      return null;
    });
    return digest;
  }

  private static void insert(DSLContext dsl, String table, Consumer<Map<String, Object>> populate) {
    var row = new java.util.LinkedHashMap<String, Object>();
    populate.accept(row);
    dsl.execute(
        "INSERT INTO "
            + table
            + " ("
            + String.join(", ", row.keySet())
            + ") VALUES ("
            + "?, ".repeat(row.size() - 1)
            + "?)",
        row.values().toArray());
  }

  /** Creates the actual Account acquisition owner over this fixture's existing issuer and SQL. */
  public AccountStartSessionWorldParticipationAcquisitionService
      worldParticipationAcquisitionService(
          OriginalStartSessionCurrentAttemptClient gameSessionClient) {
    Objects.requireNonNull(
        gameSessionClient, "Game Session current-attempt observation client required");
    return new AccountStartSessionWorldParticipationAcquisitionService(
        authorizationService,
        new AccountStartSessionWorldParticipationRepository(accountSources.dsl),
        new AccountStartSessionWorldOriginalAttemptEvidenceRepository(accountSources.dsl),
        gameSessionClient,
        accountSources.manager,
        namespace);
  }

  /** Creates the actual Account admission-protection acquisition owner over this issuer and SQL. */
  public AccountStartSessionAdmissionProtectionAcquisitionService
      admissionProtectionAcquisitionService(
          OriginalStartSessionCurrentAttemptClient gameSessionClient) {
    Objects.requireNonNull(
        gameSessionClient, "Game Session current-attempt observation client required");
    return new AccountStartSessionAdmissionProtectionAcquisitionService(
        authorizationService,
        new AccountStartSessionWorldParticipationRepository(accountSources.dsl),
        new AccountStartSessionWorldOriginalAttemptEvidenceRepository(accountSources.dsl),
        new AccountStartSessionAdmissionProtectionRepository(accountSources.dsl),
        gameSessionClient,
        accountSources.manager,
        namespace);
  }

  /** Creates the actual Account activation-protection owner over this fixture's retained SQL. */
  public AccountStartSessionActivationProtectionAcquisitionService
      activationProtectionAcquisitionService(
          net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient
              launchClient,
          OriginalStartSessionCurrentAttemptClient currentAttemptClient) {
    Objects.requireNonNull(launchClient, "Game Session launch-association reader required");
    Objects.requireNonNull(currentAttemptClient, "Game Session current-attempt reader required");
    return new AccountStartSessionActivationProtectionAcquisitionService(
        authorizationService,
        new AccountStartSessionWorldParticipationRepository(accountSources.dsl),
        new AccountStartSessionWorldOriginalAttemptEvidenceRepository(accountSources.dsl),
        new net.firedevops.firemud.accountservice.repository
            .AccountStartSessionActivationProtectionRepository(accountSources.dsl),
        launchClient,
        currentAttemptClient,
        accountSources.manager,
        namespace);
  }

  /** The actual closed ordinary-launch protection listener over this fixture's issuer and SQL. */
  public io.grpc.Server launchProtectionServer(
      String address,
      javax.net.ssl.KeyManagerFactory keys,
      javax.net.ssl.TrustManagerFactory trust,
      net.firedevops.firemud.common.grpc.LoggingInterceptor logging,
      net.firedevops.firemud.common.grpc.MetricsInterceptor metrics,
      net.firedevops.firemud.common.grpc.TracingInterceptor tracing,
      AccountOrdinaryDevLaunchProtectionRegistration.OwnerClients clients) {
    return AccountOrdinaryDevLaunchProtectionRegistration.createUnstarted(
        true,
        namespace,
        address,
        keys,
        trust,
        logging,
        metrics,
        tracing,
        accountSources.dsl,
        accountSources.manager,
        authorizationService,
        clients);
  }

  /** The same real issuer, for tests of the held first-walk launch path. */
  AccountStartSessionOperatorAuthorizationService authorizationService() {
    return authorizationService;
  }

  /** Existing fixture SQL context for independent test-only retained-row inspection. */
  public DSLContext sourceDsl() {
    return accountSources.dsl;
  }

  /** The real Account receiver for the retained redeemed-operation projection. */
  public BindableService grpcService() {
    return grpcService;
  }

  /** The actual Account UUID for the prepared creator used by this fixture. */
  public UUID creatorAccountId() {
    return accountSources.account.getAccountUuid();
  }

  /** Test-only lifecycle for an owner attempt without a dependency on the Game Session artifact. */
  public interface OwnerAttemptLifecycle {
    OwnerClaim reserve(StartSessionPostAuthorizationExecutionTuple originalTuple);

    void attachAccountRedemptionProjection(
        OwnerClaim ownerClaim, StartSessionPostAuthorizationExecutionTuple originalTuple);
  }

  /** Non-secret owner identities needed by Account redemption and acquisition. */
  public record OwnerClaim(UUID ownerAttemptId, UUID ownerMutationId, long ownerFence) {
    public OwnerClaim {
      requireOwner(ownerAttemptId, "ownerAttemptId");
      requireOwner(ownerMutationId, "ownerMutationId");
      requirePositive(ownerFence, "ownerFence");
    }
  }

  private void assertPersistedCapture(
      StartSessionPreAuthorizationReservationTuple preTuple,
      UUID reservationOwnerId,
      long reservationClaimFence,
      AccountStartSessionOperatorAuthorizationService.AuthorizationResponse authorization,
      StartSessionPostAuthorizationExecutionTuple originalTuple,
      AccountStartSessionOperatorAuthorizationRepository.IssuanceRecord retained) {
    AccountStartSessionAuthorityCapture capture =
        withPeer(
            loggingPeerUri,
            () ->
                creator
                    .actors()
                    .withCurrent(
                        creator.compact(),
                        accountSources.tenant,
                        creator.environment(),
                        current ->
                            captureRepository.lockReadExactCurrent(
                                current,
                                preTuple,
                                loggingPeerUri,
                                reservationOwnerId,
                                reservationClaimFence)));

    assertThat(capture.controlPlaneRequestId()).isEqualTo(preTuple.controlPlaneRequestId());
    assertThat(capture.bundleReference().bundleVersion())
        .isEqualTo(originalTuple.bundleReference().bundleVersion());
    assertThat(capture.bundleReference().sourceVersion())
        .isEqualTo(originalTuple.bundleReference().sourceVersion());
    assertThat(capture.bundleReference().sourceFence())
        .isEqualTo(originalTuple.bundleReference().sourceFence());
    assertThat(capture.bundleReference().linearization())
        .isEqualTo(originalTuple.bundleReference().linearization());
    assertThat(capture.sourceVersion())
        .isEqualTo(Long.parseLong(authorization.bundleReference().sourceVersion()));
    assertThat(capture.sourceFence())
        .isEqualTo(Long.parseLong(authorization.bundleReference().sourceFence()));
    assertThat(capture.linearization()).isEqualTo(authorization.bundleReference().linearization());
    assertThat(authorization.bundleReference().sourceVersion())
        .isEqualTo(originalTuple.bundleReference().sourceVersion());
    assertThat(authorization.bundleReference().sourceFence())
        .isEqualTo(originalTuple.bundleReference().sourceFence());
    assertThat(authorization.bundleReference().linearization())
        .isEqualTo(originalTuple.bundleReference().linearization());

    var authorityBundle =
        AccountStartSessionOperatorAuthorityBundle.decode(retained.authorityEvidenceBundle());
    authorityBundle.requireCaptureBinding(
        capture,
        preTuple,
        AccountStartSessionOperatorAuthorityBundle.fromSharedReference(
            originalTuple.bundleReference()));
    assertThat(authorityBundle.issuanceOperationId()).isEqualTo(retained.issuanceOperationId());
    assertThat(authorityBundle.issuanceFence()).isEqualTo(retained.issuanceFence());
    assertThat(authorization.authorityEvidenceBundle())
        .containsExactly(authorityBundle.canonicalBytes());

    Map<String, Object> snapshot = captureSnapshot(capture);
    byte[] preTupleBytes = preTuple.canonicalJson().getBytes(StandardCharsets.UTF_8);
    assertThat(snapshot.get("schema")).isEqualTo("account-start-session-authority-snapshot/v1");
    assertThat(snapshot.get("controlPlaneRequestId")).isEqualTo(preTuple.controlPlaneRequestId());
    assertThat(snapshot.get("preAuthorizationTuple"))
        .isEqualTo(Base64.getEncoder().encodeToString(preTupleBytes));
    assertThat(snapshot.get("mutationDigest")).isEqualTo(preTuple.mutationDigest());
    assertThat(snapshot.get("accountId")).isEqualTo(preTuple.actor().accountId().toString());
    assertThat(snapshot.get("tenantId")).isEqualTo(preTuple.action().scope().tenantId().toString());
    assertThat(preTuple.action().scope().targetNamespace()).isEqualTo(namespace);
    assertThat(snapshot.get("targetOwner")).isEqualTo(GAME_SESSION_SERVICE);
    assertThat(snapshot.get("loggingWorkloadUri")).isEqualTo(loggingPeerUri);
    assertThat(snapshot.get("reservationOwnerId")).isEqualTo(reservationOwnerId.toString());
    assertThat(snapshot.get("reservationClaimFence"))
        .isEqualTo(Long.toString(reservationClaimFence));

    Record captureRow =
        accountSources.dsl.fetchOne(
            "SELECT account_uuid, tenant_uuid, target_owner, logging_workload_uri, "
                + "reservation_owner_id, reservation_claim_fence, pre_authorization_tuple, "
                + "mutation_digest, issuance_fence, issuance_fence_source_version, "
                + "canonical_snapshot_bytes, canonical_capture_bytes, source_version, "
                + "source_fence, linearization "
                + "FROM account_start_session_authority_captures "
                + "WHERE control_plane_request_id = ?",
            preTuple.controlPlaneRequestId());
    assertThat(captureRow).as("Account's genuine StartSession source capture").isNotNull();
    assertThat(capture.canonicalBytes())
        .containsExactly(captureRow.get("canonical_capture_bytes", byte[].class));
    assertThat(capture.snapshotBytes())
        .containsExactly(captureRow.get("canonical_snapshot_bytes", byte[].class));
    assertThat(captureRow.get("source_version", Long.class)).isEqualTo(capture.sourceVersion());
    assertThat(captureRow.get("source_fence", Long.class)).isEqualTo(capture.sourceFence());
    assertThat(captureRow.get("linearization", String.class)).isEqualTo(capture.linearization());
    assertThat(captureRow.get("account_uuid", UUID.class)).isEqualTo(preTuple.actor().accountId());
    assertThat(captureRow.get("tenant_uuid", UUID.class))
        .isEqualTo(preTuple.action().scope().tenantId());
    assertThat(captureRow.get("target_owner", String.class)).isEqualTo(GAME_SESSION_SERVICE);
    assertThat(captureRow.get("logging_workload_uri", String.class)).isEqualTo(loggingPeerUri);
    assertThat(captureRow.get("reservation_owner_id", UUID.class)).isEqualTo(reservationOwnerId);
    assertThat(captureRow.get("reservation_claim_fence", Long.class))
        .isEqualTo(reservationClaimFence);
    assertThat(captureRow.get("pre_authorization_tuple", byte[].class))
        .containsExactly(preTupleBytes);
    assertThat(captureRow.get("mutation_digest", String.class))
        .isEqualTo(preTuple.mutationDigest());
    assertThat(snapshot.get("issuanceFence"))
        .isEqualTo(Long.toString(captureRow.get("issuance_fence", Long.class)));
    assertThat(snapshot.get("issuanceFence")).isEqualTo(Long.toString(retained.issuanceFence()));
    assertThat(snapshot.get("issuanceFenceSourceVersion"))
        .isEqualTo(Long.toString(captureRow.get("issuance_fence_source_version", Long.class)));
    assertThat(retained.issuanceFence()).isEqualTo(authorityBundle.issuanceFence());
  }

  private static Map<String, Object> captureSnapshot(AccountStartSessionAuthorityCapture capture) {
    try {
      return JSON.readValue(capture.snapshotBytes(), new TypeReference<>() {});
    } catch (Exception malformed) {
      throw new IllegalStateException("Account source snapshot is not readable", malformed);
    }
  }

  private static StartSessionReservationEvidenceClient stipulatedLoggingClaimClient() {
    var client = mock(StartSessionReservationEvidenceClient.class);
    when(client.readCurrentClaimEvidence(
            any(StartSessionPreAuthorizationReservationTuple.class),
            any(UUID.class),
            anyLong(),
            any(UUID.class),
            anyLong(),
            eq(StartSessionReservationEvidenceClient.Purpose.ISSUE)))
        .thenAnswer(invocation -> {
          var tuple = invocation.getArgument(0, StartSessionPreAuthorizationReservationTuple.class);
          UUID reservationOwnerId = invocation.getArgument(1, UUID.class);
          long reservationClaimFence = invocation.getArgument(2, Long.class);
          UUID claimOwnerId = invocation.getArgument(3, UUID.class);
          long claimFence = invocation.getArgument(4, Long.class);
          if (!reservationOwnerId.equals(claimOwnerId) || reservationClaimFence != claimFence) {
            throw new IllegalArgumentException(
                "Stipulated ISSUE claim must retain the original owner and fence");
          }
          return stipulatedClaim(tuple, reservationOwnerId, reservationClaimFence, Instant.now());
        });
    return client;
  }

  private void requireActionBinding(StartSessionOperatorAction action) {
    if (!namespace.equals(action.scope().targetNamespace())
        || !accountSources.tenant.equals(action.scope().tenantId())
        || !accountSources.account.getAccountUuid().equals(action.target().ownerAccountId())) {
      throw new IllegalArgumentException(
          "StartSession action must bind the retained creator, tenant, and workload namespace");
    }
  }

  private static ReadCurrentClaimEvidenceResponse stipulatedClaim(
      StartSessionPreAuthorizationReservationTuple tuple,
      UUID reservationOwnerId,
      long reservationClaimFence,
      Instant now) {
    return ReadCurrentClaimEvidenceResponse.newBuilder()
        .setControlPlaneRequestId(tuple.controlPlaneRequestId())
        .setPreAuthorizationTupleJson(
            com.google.protobuf.ByteString.copyFrom(
                tuple.canonicalJson().getBytes(StandardCharsets.UTF_8)))
        .setMutationDigest(tuple.mutationDigest())
        .setReservationOwnerId(reservationOwnerId.toString())
        .setReservationClaimFence(reservationClaimFence)
        .setClaimOwnerId(reservationOwnerId.toString())
        .setClaimFence(reservationClaimFence)
        .setObservedAtEpochMillis(now.minusSeconds(1).toEpochMilli())
        .setClaimExpiresAtEpochMillis(now.plus(Duration.ofMinutes(5)).toEpochMilli())
        .setPurpose(
            StartSessionReservationEvidencePurpose.START_SESSION_RESERVATION_EVIDENCE_PURPOSE_ISSUE)
        .build();
  }

  private static AccountOperatorAuthorizationFingerprintKeyring fingerprintKeys() {
    byte[] key = new byte[32];
    Arrays.fill(key, (byte) 0x51);
    return new AccountOperatorAuthorizationFingerprintKeyring(
        () ->
            new AccountOperatorAuthorizationFingerprintKeyring.Snapshot(
                new AccountOperatorAuthorizationFingerprintKeyring.KeyMaterial(
                    "test-active", new SecretKeySpec(key, "HmacSHA256")),
                List.of()),
        Clock.systemUTC(),
        Duration.ofMinutes(2));
  }

  private static AccountResponseEnvelopeCryptography responseCryptography(Path temporary)
      throws Exception {
    Files.createDirectories(temporary);
    Path root = Files.createTempDirectory(temporary, "account-start-session-response-envelope-");
    byte[] key = new byte[32];
    Arrays.fill(key, (byte) 0x26);
    Files.writeString(
        root.resolve("keyring"),
        "firemud-account-response-envelope-keyring-v1\nactive test-response "
            + Base64.getUrlEncoder().withoutPadding().encodeToString(key)
            + "\n",
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE);
    return new AccountResponseEnvelopeCryptography(
        new AccountResponseEnvelopeKeyring(root.toString()), Clock.systemUTC(), new SecureRandom());
  }

  private static <T> T withPeer(String peerUri, Callable<T> action) {
    try (var ignored = AccountControlUiOwnerSourcesFixture.withPeer(peerUri)) {
      return action.call();
    } catch (RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException("Stipulated Account owner peer action failed", failure);
    }
  }

  private static String requireNamespace(String namespace) {
    Objects.requireNonNull(namespace, "workload namespace is required");
    new StartSessionOperatorAction.Scope(
        UUID.fromString("11111111-1111-4111-8111-111111111111"), namespace);
    return namespace;
  }

  private static String peerUri(String namespace, String service) {
    return "spiffe://firemud/ns/" + namespace + "/sa/" + service;
  }

  private static void requireOwner(UUID owner, String field) {
    Objects.requireNonNull(owner, field + " is required");
    if (new UUID(0L, 0L).equals(owner)) {
      throw new IllegalArgumentException(field + " must not be nil");
    }
  }

  private static void requirePositive(long value, String field) {
    if (value <= 0L) throw new IllegalArgumentException(field + " must be positive");
  }

  /** Exact non-secret identities retained by the original Account issue/redemption. */
  public record OriginalStartSession(
      StartSessionPreAuthorizationReservationTuple preAuthorizationTuple,
      StartSessionPostAuthorizationExecutionTuple originalTuple,
      UUID reservationOwnerId,
      long reservationClaimFence,
      UUID gameSessionOwnerAttemptId,
      long gameSessionOwnerFence,
      UUID issuanceOperationId,
      long issuanceFence,
      Instant accountReferenceExpiresAt) {
    public OriginalStartSession {
      Objects.requireNonNull(preAuthorizationTuple, "original pre-authorization tuple required");
      Objects.requireNonNull(originalTuple, "original post-authorization tuple required");
      requireOwner(reservationOwnerId, "reservationOwnerId");
      requirePositive(reservationClaimFence, "reservationClaimFence");
      requireOwner(gameSessionOwnerAttemptId, "gameSessionOwnerAttemptId");
      requirePositive(gameSessionOwnerFence, "gameSessionOwnerFence");
      requireOwner(issuanceOperationId, "issuanceOperationId");
      requirePositive(issuanceFence, "issuanceFence");
      Objects.requireNonNull(
          accountReferenceExpiresAt, "original Account reference expiry required");
    }

    @Override
    public String toString() {
      return "OriginalStartSession[controlPlaneRequestId="
          + preAuthorizationTuple.controlPlaneRequestId()
          + ", issuanceOperationId="
          + issuanceOperationId
          + ", issuanceFence="
          + issuanceFence
          + ", original tuple evidence redacted]";
    }
  }
}
