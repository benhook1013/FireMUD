package net.firedevops.firemud.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.account.v1.AccountDraftCommitOrderReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeAuthorizationServiceGrpc;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountOriginalDraftOrderServiceGrpc;
import net.firedevops.firemud.account.v1.AccountPublicationAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeWorldClosureAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedPublicationOrderServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedPublicationSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionAcquisitionServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionAdmissionProtectionServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionAdmissionProtectionSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionWorldParticipationAcquisitionServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionWorldParticipationHistoricalReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionWorldParticipationSettlementServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationScriptingServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationSelectedSourceIntakeCommandServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationSelectedSourceIntakeTerminalReadServiceGrpc;
import net.firedevops.firemud.common.account.startsession.AccountInitialAdmissionSettlementReadGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftPhaseCredentials;
import net.firedevops.firemud.common.authoring.DraftTerminalReadGrpcLimits;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.automation.sourceintake.AutomationSelectedSourceIntakeCommandGrpcCodec;
import net.firedevops.firemud.common.entity.sourceintake.EntitySelectedSourceIntakeCommandGrpcCodec;
import net.firedevops.firemud.common.gamelogic.GameLogicIntakeRetainProtoCodec;
import net.firedevops.firemud.common.gamelogic.GameplayRuleSourceReadGrpcCodec;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationSettlementGrpcCodec;
import net.firedevops.firemud.common.publication.SelectedOwnerWorldInventoryReadEvidence;
import net.firedevops.firemud.common.world.CanonicalGameplayRosterReferenceEvidence;
import net.firedevops.firemud.common.world.WorldOriginalStartSessionActivationTerminalReadGrpcCodec;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.CanonicalPreseededActorAssignmentServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.EntityManagementServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.EntitySelectedSourceIntakeCommandServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.EntitySelectedSourceIntakeTerminalReadServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryLookEntityServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldVersionStateServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignDraftTerminalReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignGameplayRuleSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignPublicationTerminalReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignSelectedDraftPublicationReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignSelectedOwnerIntakeSourceServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignStartSessionLaunchDescriptorServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignStartSessionTemplateAssociationReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.OriginalTenantCreationOutcomeReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.PublishedRealmEntryPolicyServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.TenantCreationServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.TenantIdentityServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.GameLogicGameplayRuleIntakeServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.GameLogicGameplayRuleIntakeTerminalReadServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.GameLogicServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.OrdinaryLookServiceGrpc;
import net.firedevops.firemud.gamesession.v1.AccountInitialAdmissionSettlementReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayAdmissionDecisionReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayRosterOwnerReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalInitialAdmissionOwnerProofReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatchReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc;
import net.firedevops.firemud.gamesession.v1.HistoricalOriginalStartSessionOwnerEvidenceReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.OriginalStartSessionCurrentAttemptReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.OrdinaryLookWorldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldAuthoredSourceIntakeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldAuthoredVersionIdentityServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInitialAdmissionHoldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstanceLifecycleReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstancePreparationServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldDraftTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstanceReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkIssuerCohortReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldOriginalDraftGraphApplyServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldOriginalStartSessionActivationTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldOriginalStartSessionProtectedActivationServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalCompletionServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublishedStartLocationReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedDraftPublicationFreezeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedOwnerInventoryReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldStartSessionExecutionTerminalReadServiceGrpc;
import org.junit.jupiter.api.Test;
import org.springframework.grpc.server.ServerBuilderCustomizer;

class OrdinaryDevAuthoringPrivateServerFactoryTest {
  @Test
  void requiresExactPurposeDescriptorsAndRetainsFiniteTransportCeilings() {
    assertThat(GrpcRequestBytePolicy.ordinaryDevWorldAuthoring().transportMaximumBytes())
        .isEqualTo(SelectedOwnerWorldInventoryReadEvidence.MAX_WIRE_BYTES);
    for (var purpose : OrdinaryDevAuthoringPrivateServerFactory.Purpose.values()) {
      var exact = expectedMethods(purpose);
      var unrelated = new ArrayList<>(exact);
      unrelated.set(0, WorldManagementServiceGrpc.getPingMethod());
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
                      case WORLD_FIRST_WALK_READ,
                          WORLD_FIRST_WALK_PLAYER,
                          GAME_SESSION_FIRST_WALK_MOVEMENT_DISPATCH,
                          WORLD_FIRST_WALK_LOOK,
                          ENTITY_FIRST_WALK_LOOK,
                          GAME_LOGIC_FIRST_WALK_LOOK,
                          GDS_FIRST_WALK_LAUNCH_READ ->
                          GrpcRequestBytePolicy.ORDINARY_MAXIMUM_BYTES;
                      case GAME_SESSION_FIRST_WALK_LAUNCH_READ ->
                          AccountInitialAdmissionSettlementReadGrpcCodec.MAX_REQUEST_WIRE_BYTES;
                      case ACCOUNT_FIRST_WALK_LAUNCH_PROTECTION ->
                          AccountStartSessionActivationProtectionAcquisitionGrpcCodec
                              .MAX_REQUEST_WIRE_BYTES;
                      case WORLD_FIRST_WALK_LAUNCH ->
                          WorldOriginalStartSessionActivationTerminalReadGrpcCodec
                              .MAX_REQUEST_WIRE_BYTES;
                      case GDS_SOURCE_READ, ACCOUNT_DRAFT_ORDER ->
                          DraftTerminalReadGrpcLimits.MAX_REQUEST_WIRE_BYTES;
                      case GDS_REVIEWED_DRAFT ->
                          DevReviewedDraftGrpcCodec.MAX_PUBLISH_REQUEST_WIRE_BYTES;
                      case ACCOUNT_PUBLICATION ->
                          AccountSelectedPublicationSettlementGrpcCodec.MAX_MESSAGE_BYTES;
                      case GDS_PUBLICATION -> GameplayRuleSourceReadGrpcCodec.MAX_WIRE_BYTES;
                      case GAME_LOGIC_PUBLICATION -> GameLogicIntakeRetainProtoCodec.MAX_WIRE_BYTES;
                      case ENTITY_PUBLICATION ->
                          EntitySelectedSourceIntakeCommandGrpcCodec.MAX_REQUEST_WIRE_BYTES;
                      case AUTOMATION_PUBLICATION ->
                          AutomationSelectedSourceIntakeCommandGrpcCodec.MAX_REQUEST_WIRE_BYTES;
                      case ENTITY_PRESEEDED_ASSIGNMENT ->
                          OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES;
                      case GAME_SESSION_PRESEEDED_ROSTER_READ ->
                          CanonicalGameplayRosterReferenceEvidence.MAX_REQUEST_BYTES;
                      case GAME_SESSION_ASSIGNMENT_SOURCE_READ -> 16 * 1024;
                    };
                assertThat(actual.transportMaximumBytes()).isEqualTo(maximum);
                assertThat(arguments.get(6)).isEqualTo(maximum);
                // Every listener permits the clients' pings. Only the creator-credential ones also
                // widen the transport's metadata bound.
                @SuppressWarnings("unchecked")
                var customizers =
                    (List<ServerBuilderCustomizer<NettyServerBuilder>>) arguments.get(1);
                var builder = mock(NettyServerBuilder.class, RETURNS_SELF);
                customizers.forEach(customizer -> customizer.customize(builder));
                verify(builder).permitKeepAliveWithoutCalls(true);
                boolean credentials =
                    switch (purpose) {
                      case GDS_REVIEWED_DRAFT, ACCOUNT_DRAFT_ORDER, ACCOUNT_PUBLICATION -> true;
                      default -> false;
                    };
                verify(builder, times(credentials ? 1 : 0))
                    .maxInboundMetadataSize(DevReviewedDraftPhaseCredentials.MAX_METADATA_BYTES);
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
              WorldOriginalDraftGraphApplyServiceGrpc.getStageWorldPartMethod(),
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
      case WORLD_FIRST_WALK_PLAYER ->
          List.of(
              CanonicalInitialPlayerLocationServiceGrpc.getPlaceInitialPlayerMethod(),
              CanonicalInitialPlayerLocationServiceGrpc.getReadInitialPlayerLocationMethod(),
              CanonicalInitialPlayerLocationServiceGrpc.getReadInitialPlayerLocationRegionMethod(),
              CanonicalInitialPlayerLocationServiceGrpc.getReadCurrentPlacedPlayerLocationMethod(),
              CanonicalPlayerMovementServiceGrpc.getReadMovementRouteMethod(),
              CanonicalPlayerMovementServiceGrpc.getReadMovementReceiptMethod(),
              CanonicalPlayerMovementServiceGrpc.getCommitMovementMethod(),
              CanonicalPlayerMovementServiceGrpc.getSettleMovementMethod());
      case GAME_SESSION_FIRST_WALK_MOVEMENT_DISPATCH ->
          List.of(
              CanonicalMovementDispatchReadServiceGrpc.getVerifyPendingMovementDispatchMethod());
      case WORLD_FIRST_WALK_LOOK ->
          List.of(OrdinaryLookWorldServiceGrpc.getReadOrdinaryLookRoomMethod());
      case ENTITY_FIRST_WALK_LOOK ->
          List.of(OrdinaryLookEntityServiceGrpc.getReadOrdinaryLookGroundMethod());
      case GAME_LOGIC_FIRST_WALK_LOOK ->
          List.of(OrdinaryLookServiceGrpc.getResolveOrdinaryLookMethod());
      case WORLD_FIRST_WALK_LAUNCH ->
          List.of(
              WorldCanonicalInstancePreparationServiceGrpc.getPrepareCanonicalWorldInstanceMethod(),
              WorldStartSessionExecutionTerminalReadServiceGrpc
                  .getReadWorldStartSessionExecutionTerminalMethod(),
              WorldStartSessionExecutionTerminalReadServiceGrpc
                  .getResolveExpiredWorldStartSessionExecutionMethod(),
              WorldOriginalStartSessionProtectedActivationServiceGrpc
                  .getActivateOriginalStartSessionProtectedMethod(),
              WorldOriginalStartSessionActivationTerminalReadServiceGrpc
                  .getReadOriginalStartSessionActivationTerminalEvidenceMethod(),
              WorldOriginalStartSessionActivationTerminalReadServiceGrpc
                  .getResolveExpiredOriginalStartSessionActivationMethod(),
              WorldCanonicalInstanceLifecycleReadServiceGrpc
                  .getReadWorldCanonicalInstanceLifecycleMethod(),
              WorldCanonicalInitialAdmissionHoldServiceGrpc
                  .getAcquireCanonicalInitialAdmissionHoldMethod(),
              WorldCanonicalInitialAdmissionHoldServiceGrpc
                  .getReadCanonicalInitialAdmissionHoldIdentityMethod(),
              WorldCanonicalInitialAdmissionHoldServiceGrpc
                  .getReadCanonicalInitialAdmissionHoldStateMethod(),
              WorldCanonicalInitialAdmissionHoldServiceGrpc
                  .getSettleCanonicalInitialAdmissionHoldMethod());
      case GDS_FIRST_WALK_LAUNCH_READ ->
          List.of(
              AuthoredWorldSourceReadServiceGrpc.getResolveAuthoredWorldSourceMethod(),
              TenantIdentityServiceGrpc.getResolveFreshTenantCreationMethod(),
              PublishedRealmEntryPolicyServiceGrpc.getResolvePublishedRealmEntryPolicyMethod(),
              PublishedRealmEntryPolicyServiceGrpc.getListPublishedRealmEntryPoliciesMethod(),
              PublishedRealmEntryPolicyServiceGrpc.getReadPublishedHelpTopicsMethod(),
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
                  .getGetAccountInitialAdmissionSettlementMethod(),
              net.firedevops.firemud.gamesession.v1.FirstWalkLaunchReceiptReadServiceGrpc
                  .getReadFirstWalkLaunchReceiptMethod(),
              net.firedevops.firemud.gamesession.v1.FirstWalkLaunchReceiptReadServiceGrpc
                  .getResolveExpiredFirstWalkLaunchMethod());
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
      case ENTITY_PRESEEDED_ASSIGNMENT ->
          List.of(
              OrdinaryDevPreseededActorAssignmentServiceGrpc.getAssignPreseededActorMethod(),
              OrdinaryDevPreseededActorAssignmentServiceGrpc.getReadAssignmentReceiptMethod(),
              OrdinaryDevPreseededActorAssignmentServiceGrpc.getResolveExpiredAssignmentMethod(),
              OrdinaryDevPreseededActorAssignmentServiceGrpc.getReadAssignmentOutcomeMethod(),
              CanonicalPreseededActorAssignmentServiceGrpc
                  .getReadPreseededActorRuntimeReferenceMethod(),
              CanonicalPreseededActorAssignmentServiceGrpc
                  .getReadPreseededActorAssignmentReceiptMethod(),
              CanonicalGameplayRosterServiceGrpc.getListPreseededRosterMethod(),
              CanonicalGameplayRosterServiceGrpc.getReadSelectedPreseededAssignmentMethod());
      case GAME_SESSION_PRESEEDED_ROSTER_READ ->
          List.of(
              CanonicalGameplayRosterOwnerReadServiceGrpc
                  .getGetCanonicalGameplayRosterOwnerReadMethod(),
              CanonicalGameplayRosterOwnerReadServiceGrpc
                  .getGetPreseededActorAssignmentOwnerReadMethod(),
              CanonicalGameplayRosterOwnerReadServiceGrpc
                  .getGetCanonicalGameplayRosterReferenceMethod());
      case GAME_SESSION_ASSIGNMENT_SOURCE_READ ->
          List.of(
              CanonicalGameplayAdmissionDecisionReadServiceGrpc
                  .getListVisiblePublicProductionAdmissionTargetsMethod(),
              CanonicalGameplayAdmissionDecisionReadServiceGrpc
                  .getGetPublishedRealmAdmissionOwnerReadMethod());
      case GDS_REVIEWED_DRAFT ->
          List.of(
              DevReviewedDraftProposalServiceGrpc.getStageWorldPartMethod(),
              DevReviewedDraftProposalServiceGrpc.getPrepareReviewedDraftMethod(),
              DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod(),
              DevReviewedDraftPhaseServiceGrpc.getPublishCommittedDraftMethod());
      case ACCOUNT_DRAFT_ORDER ->
          List.of(
              AccountOriginalDraftOrderServiceGrpc.getClaimOriginalDraftMethod(),
              AccountDraftCommitOrderReadServiceGrpc.getReadHeldOriginalCommitOrderMethod());
      case ACCOUNT_PUBLICATION ->
          List.of(
              AccountGameLogicIntakeAuthorizationServiceGrpc.getAuthorizeIntakeMethod(),
              AccountGameLogicIntakeAuthorizationServiceGrpc.getRecoverIntakeMethod(),
              AccountGameLogicIntakeAuthorizationServiceGrpc.getAbortIntakeMethod(),
              AccountGameLogicIntakeSourceReadServiceGrpc.getReadSourceScopeMethod(),
              AccountGameLogicIntakeSourceReadServiceGrpc.getReadFinalizedIntakeMethod(),
              AccountGameLogicIntakeAuthorizationReadServiceGrpc
                  .getReadHeldGameLogicIntakeAuthorizationMethod(),
              AccountGameLogicIntakeSettlementServiceGrpc.getSettleGameLogicIntakeMethod(),
              AccountSelectedPublicationOrderServiceGrpc.getAuthorizeSelectedPublicationMethod(),
              AccountPublicationAuthorizationReadServiceGrpc
                  .getReadHeldPublicationAuthorizationMethod(),
              AccountSelectedPublicationSettlementServiceGrpc.getSettleSelectedPublicationMethod(),
              AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc
                  .getAuthorizeSelectedOwnerIntakeMethod(),
              AccountSelectedOwnerIntakeSourceReadServiceGrpc.getReadSourceScopeMethod(),
              AccountSelectedOwnerIntakeAuthorizationReadServiceGrpc
                  .getReadHeldSelectedOwnerIntakeAuthorizationMethod(),
              AccountSelectedOwnerIntakeWorldClosureAuthorizationReadServiceGrpc
                  .getReadHeldSelectedOwnerWorldClosureAuthorizationMethod(),
              AccountSelectedOwnerIntakeSettlementServiceGrpc.getSettleSelectedOwnerIntakeMethod());
      case GDS_PUBLICATION ->
          List.of(
              GameDesignSelectedDraftPublicationReadServiceGrpc
                  .getReadSelectedDraftPublicationMethod(),
              GameDesignPublicationTerminalReadServiceGrpc
                  .getReadGameDesignPublicationTerminalMethod(),
              GameDesignGameplayRuleSourceReadServiceGrpc.getReadSelectedGameplayRuleSourceMethod(),
              GameDesignSelectedOwnerIntakeSourceServiceGrpc.getReadSelectedSourceMethod());
      case GAME_LOGIC_PUBLICATION ->
          List.of(
              GameLogicGameplayRuleIntakeServiceGrpc.getRetainGameplayRuleIntakeMethod(),
              GameLogicGameplayRuleIntakeTerminalReadServiceGrpc
                  .getReadGameplayRuleIntakeTerminalMethod(),
              GameLogicServiceGrpc.getGetDraftDesignDigestMethod());
      case ENTITY_PUBLICATION ->
          List.of(
              EntitySelectedSourceIntakeCommandServiceGrpc.getRetainSelectedEntitySourceMethod(),
              EntitySelectedSourceIntakeTerminalReadServiceGrpc
                  .getReadSelectedSourceIntakeTerminalMethod(),
              EntityManagementServiceGrpc.getGetDraftDesignDigestMethod());
      case AUTOMATION_PUBLICATION ->
          List.of(
              AutomationSelectedSourceIntakeCommandServiceGrpc.getRetainSelectedSourceMethod(),
              AutomationSelectedSourceIntakeTerminalReadServiceGrpc
                  .getReadSelectedSourceIntakeTerminalMethod(),
              AutomationScriptingServiceGrpc.getGetDraftDesignDigestMethod());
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
