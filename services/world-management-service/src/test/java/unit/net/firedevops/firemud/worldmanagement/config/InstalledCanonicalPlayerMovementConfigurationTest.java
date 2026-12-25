package net.firedevops.firemud.worldmanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.BindableService;
import io.grpc.ServerServiceDefinition;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.GrpcAuthProperties;
import net.firedevops.firemud.worldmanagement.client.GrpcGameSessionCanonicalInitialAdmissionOwnerClient;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.service.impl.RunOwnedFixtureLookWorldGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationGrpcService;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationManualFactory;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationManualFactory.Components;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationManualFactory.MovementBinding;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationPeerInterceptor;
import net.firedevops.firemud.worldmanagement.tenant.CanonicalInitialPlayerLocationService;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

class InstalledCanonicalPlayerMovementConfigurationTest {
  @Test
  void fixturePlacementAndLookRemainBoundToFixtureOnlyComponentsWhenMovementIsEnabled() {
    var fixture = mock(Components.class);
    var movement = mock(Components.class);
    var fixtureOwner = mock(CanonicalInitialPlayerLocationService.class);
    var movementOwner = mock(CanonicalInitialPlayerLocationService.class);
    var fixtureService = mock(CanonicalInitialPlayerLocationGrpcService.class);
    var fixtureInterceptor = mock(CanonicalInitialPlayerLocationPeerInterceptor.class);
    var movementBinding = mock(MovementBinding.class);
    when(fixture.locationOwner()).thenReturn(fixtureOwner);
    when(movement.locationOwner()).thenReturn(movementOwner);
    when(fixture.service()).thenReturn(fixtureService);
    when(fixture.peerInterceptor()).thenReturn(fixtureInterceptor);
    when(fixtureService.bindService())
        .thenReturn(ServerServiceDefinition.builder("test.fixture.placement").build());

    // Real Spring bean methods and conditions; stub only the factories that would open
    // native owner channels. No storage, TLS peer or live RPC is fabricated.
    try (var ownerClient =
            mockConstruction(GrpcGameSessionCanonicalInitialAdmissionOwnerClient.class);
        var locations = mockStatic(CanonicalInitialPlayerLocationManualFactory.class)) {
      locations
          .when(() ->
              CanonicalInitialPlayerLocationManualFactory.create(
                  eq("dev"), any(), any(), any(), any(), any(), any(), eq(true)))
          .thenReturn(fixture);
      locations
          .when(() ->
              CanonicalInitialPlayerLocationManualFactory.create(
                  eq("dev"), any(), any(), any(), any(), any(), any()))
          .thenReturn(movement);
      locations
          .when(() ->
              CanonicalInitialPlayerLocationManualFactory.createMovement(
                  eq("dev"), any(), any(), same(movementOwner), any(), any(), any()))
          .thenReturn(movementBinding);

      new ApplicationContextRunner()
          .withUserConfiguration(
              RunOwnedFixtureInitialAdmissionHoldConfiguration.class,
              InstalledCanonicalPlayerMovementConfiguration.class)
          .withPropertyValues(
              "spring.profiles.active=installed-play-kind,run-owned-kind-world-installation",
              "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true",
              "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT=true",
              "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK=true",
              "FIREMUD_SMOKE_GAME_LOGIC_LEAF_SHA256=" + "a".repeat(64),
              "firemud.world.installed-movement.enabled=true",
              "firemud.grpc.workload-namespace=dev",
              PreV1GateWaivers.PROPERTY + "=false")
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withBean(ServiceEndpointsProperties.class, () -> mock(ServiceEndpointsProperties.class))
          .withBean(CommonGrpcClientProperties.class, () -> mock(CommonGrpcClientProperties.class))
          .withBean(GrpcChannelFactory.class, () -> mock(GrpcChannelFactory.class))
          .withBean(RoomService.class, () -> mock(RoomService.class))
          .withBean(
              RunOwnedCanonicalWorldLaunchEvidenceProvider.class,
              () -> mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class))
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
          .withBean(
              GrpcAuthProperties.class,
              () -> {
                var auth = new GrpcAuthProperties();
                auth.setPublicMethods(
                    List.of(
                        CanonicalPlayerMovementServiceGrpc.getReadMovementRouteMethod()
                            .getFullMethodName(),
                        CanonicalPlayerMovementServiceGrpc.getCommitMovementMethod()
                            .getFullMethodName(),
                        CanonicalPlayerMovementServiceGrpc.getReadMovementReceiptMethod()
                            .getFullMethodName(),
                        CanonicalPlayerMovementServiceGrpc.getSettleMovementMethod()
                            .getFullMethodName()));
                return auth;
              })
          .run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(Components.class).values())
                .containsExactlyInAnyOrder(fixture, movement);
            var placement = context.getBean("installedFixtureLocation", BindableService.class);
            assertThat(placement.bindService().getServiceDescriptor().getName())
                .isEqualTo("test.fixture.placement");
            assertThat(context.getBean("installedFixtureLookWorldGrpcService"))
                .isInstanceOf(RunOwnedFixtureLookWorldGrpcService.class);
            assertThat(context.getBean("installedMovementBinding")).isSameAs(movementBinding);
            assertThat(ownerClient.constructed()).hasSize(1);
            verify(fixture).service();
            verify(fixture).peerInterceptor();
            verify(fixture).locationOwner();
            verify(movement).locationOwner();
            verify(movement, never()).service();
            verify(movement, never()).peerInterceptor();
          });
    }
  }
}
