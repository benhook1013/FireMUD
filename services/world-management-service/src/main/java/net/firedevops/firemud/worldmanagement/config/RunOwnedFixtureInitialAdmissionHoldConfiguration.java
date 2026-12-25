package net.firedevops.firemud.worldmanagement.config;

import io.grpc.BindableService;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.worldmanagement.client.GrpcGameSessionCanonicalInitialAdmissionOwnerClient;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.service.impl.RunOwnedFixtureLookWorldGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationManualFactory;
import net.firedevops.firemud.worldmanagement.tenant.RunOwnedFixturePendingHoldReconciler;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredSourceIntakeRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredVersionIdentityRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldOwner;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInitialAdmissionHoldRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociationRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceLifecycleReadGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceLifecycleReadRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldCompleteLaunchBindingRepository;
import net.firedevops.firemud.worldmanagement.v1.RunOwnedFixtureLookWorldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInitialAdmissionHoldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstanceLifecycleReadServiceGrpc;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Registers the canonical initial-admission hold RPC for the run-owned Compose fixture, so Game
 * Session can hold the fixture World instance before its first OPEN. Human holds keep their
 * existing unregistered composition.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
    havingValue = "true")
public class RunOwnedFixtureInitialAdmissionHoldConfiguration {
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  /** Reject caller credentials on tokenless fixture RPCs; the handlers still check mTLS. */
  @Bean
  @GlobalServerInterceptor
  ServerInterceptor lifecycleReadWorkloadOnlyInterceptor() {
    return new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        String method = call.getMethodDescriptor().getFullMethodName();
        if ((WorldCanonicalInstanceLifecycleReadServiceGrpc
                    .getReadWorldCanonicalInstanceLifecycleMethod()
                    .getFullMethodName()
                    .equals(method)
                || WorldCanonicalInstanceLifecycleReadServiceGrpc
                    .getReadRunOwnedFixtureStartRoomMethod()
                    .getFullMethodName()
                    .equals(method)
                || RunOwnedFixtureLookWorldServiceGrpc.getReadRunOwnedFixtureLookRoomMethod()
                    .getFullMethodName()
                    .equals(method)
                || WorldCanonicalInitialAdmissionHoldServiceGrpc
                    .getAcquireCanonicalInitialAdmissionHoldMethod()
                    .getFullMethodName()
                    .equals(method)
                || WorldCanonicalInitialAdmissionHoldServiceGrpc
                    .getReadCanonicalInitialAdmissionHoldIdentityMethod()
                    .getFullMethodName()
                    .equals(method)
                || WorldCanonicalInitialAdmissionHoldServiceGrpc
                    .getReadCanonicalInitialAdmissionHoldStateMethod()
                    .getFullMethodName()
                    .equals(method))
            && headers.containsKey(AUTHORIZATION)) {
          call.close(
              Status.PERMISSION_DENIED.withDescription(
                  "World fixture RPC accepts only the authenticated workload identity"),
              new Metadata());
          return new ServerCall.Listener<>() {};
        }
        return next.startCall(call, headers);
      }
    };
  }

  @Bean(destroyMethod = "close")
  GrpcGameSessionCanonicalInitialAdmissionOwnerClient runOwnedFixtureGameSessionOwnerClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      @Value("${firemud.grpc.workload-namespace:}") String namespace)
      throws IOException {
    var client =
        new GrpcGameSessionCanonicalInitialAdmissionOwnerClient(
            endpoints, tlsProperties, channelFactory, namespace);
    client.init();
    return client;
  }

  @Bean
  WorldCanonicalInstanceAssociationRepository runOwnedFixtureInstanceAssociationRepository(
      DSLContext dsl) {
    return new WorldCanonicalInstanceAssociationRepository(
        dsl,
        new WorldCompleteLaunchBindingRepository(dsl),
        new WorldAuthoredSourceIntakeRepository(dsl),
        new WorldAuthoredVersionIdentityRepository(dsl));
  }

  @Bean
  WorldCanonicalInstanceLifecycleReadRepository runOwnedFixtureInstanceLifecycleReadRepository(
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      WorldCanonicalInstanceAssociationRepository associations) {
    return new WorldCanonicalInstanceLifecycleReadRepository(dsl, transactionManager, associations);
  }

  /** Game Session's JOIN resolution reads the exact canonical instance lifecycle here. */
  @Bean
  WorldCanonicalInstanceLifecycleReadGrpcService runOwnedFixtureInstanceLifecycleReadGrpcService(
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return WorldCanonicalInstanceLifecycleReadGrpcService.fixtureOnly(lifecycle, namespace);
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnProperty(name = "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT", havingValue = "true")
  CanonicalInitialPlayerLocationManualFactory.Components installedFixtureLocationComponents(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldCanonicalInstanceAssociationRepository associations,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      Environment environment,
      @Value("${firemud.grpc.workload-namespace:}") String namespace)
      throws IOException {
    if (!environment.acceptsProfiles(Profiles.of("installed-play-kind"))
        || PreV1GateWaivers.from(environment).enabled()) {
      throw new IllegalStateException(
          "Fixture placement requires the protected installed smoke profile");
    }
    return CanonicalInitialPlayerLocationManualFactory.create(
        namespace, dsl, transactions, associations, endpoints, tls, channels, true);
  }

  @Bean
  @ConditionalOnProperty(name = "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT", havingValue = "true")
  BindableService installedFixtureLocation(
      @Qualifier("installedFixtureLocationComponents")
          CanonicalInitialPlayerLocationManualFactory.Components components) {
    return () -> ServerInterceptors.intercept(components.service(), components.peerInterceptor());
  }

  @Bean
  @ConditionalOnProperty(name = PreV1GateWaivers.PROPERTY, havingValue = "true")
  RunOwnedFixtureLookWorldGrpcService runOwnedFixtureLookWorldGrpcService(
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      RoomService rooms,
      Environment environment,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    if (!PreV1GateWaivers.from(environment).enabled()) {
      throw new IllegalStateException("Run-owned fixture LOOK requires pre-v1 gate waivers");
    }
    return new RunOwnedFixtureLookWorldGrpcService(lifecycle, rooms, namespace);
  }

  @Bean
  @ConditionalOnProperty(name = "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK", havingValue = "true")
  RunOwnedFixtureLookWorldGrpcService installedFixtureLookWorldGrpcService(
      WorldCanonicalInstanceLifecycleReadRepository lifecycle,
      RoomService rooms,
      @Qualifier("installedFixtureLocationComponents")
          CanonicalInitialPlayerLocationManualFactory.Components components,
      Environment environment,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_SMOKE_GAME_LOGIC_LEAF_SHA256:}") String gameLogicLeaf) {
    if (PreV1GateWaivers.from(environment).enabled()
        || !environment.acceptsProfiles(Profiles.of("installed-play-kind"))) {
      throw new IllegalStateException("World LOOK requires the protected installed smoke profile");
    }
    return RunOwnedFixtureLookWorldGrpcService.installed(
        lifecycle, rooms, namespace, components.locationOwner(), gameLogicLeaf);
  }

  @Bean
  WorldCanonicalInitialAdmissionHoldRepository runOwnedFixtureHoldRepository(
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      WorldCanonicalInstanceAssociationRepository associations,
      WorldCanonicalInstanceLifecycleReadRepository lifecycle) {
    return new WorldCanonicalInitialAdmissionHoldRepository(
        dsl, transactionManager, associations, lifecycle);
  }

  @Bean
  WorldCanonicalInitialAdmissionHoldOwner runOwnedFixtureHoldOwner(
      WorldCanonicalInitialAdmissionHoldRepository holds,
      GrpcGameSessionCanonicalInitialAdmissionOwnerClient gameSessionOwner) {
    return new WorldCanonicalInitialAdmissionHoldOwner(holds, gameSessionOwner);
  }

  @Bean
  RunOwnedFixturePendingHoldReconciler runOwnedFixturePendingHoldReconciler(
      WorldCanonicalInitialAdmissionHoldRepository holds,
      WorldCanonicalInitialAdmissionHoldOwner owner,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      MeterRegistry meters) {
    return new RunOwnedFixturePendingHoldReconciler(
        after -> holds.readFixturePendingPage(namespace, after),
        owner::settleFromAuthenticatedOwnerRead,
        meters);
  }

  @Bean
  WorldCanonicalInitialAdmissionHoldGrpcService runOwnedFixtureInitialAdmissionHoldGrpcService(
      WorldCanonicalInitialAdmissionHoldOwner owner,
      WorldCanonicalInstanceAssociationRepository associations,
      RunOwnedCanonicalWorldLaunchEvidenceProvider fixtureSources,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return WorldCanonicalInitialAdmissionHoldGrpcService.forRunOwnedFixture(
        owner, associations, namespace, fixtureSources);
  }
}
