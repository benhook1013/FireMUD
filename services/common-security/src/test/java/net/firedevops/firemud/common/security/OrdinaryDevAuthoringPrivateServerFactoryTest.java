package net.firedevops.firemud.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerServiceDefinition;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.account.v1.AccountStartSessionAdmissionProtectionServiceGrpc;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.DraftTerminalReadGrpcLimits;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.SelectedOwnerWorldInventoryReadEvidence;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldVersionStateServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignDraftTerminalReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.OriginalTenantCreationOutcomeReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.TenantCreationServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldAuthoredSourceIntakeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldAuthoredVersionIdentityServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldDraftTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldOriginalDraftGraphApplyServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalCompletionServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublishedStartLocationReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedDraftPublicationFreezeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedOwnerInventoryReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionAcquisitionServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionAdmissionProtectionSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionWorldParticipationAcquisitionServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionWorldParticipationHistoricalReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionWorldParticipationSettlementServiceGrpc;
import net.firedevops.firemud.common.account.startsession.AccountInitialAdmissionSettlementReadGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionGrpcCodec;
import net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignStartSessionLaunchDescriptorServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignStartSessionTemplateAssociationReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.PublishedRealmEntryPolicyServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.TenantIdentityServiceGrpc;
import net.firedevops.firemud.gamesession.v1.AccountInitialAdmissionSettlementReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalInitialAdmissionOwnerProofReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc;
import net.firedevops.firemud.gamesession.v1.HistoricalOriginalStartSessionOwnerEvidenceReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.OriginalStartSessionCurrentAttemptReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstanceReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkIssuerCohortReadServiceGrpc;
import org.junit.jupiter.api.Test;

class OrdinaryDevAuthoringPrivateServerFactoryTest {
  @Test
  void requiresExactPurposeDescriptorsAndRetainsFiniteTransportCeilings() {
    assertThat(GrpcRequestBytePolicy.ordinaryDevWorldAuthoring().transportMaximumBytes())
        .isEqualTo(SelectedOwnerWorldInventoryReadEvidence.MAX_WIRE_BYTES);
    for (var purpose : OrdinaryDevAuthoringPrivateServerFactory.Purpose.values()) {
      var exact = expectedMethods(purpose);
      var unrelated = new ArrayList<>(exact);
      unrelated.set(
          0,
          WorldManagementServiceGrpc.getPingMethod());
      var sameName = new ArrayList<>(exact);
      sameName.set(0, exact.getFirst().toBuilder().build());
      var server = mock(Server.class);
      try (var factories =
          mockConstruction(
              BoundedGrpcServerFactory.class,
              (factory, context) -> {
                var arguments = context.arguments();
                var actual = (GrpcRequestBytePolicy) arguments.get(5);
                actual.requireExactlyRegistered(definitions(exact));
                int maximum =
                    switch (purpose) {
                      case WORLD -> SelectedOwnerWorldInventoryReadEvidence.MAX_WIRE_BYTES;
                      case GDS_TENANT_CREATION -> 4096;
                      case GDS_DRAFT_SOURCE_DELIVERY ->
                          DevInitialDraftSourceDeliveryGrpcCodec.MAX_REQUEST_WIRE_BYTES;
                      case GDS_SOURCE_READ -> DraftTerminalReadGrpcLimits.MAX_REQUEST_WIRE_BYTES;
                      case WORLD_FIRST_WALK_READ, GDS_FIRST_WALK_LAUNCH_READ ->
                          GrpcRequestBytePolicy.ORDINARY_MAXIMUM_BYTES;
                      case GAME_SESSION_FIRST_WALK_LAUNCH_READ ->
                          AccountInitialAdmissionSettlementReadGrpcCodec.MAX_REQUEST_WIRE_BYTES;
                      case ACCOUNT_FIRST_WALK_LAUNCH_PROTECTION ->
                          AccountStartSessionActivationProtectionAcquisitionGrpcCodec
                              .MAX_REQUEST_WIRE_BYTES;
                    };
                assertThat(actual.transportMaximumBytes()).isEqualTo(maximum);
                assertThat(arguments.get(6)).isEqualTo(maximum);
                when(factory.createServer()).thenReturn(server);
              })) {
        assertThat(create(purpose, definitions(exact))).isSameAs(server);
        assertThatThrownBy(() -> create(purpose, definitions(unrelated)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Exact closed private authoring method descriptors required");
        assertThatThrownBy(() -> create(purpose, definitions(sameName)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Exact closed private authoring method descriptors required");
        assertThatThrownBy(() -> create(purpose, definitions(exact.subList(1, exact.size()))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Exact closed private authoring method descriptors required");
        // The real factory rejects all three before constructing the lower-level server.
        assertThat(factories.constructed()).hasSize(1);
      }
    }
  }

  private static List<MethodDescriptor<?, ?>> expectedMethods(
      OrdinaryDevAuthoringPrivateServerFactory.Purpose purpose) {
    return switch (purpose) {
      case WORLD ->
          List.of(
              WorldMountedAuthoringTargetServiceGrpc.getVerifyMountedAuthoringTargetMethod(),
              WorldAuthoredSourceIntakeServiceGrpc.getIntakeAuthoredWorldSourceMethod(),
              WorldAuthoredSourceIntakeServiceGrpc.getReadAuthoredWorldSourceIntakeMethod(),
              WorldAuthoredSourceIntakeServiceGrpc.getReadAuthoredWorldSourceIntakeByIdMethod(),
              WorldAuthoredVersionIdentityServiceGrpc.getAssociateAuthoredWorldVersionMethod(),
              WorldOriginalDraftGraphApplyServiceGrpc.getApplyOriginalDraftGraphMethod(),
              WorldDraftTerminalReadServiceGrpc.getReadWorldDraftTerminalOutcomeMethod(),
              WorldSelectedDraftPublicationFreezeServiceGrpc
                  .getBeginVersionPublicationFreezeMethod(),
              WorldSelectedDraftPublicationFreezeServiceGrpc
                  .getReadSelectedPublicationArtifactInventoryMethod(),
              WorldSelectedOwnerInventoryReadServiceGrpc.getReadSelectedOwnerWorldInventoryMethod(),
              WorldPublishedStartLocationReadServiceGrpc.getReadWorldPublishedStartLocationMethod(),
              WorldPublicationTerminalCompletionServiceGrpc.getCompleteVersionPublicationMethod(),
              WorldPublicationTerminalReadServiceGrpc.getReadPublicationTerminalMethod(),
              WorldManagementServiceGrpc.getGetDraftDesignDigestMethod());
      case GDS_TENANT_CREATION ->
          List.of(
              TenantCreationServiceGrpc.getCreateAuthorizedTenantMethod(),
              TenantCreationServiceGrpc.getCloseOriginalTenantCreationMethod());
      case GDS_DRAFT_SOURCE_DELIVERY ->
          List.of(DevInitialDraftSourceDeliveryServiceGrpc.getDeliverInitialDraftSourceMethod());
      case GDS_SOURCE_READ ->
          List.of(
              AuthoredWorldSourceReadServiceGrpc.getResolveAuthoredWorldSourceMethod(),
              AuthoredWorldVersionStateServiceGrpc.getGetAuthoredWorldVersionStateMethod(),
              OriginalTenantCreationOutcomeReadServiceGrpc
                  .getResolveOriginalTenantCreationOutcomeMethod(),
              GameDesignDraftTerminalReadServiceGrpc.getReadGameDesignDraftTerminalOutcomeMethod());
      case WORLD_FIRST_WALK_READ ->
          List.of(
              WorldFirstWalkInstanceReadServiceGrpc.getReadCurrentFirstWalkInstanceMethod(),
              WorldFirstWalkIssuerCohortReadServiceGrpc
                  .getReadCurrentFirstWalkIssuerCohortMethod());
      case GDS_FIRST_WALK_LAUNCH_READ ->
          List.of(
              AuthoredWorldSourceReadServiceGrpc.getResolveAuthoredWorldSourceMethod(),
              TenantIdentityServiceGrpc.getResolveFreshTenantCreationMethod(),
              PublishedRealmEntryPolicyServiceGrpc.getResolvePublishedRealmEntryPolicyMethod(),
              PublishedRealmEntryPolicyServiceGrpc.getListPublishedRealmEntryPoliciesMethod(),
              GameDesignStartSessionTemplateAssociationReadServiceGrpc
                  .getReadStartSessionTemplateAssociationMethod(),
              GameDesignStartSessionLaunchDescriptorServiceGrpc
                  .getResolveStartSessionLaunchDescriptorMethod(),
              GameDesignServiceGrpc.getResolveLaunchDescriptorMethod(),
              GameDesignServiceGrpc.getGetLaunchDescriptorMethod(),
              GameDesignServiceGrpc.getGetCompleteLaunchBindingMethod());
      case GAME_SESSION_FIRST_WALK_LAUNCH_READ ->
          List.of(
              HistoricalOriginalStartSessionOwnerEvidenceReadServiceGrpc
                  .getReadHistoricalOriginalStartSessionOwnerEvidenceMethod(),
              OriginalStartSessionCurrentAttemptReadServiceGrpc
                  .getReadOriginalStartSessionCurrentAttemptMethod(),
              GameSessionControlPlaneServiceGrpc
                  .getGetCanonicalGameInstanceLaunchAssociationMethod(),
              GameSessionControlPlaneServiceGrpc.getVerifyPendingWorldLaunchReadMethod(),
              CanonicalInitialAdmissionOwnerProofReadServiceGrpc
                  .getGetCanonicalInitialAdmissionOwnerProofMethod(),
              AccountInitialAdmissionSettlementReadServiceGrpc
                  .getGetAccountInitialAdmissionSettlementMethod());
      case ACCOUNT_FIRST_WALK_LAUNCH_PROTECTION ->
          List.of(
              AccountStartSessionWorldParticipationAcquisitionServiceGrpc
                  .getAcquireStartSessionWorldParticipationMethod(),
              AccountStartSessionWorldParticipationSettlementServiceGrpc
                  .getSettleOriginalStartSessionWorldParticipationMethod(),
              AccountStartSessionWorldParticipationHistoricalReadServiceGrpc
                  .getReadHistoricalStartSessionWorldParticipationMethod(),
              AccountStartSessionActivationProtectionAcquisitionServiceGrpc
                  .getAcquireOriginalStartSessionActivationProtectionMethod(),
              AccountStartSessionActivationProtectionSettlementServiceGrpc
                  .getSettleOriginalStartSessionActivationProtectionMethod(),
              AccountStartSessionAdmissionProtectionServiceGrpc
                  .getAcquireStartSessionAdmissionProtectionMethod(),
              AccountStartSessionAdmissionProtectionSettlementServiceGrpc
                  .getSettleOriginalStartSessionAdmissionProtectionMethod());
    };
  }

  private static List<ServerServiceDefinition> definitions(List<MethodDescriptor<?, ?>> methods) {
    var services = new LinkedHashMap<String, ServerServiceDefinition.Builder>();
    for (var method : methods) {
      String service = MethodDescriptor.extractFullServiceName(method.getFullMethodName());
      var builder = services.computeIfAbsent(service, ServerServiceDefinition::builder);
      addMethod(builder, method);
    }
    return services.values().stream().map(ServerServiceDefinition.Builder::build).toList();
  }

  private static <A, B> void addMethod(
      ServerServiceDefinition.Builder service, MethodDescriptor<A, B> method) {
    service.addMethod(method, (call, headers) -> new ServerCall.Listener<A>() {});
  }

  private static Server create(
      OrdinaryDevAuthoringPrivateServerFactory.Purpose purpose,
      List<ServerServiceDefinition> methods) {
    return OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
        true,
        "playable-dev",
        "127.0.0.1:23456",
        purpose,
        mock(KeyManagerFactory.class),
        mock(TrustManagerFactory.class),
        mock(LoggingInterceptor.class),
        mock(MetricsInterceptor.class),
        mock(TracingInterceptor.class),
        methods);
  }

  @Test
  void privateOptInRejectsWildcardPublicOrOldFixtureNamespace() {
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        true, "playable-dev", "127.0.0.1:23456");
    OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
        true, "playable-dev", "10.12.23.45:23456");
    for (String address :
        List.of(
            "0.0.0.0:23456",
            "localhost:23456",
            "8.8.8.8:23456",
            "127.0.0.1:0",
            "10.0.256.1:23456")) {
      assertThatThrownBy(() ->
              OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
                  true, "playable-dev", address))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() ->
            OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
                false, "playable-dev", "127.0.0.1:23456"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            OrdinaryDevAuthoringPrivateServerFactory.requirePrivateBinding(
                true, "dev", "127.0.0.1:23456"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
