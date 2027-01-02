package net.firedevops.firemud.gamesession.repository;

import io.grpc.BindableService;
import io.grpc.Deadline;
import io.grpc.ServerInterceptors;
import io.lettuce.core.codec.ByteArrayCodec;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleClient;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountPlayerAdmissionEntitlementClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.gamesession.config.CanonicalGameplayAdmissionDecisionReadConfiguration;
import net.firedevops.firemud.gamesession.region.RegionRoster;
import net.firedevops.firemud.gamesession.region.RegionalSchedulingConfiguration;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayIssuerAdmissionBarrierRedisOwner.BudgetedCurrentIssuerStateSource;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerCurrentness.Current;
import net.firedevops.firemud.gamesession.security.CanonicalGameplayOriginalNewCapacityExecutionReadWorkloadGuard;
import net.firedevops.firemud.gamesession.security.CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBindingLocalRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBindingLocalReleaseRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBindingLocalRetirementRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewAdmittedLogoutRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewCandidateClosureRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayRosterSelectionService;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalPublishedPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCoordinationQualification;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisBinding;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisBinding.AcknowledgementPolicy;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginRedisBinding.Profile;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayAdmissionDecisionReadGrpcService;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayOriginalNewCapacityExecutionReadGrpcService;
import net.firedevops.firemud.gamesession.service.impl.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService;
import net.firedevops.firemud.gamesession.v1.OriginalNewCapacityExecutionReadServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Composes LOGIN, JOIN and PLAY for the launched {@code playable-dev} world from the same
 * first-walk owners that launched it. Default off, and only together with every setting that {@link
 * OrdinaryFirstWalkPlaySwitches} names. Nothing here substitutes a missing owner.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = {
      FirstWalkWorkload.ENABLED,
      OrdinaryFirstWalkPlaySwitches.LOGIN,
      OrdinaryFirstWalkPlaySwitches.ADMISSION
    },
    havingValue = "true")
@Import({RegionalSchedulingConfiguration.class, RegionalPlayConfiguration.class})
class OrdinaryFirstWalkPlayConfiguration {
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final Duration REGION_LEASE = Duration.ofSeconds(60);
  private static final long REGISTRATION_READ_SECONDS = 5L;

  /** One local AOF sync and at least one replica, as agreed for playable-dev. */
  private static final AcknowledgementPolicy ACKNOWLEDGEMENTS =
      new AcknowledgementPolicy(Profile.REPLICATED, 1, 1, 1_000);

  @Bean
  CanonicalPlayerRouteReadService firstWalkPlayerRoutes(OrdinaryFirstWalkPlayerSources players) {
    return players.routes();
  }

  @Bean
  CanonicalPublishedPlayerRouteReadService firstWalkPublishedPlayerRoutes(
      OrdinaryFirstWalkPlayerSources players) {
    return players.published();
  }

  @Bean
  CanonicalGameplayRosterSelectionService firstWalkRosterSelection(
      OrdinaryFirstWalkPlayerSources players) {
    return players.rosters();
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  AccountPlayerAdmissionEntitlementClient firstWalkEntitlements(FirstWalkWorkload workload) {
    return new AccountPlayerAdmissionEntitlementClient(
        account(), workload.tls(), workload.channels(), NS, Clock.systemUTC());
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  AccountGameplayAdmissionLeaseClient firstWalkAdmissionLeases(FirstWalkWorkload workload) {
    return new AccountGameplayAdmissionLeaseClient(
        account(), workload.tls(), workload.channels(), NS);
  }

  /** Asks Account again about every served admission, in the background and many at a time. */
  @Bean(destroyMethod = "close")
  AdmittedSessions firstWalkAdmittedSessions(
      AccountGameplayAdmissionLeaseClient leases,
      @Value(AdmittedSessions.RECHECK_INTERVAL) String interval) {
    AdmittedSessions.requireRecheckInterval(interval);
    var sessions = new AdmittedSessions(leases::checkOriginalNewLineages, Clock.systemUTC());
    sessions.watch(leases::watchAuthorityChanges);
    return sessions;
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  AccountTenantCapacityClient firstWalkTenantCapacity(FirstWalkWorkload workload) {
    return new AccountTenantCapacityClient(
        account(), workload.tls(), workload.channels(), NS, Clock.systemUTC());
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  CanonicalInitialPlayerLocationClient firstWalkPlacements(FirstWalkWorkload workload) {
    return new CanonicalInitialPlayerLocationClient(
        OrdinaryFirstWalkGameplayConfiguration.world(FirstWalkPorts.WORLD_PLAYER),
        workload.tls(),
        workload.channels(),
        NS);
  }

  /** World answers the instance's region assignment on its launch listener, not on port 6565. */
  @Bean(initMethod = "init", destroyMethod = "close")
  WorldCanonicalInstanceLifecycleClient firstWalkInstanceLifecycle(FirstWalkWorkload workload) {
    return new WorldCanonicalInstanceLifecycleClient(
        OrdinaryFirstWalkGameplayConfiguration.world(FirstWalkPorts.WORLD_LAUNCH),
        workload.tls(),
        workload.channels(),
        NS);
  }

  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  OrdinaryFirstWalkAdmission firstWalkAdmission(
      DSLContext dsl,
      RuntimeIdentity runtime,
      RegionalLeaseOwner scheduler,
      RegionRoster roster,
      OrdinaryFirstWalkPlayerSources players,
      AccountPlayerAdmissionEntitlementClient entitlements,
      AccountGameplayAdmissionLeaseClient leases,
      AccountTenantCapacityClient capacity,
      AccountPublicJwksCache jwks,
      CanonicalInitialPlayerLocationClient placements,
      WorldCanonicalInstanceLifecycleClient lifecycle,
      OrdinaryFirstWalkCurrentness serving,
      OrdinaryFirstWalkIssuerBootstrap issuers,
      OrdinaryFirstWalkInitialAccountBarrierObservationSource initialBarriers,
      OrdinaryDevRegionIncarnationSource incarnations,
      ExpiredGameplayAdmissionSettlementOwner firstWalkExpiredAdmissions,
      ReusingPinnedRedisClient firstWalkCoordinationRedis) {
    return new OrdinaryFirstWalkAdmission(
        NS,
        dsl,
        firstWalkCoordinationRedis.uri(),
        runtime,
        scheduler,
        roster,
        REGION_LEASE,
        new OrdinaryFirstWalkAdmission.AccountSources(entitlements, leases, capacity, jwks),
        new OrdinaryFirstWalkAdmission.WorldSources(
            players.published(),
            players.rosters(),
            players.actors(),
            placements,
            new CanonicalInitialPlayerLocationRegionResolver(
                placements, new CanonicalRegionBootstrapAssignmentResolver(lifecycle))),
        new OrdinaryFirstWalkAdmission.RegistrationSources(
            serving, issuers, initialBarriers, incarnations),
        firstWalkExpiredAdmissions,
        Clock.systemUTC());
  }

  @Bean
  OrdinaryGameplayHelpTopics firstWalkHelpTopics(OrdinaryFirstWalkPlayerSources players) {
    return players.helpTopics();
  }

  @Bean
  InitialGameplayLoginRedisBinding firstWalkLoginCoordination(
      FirstWalkWorkload workload, PinnedRedisClient firstWalkCoordinationRedis) {
    return new InitialGameplayLoginRedisBinding(
        workload.setting("coordination-binding-id"),
        () -> firstWalkCoordinationRedis.connect(ByteArrayCodec.INSTANCE),
        ACKNOWLEDGEMENTS);
  }

  @Bean
  InitialGameplayLoginCoordinationQualification firstWalkLoginQualification(
      InitialGameplayLoginRedisBinding firstWalkLoginCoordination,
      GrpcFirstWalkIssuerCohortSourceClient cohorts,
      OrdinaryFirstWalkIssuerCurrentness currentness) {
    return new OrdinaryFirstWalkLoginQualification(
        firstWalkLoginCoordination.protectedBindingId(),
        new OrdinaryFirstWalkLoginQualification.Registrations() {
          @Override
          public Identity current(Deadline deadline) {
            return cohorts.readCurrent(UUID.randomUUID(), deadline).request().identity();
          }

          @Override
          public Current read(Identity expected, Deadline deadline) {
            return currentness.read(expected, deadline, null);
          }
        });
  }

  /** Scripts for ending admissions and for the capacity reads that Account makes back. */
  private static RedisScriptCatalog admittedScripts() {
    return RedisScriptCatalog.fromContributions(
        List.of(
            new CanonicalGameplayOriginalNewAdmittedLogoutRedisScriptContribution(),
            new CanonicalGameplayOriginalNewFinalAdmissionRedisScriptContribution(),
            new CanonicalGameplayIssuerBindingLocalRedisScriptContribution(),
            new CanonicalGameplayIssuerBindingLocalReleaseRedisScriptContribution(),
            new CanonicalGameplayIssuerBindingLocalRetirementRedisScriptContribution(),
            new CanonicalGameplayAdmittedRegionBindingRetireRedisScriptContribution(),
            new CanonicalGameplayOriginalNewCandidateClosureRedisScriptContribution()));
  }

  @Bean
  AdmittedGameplayTeardownConfiguration.Sources firstWalkTeardownSources(
      DSLContext dsl,
      PinnedRedisClient firstWalkCoordinationRedis,
      GrpcFirstWalkIssuerCohortSourceClient cohorts,
      OrdinaryFirstWalkIssuerBootstrap issuers,
      AccountTenantCapacityClient capacity,
      ObjectProvider<ConnectedAdmissions> connected) {
    // A finished admission has no public target any more, so its issuer is World's current one.
    BudgetedCurrentIssuerStateSource current =
        budget ->
            issuers
                .currentSource(
                    cohorts
                        .readCurrent(
                            UUID.randomUUID(),
                            Deadline.after(REGISTRATION_READ_SECONDS, TimeUnit.SECONDS))
                        .request()
                        .identity())
                .readFreshCurrentState(budget);
    var cleanup = RegionalPlayConfiguration.RecoveryConnections.bounded(dsl);
    return new AdmittedGameplayTeardownConfiguration.Sources(
        cleanup,
        firstWalkCoordinationRedis,
        admittedScripts(),
        tags(cleanup),
        current,
        capacity,
        // The open connections use this teardown themselves, so they are looked up when asked.
        () -> connected.getObject().transitionIds(),
        Clock.systemUTC());
  }

  /** Ends expired attempts that never reached FINAL, for PLAY on demand and after a restart. */
  @Bean
  ExpiredGameplayAdmissionSettlementOwner firstWalkExpiredAdmissions(
      AdmittedGameplayTeardownConfiguration.Sources firstWalkTeardownSources,
      CanonicalGameplayAdmittedTeardownOwner finals,
      AccountGameplayAdmissionLeaseClient leases) {
    return new ExpiredGameplayAdmissionSettlementOwner(
        NS,
        firstWalkTeardownSources.dsl(),
        firstWalkTeardownSources.coordination(),
        firstWalkTeardownSources.scripts(),
        firstWalkTeardownSources.tags(),
        firstWalkTeardownSources.issuerSource(),
        finals::resolveFinal,
        leases::settleExpired);
  }

  @Bean
  ExpiredGameplayAdmissionSettlementOwner.Sweep firstWalkExpiredAdmissionSweep(
      ExpiredGameplayAdmissionSettlementOwner firstWalkExpiredAdmissions) {
    return new ExpiredGameplayAdmissionSettlementOwner.Sweep(firstWalkExpiredAdmissions);
  }

  /** Account resolves the published realm here for WORLDS, REALMS and JOIN. */
  @Bean
  BindableService firstWalkAdmissionDecisionRead(
      OrdinaryFirstWalkPlayerSources players, GrpcFirstWalkInstanceSourceClient instances) {
    var receiver =
        CanonicalGameplayAdmissionDecisionReadGrpcService.ordinaryFirstWalkSource(
            players.bindings(),
            players.routes(),
            players.published(),
            players.launches(),
            instances);
    return () -> CanonicalGameplayAdmissionDecisionReadConfiguration.bindDecisionReads(receiver);
  }

  /** Account confirms a FINAL admission here before it commits its own side. */
  @Bean
  BindableService firstWalkFinalAdmissionRead(
      DSLContext dsl, PinnedRedisClient firstWalkCoordinationRedis) {
    var guard = new CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard(NS);
    var receiver =
        new CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService(
            new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
                dsl, firstWalkCoordinationRedis, tags(dsl), NS, Clock.systemUTC()),
            guard,
            NS);
    return () ->
        ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor(), guard);
  }

  /** Account reads the durable capacity execution here before it commits or releases a place. */
  @Bean
  BindableService firstWalkCapacityExecutionRead(
      DSLContext dsl, PinnedRedisClient firstWalkCoordinationRedis) {
    var guard = new CanonicalGameplayOriginalNewCapacityExecutionReadWorkloadGuard(NS);
    var receiver =
        new CanonicalGameplayOriginalNewCapacityExecutionReadGrpcService(
            new CanonicalGameplayOriginalNewCapacityExecutionOwner(
                dsl, firstWalkCoordinationRedis, admittedScripts(), Clock.systemUTC(), tags(dsl)),
            guard,
            NS);
    return () ->
        ServerInterceptors.interceptForward(receiver, new GrpcPeerIdentityInterceptor(), guard);
  }

  /** Account presents only its certificate, which the receiver's own guard checks. */
  @Bean
  WorkloadGrpcMethods firstWalkCapacityExecutionMethods() {
    return WorkloadGrpcMethods.ofServices(
        OriginalNewCapacityExecutionReadServiceGrpc.getServiceDescriptor());
  }

  private static CanonicalGameplayTenantGameplayTagRepository tags(DSLContext dsl) {
    return new CanonicalGameplayTenantGameplayTagRepository(dsl, NS, 1);
  }

  private static ServiceEndpointsProperties account() {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(FirstWalkWorkload.endpoint("account-service", 6565));
    return endpoints;
  }
}
