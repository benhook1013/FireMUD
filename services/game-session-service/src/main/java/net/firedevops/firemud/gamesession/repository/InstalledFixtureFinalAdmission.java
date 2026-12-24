package net.firedevops.firemud.gamesession.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.BindableService;
import io.grpc.ServerInterceptors;
import io.lettuce.core.RedisURI;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.State;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureOwnerHoldClient;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.CanonicalPreseededActorRuntimeReferenceClient;
import net.firedevops.firemud.gamesession.command.text.DirectTextWorldSelectionService;
import net.firedevops.firemud.gamesession.dto.CanonicalGameplayLoginResult;
import net.firedevops.firemud.gamesession.security.CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewOriginFinalAdmissionRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionBindingBridgeRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRegionLeaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Completes the original attempt using the isolated installation's actual admission owners. One
 * successful fresh PLAY is supported per disposable fixture run; exact retries remain supported.
 */
@SuppressFBWarnings(
    value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
    justification = "The installed fixture pins its region and readiness owners to this mount.")
public final class InstalledFixtureFinalAdmission {
  private static final Logger LOG = LoggerFactory.getLogger(InstalledFixtureFinalAdmission.class);
  private static final JsonMapper READINESS_JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final Duration SESSION_DURATION = Duration.ofMinutes(2);
  private static final Duration REGION_LEASE_TTL = Duration.ofMinutes(3);
  private static final Path REGION_OWNER =
      Path.of("/run/firemud-kind-coordination/region/coordination.sock");

  private final String runId;
  private final RunOwnedFixtureOwnerHoldClient readiness =
      RunOwnedFixtureOwnerHoldClient.withLatePin(
          REGION_OWNER.resolveSibling("readiness").resolve("coordination.sock"),
          4096,
          Duration.ofSeconds(8));
  private final AccountGameplayAdmissionLeaseClient leases;
  private final AccountTenantCapacityClient capacity;
  private final AccountPublicJwksCache jwks;
  private final RunOwnedIssuerBootstrap issuers;
  private final InstalledFixtureInitialAccountBarrier initialAccount;
  private final DSLContext sql;
  private final PinnedRedisClient redis;
  private final Clock clock;
  private final CanonicalGameplayRegionBindingBridgeOwner bridge;
  private final InstalledFixtureRegionIncarnationSource regionSource;
  private final CanonicalGameplayBindingInventoryRepository inventory;
  private final CanonicalGameplayTenantGameplayTagRepository tags;
  private final CanonicalGameplayOriginalNewFinalAdmissionReadRepository reader;
  private final RedisScriptCatalog scripts;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "The installed fixture shares its managed SQL and Redis clients with the admission"
              + " owner.")
  public InstalledFixtureFinalAdmission(
      DSLContext sql,
      PinnedRedisClient redis,
      RedisURI coordinationUri,
      RunOwnedIssuerBootstrap issuers,
      InstalledFixtureInitialAccountBarrier initialAccount,
      AccountGameplayAdmissionLeaseClient leases,
      AccountTenantCapacityClient capacity,
      AccountPublicJwksCache jwks,
      CanonicalInitialPlayerLocationRegionResolver world,
      CanonicalPreseededActorRuntimeReferenceClient entity,
      RuntimeIdentity identity,
      Clock clock,
      String runId) {
    if (!runId.matches("firemud-play-[0-9a-f]{8}")) throw unavailable();
    this.runId = runId;
    this.sql = Objects.requireNonNull(sql);
    this.redis = Objects.requireNonNull(redis);
    this.issuers = Objects.requireNonNull(issuers);
    this.initialAccount = Objects.requireNonNull(initialAccount);
    this.leases = Objects.requireNonNull(leases);
    this.capacity = Objects.requireNonNull(capacity);
    this.jwks = Objects.requireNonNull(jwks);
    this.clock = Objects.requireNonNull(clock);
    this.scripts =
        RedisScriptCatalog.fromContributions(
            List.of(
                new CanonicalGameplayRegionLeaseRedisScriptContribution(),
                new CanonicalGameplayRegionBindingBridgeRedisScriptContribution(),
                new CanonicalGameplayIssuerAdmissionBarrierRedisScriptContribution(),
                new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution(),
                new CanonicalGameplayOriginalNewOriginFinalAdmissionRedisScriptContribution()));
    this.regionSource = new InstalledFixtureRegionIncarnationSource(REGION_OWNER);
    this.bridge =
        CanonicalGameplayRegionBindingBridgeOwnerFactory.compose(
            sql,
            redis,
            coordinationUri,
            scripts,
            regionSource,
            world,
            entity,
            identity,
            REGION_LEASE_TTL,
            clock);
    this.inventory = new CanonicalGameplayBindingInventoryRepository(sql);
    this.tags = new CanonicalGameplayTenantGameplayTagRepository(sql, "dev", 1);
    this.reader =
        new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
            sql, redis, tags, "dev", clock);
  }

  /** Tests live availability of a fresh admitted-fixture path on its private Gateway listener. */
  public boolean readyForFreshFixture(DirectTextWorldSelectionService selections) {
    try (var held = readiness.acquire()) {
      var record = READINESS_JSON.readTree(held.exactRecordBytes());
      if (!record.isObject()
          || record.size() != 3
          || !"firemud.installed-fixture-tcp-readiness/v1".equals(record.path("schema").asString())
          || !runId.equals(record.path("runId").asString())) return false;
      var selector = record.path("selector").asString();
      if (!selector.matches("[a-z0-9_-]+/[a-z0-9_-]+")) return false;
      // CLOSE rechecks the same owner after the read and must complete before returning ready.
      return selections.browse().filter(menu -> menu.selectors().contains(selector)).isPresent();
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  public BindableService protectedAccountRead() {
    var guard = new CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard("dev");
    var receiver =
        new CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService(reader, guard, "dev");
    return () ->
        ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor(), guard);
  }

  /**
   * Runs one PLAY, from read-only INITIAL warmup through candidate installation and FINAL, inside a
   * single issuer scope. The admission is returned only after the owners pass their complete
   * closing checks.
   */
  public Admitted admitWithinCheckedScope(
      BooleanSupplier transportIsCurrent, Runnable warmInitialAccount, Supplier<Admitted> play) {
    long started = System.nanoTime();
    regionSource.awaitPrepared(transportIsCurrent);
    requireCurrent(transportIsCurrent);
    LOG.info(
        "Installed fixture original NEW region prepared elapsed_ms={}",
        Duration.ofNanos(System.nanoTime() - started).toMillis());
    var admitted =
        issuers.holdIssuerDuringPlay(
            () -> afterInitialAccountWarmup(transportIsCurrent, warmInitialAccount, play));
    LOG.info(
        "Installed fixture original NEW closing owner checks passed elapsed_ms={}",
        Duration.ofNanos(System.nanoTime() - started).toMillis());
    return admitted;
  }

  static <T> T afterInitialAccountWarmup(
      BooleanSupplier transportIsCurrent, Runnable warmInitialAccount, Supplier<T> play) {
    requireCurrent(transportIsCurrent);
    warmInitialAccount.run();
    requireCurrent(transportIsCurrent);
    return play.get();
  }

  public Admitted complete(
      InstalledFixtureOriginalNewCandidate.Attempt attempt,
      CanonicalGameplayAdmissionDecision decision,
      CanonicalGameplayLoginResult login,
      CanonicalInitialPlayerLocationRequest placement,
      BooleanSupplier transportIsCurrent,
      Supplier<RuntimePlayerAdmissionEntitlementEvidence> currentEntitlement) {
    return attempt.exclusively(() ->
        completeCurrent(
            attempt, decision, login, placement, transportIsCurrent, currentEntitlement));
  }

  private Admitted completeCurrent(
      InstalledFixtureOriginalNewCandidate.Attempt attempt,
      CanonicalGameplayAdmissionDecision decision,
      CanonicalGameplayLoginResult login,
      CanonicalInitialPlayerLocationRequest placement,
      BooleanSupplier transportIsCurrent,
      Supplier<RuntimePlayerAdmissionEntitlementEvidence> currentEntitlement) {
    long finishingStarted = System.nanoTime();
    requireCurrent(transportIsCurrent);
    attempt.requirePrepared(decision, placement);
    regionSource.awaitInitialProof(transportIsCurrent);
    var installation =
        attempt.regionInstallation(
            () -> bridge.installForTransition(decision.bindingDecisionId(), placement));
    // Once FINAL commits, the provisional bridge cannot be run again. The
    // coordinator below still independently validates all current owner evidence.
    attempt.bridgeRegionInstallation(installation, () -> bridge.bridge(installation));
    requireCurrent(transportIsCurrent);
    LOG.info(
        "Installed fixture original NEW region bridge verified elapsed_ms={}",
        Duration.ofNanos(System.nanoTime() - finishingStarted).toMillis());

    byte[] credential = login.compactJwtBytes();
    byte[] originalLease = decision.leaseEvidenceJson().getBytes(StandardCharsets.UTF_8);
    try {
      String jwt = new String(credential, StandardCharsets.US_ASCII);
      var committed = leases.finalizeLease(jwt, originalLease, decision.bindingDecisionId());
      if (committed.state() != State.COMMITTED
          || !committed
              .originalLeaseEvidence()
              .canonicalJson()
              .equals(decision.leaseEvidenceJson())) {
        throw unavailable();
      }
      requireCurrent(transportIsCurrent);
      LOG.info(
          "Installed fixture original NEW lease committed elapsed_ms={}",
          Duration.ofNanos(System.nanoTime() - finishingStarted).toMillis());
      var result =
          issuers.withCurrentIssuer((issuerRedis, issuer) -> {
            var issuerBarrier =
                new CanonicalGameplayIssuerAdmissionBarrierRedisOwner(
                    issuerRedis,
                    scripts,
                    new CanonicalGameplayIssuerAdmissionBarrierRepository(sql, tags, issuer),
                    issuer);
            var coordinator =
                new CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
                    inventory,
                    leases,
                    initialAccount.currentOwner(),
                    issuerBarrier,
                    bridge,
                    new CanonicalGameplayOriginalNewBoundCredentialVerifier(jwks, clock),
                    new CanonicalGameplayOriginalNewFinalAdmissionRedisOwner(
                        redis, scripts, clock, tags),
                    clock,
                    capacity,
                    new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                        sql, redis, scripts, clock, tags));
            long leaseExpiresAt = decision.leaseExpiresAtEpochMillis().longValueExact();
            var request = attempt.retainCapacityRequest(decision, currentEntitlement);
            return InstalledFixtureFinalAttempt.run(
                () -> transportIsCurrent.getAsBoolean() && clock.millis() < leaseExpiresAt,
                steps ->
                    coordinator
                        .reportingSteps(steps)
                        .completeOriginalNew(
                            decision,
                            jwt,
                            installation,
                            SESSION_DURATION.toMillis(),
                            leaseExpiresAt,
                            request));
          });
      LOG.info(
          "Installed fixture original NEW final admission verified elapsed_ms={}"
              + " lease_remaining_ms={}",
          Duration.ofNanos(System.nanoTime() - finishingStarted).toMillis(),
          decision.leaseExpiresAtEpochMillis().longValueExact() - clock.millis());
      var admitted = new Admitted(result, placement);
      requireAdmitted(admitted, transportIsCurrent);
      return admitted;
    } finally {
      Arrays.fill(credential, (byte) 0);
      Arrays.fill(originalLease, (byte) 0);
    }
  }

  public void requireAdmitted(Admitted admitted, BooleanSupplier transportIsCurrent) {
    requireCurrent(transportIsCurrent);
    var result = admitted.result;
    var current = reader.readActualOriginalFinalAdmission(result.finalReadSelector(), "dev");
    if (!result.finalSessionSha256().equals(current.canonicalSessionSha256())
        || result.continuityExpiresAtMillis() != current.continuityExpiresAtMillis()
        || clock.millis() >= result.continuityExpiresAtMillis()) throw unavailable();
    requireCurrent(transportIsCurrent);
  }

  private static void requireCurrent(BooleanSupplier transportIsCurrent) {
    if (!transportIsCurrent.getAsBoolean()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Current installed gameplay admission is unavailable");
  }

  public static final class Admitted {
    private final CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult result;
    private final CanonicalInitialPlayerLocationRequest placement;

    private Admitted(
        CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult result,
        CanonicalInitialPlayerLocationRequest placement) {
      this.result = Objects.requireNonNull(result);
      this.placement = Objects.requireNonNull(placement);
    }

    @SuppressFBWarnings(
        value = "EI_EXPOSE_REP",
        justification = "The built protobuf placement request is immutable.")
    public CanonicalInitialPlayerLocationRequest placement() {
      return placement;
    }
  }
}
