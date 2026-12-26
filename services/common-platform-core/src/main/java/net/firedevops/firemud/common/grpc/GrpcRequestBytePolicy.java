package net.firedevops.firemud.common.grpc;

import io.grpc.MethodDescriptor;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.firedevops.firemud.account.v1.AccountDraftCommitOrderReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountOriginalDraftOrderServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionAcquisitionServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionActivationProtectionSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountStartSessionAdmissionProtectionServiceGrpc;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionAcquisitionGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionActivationProtectionSettlementGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionAcquisitionGrpcCodec;
import net.firedevops.firemud.common.authoring.AccountOriginalDraftOrderGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DraftTerminalReadGrpcLimits;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityGrpcCodec;
import net.firedevops.firemud.common.authoring.WorldOriginalDraftGraphApplyGrpcCodec;
import net.firedevops.firemud.common.publication.SelectedOwnerWorldInventoryReadEvidence;
import net.firedevops.firemud.common.publication.WorldPublicationTerminalCompletionGrpcCodec;
import net.firedevops.firemud.common.world.CanonicalGameplayRosterRetirementEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.CanonicalPreseededActorAssignmentServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryLookEntityServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.RunOwnedFixtureLookEntityServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.OrdinaryLookServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalGameplayRosterOwnerReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatchReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.OrdinaryLookWorldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldAuthoredSourceIntakeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldAuthoredVersionIdentityServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldDraftTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldOriginalDraftGraphApplyServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalCompletionServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublicationTerminalReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldPublishedStartLocationReadServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedDraftPublicationFreezeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldSelectedOwnerInventoryReadServiceGrpc;

/** Closed, server-owned generated-descriptor exceptions to ordinary raw request admission. */
public final class GrpcRequestBytePolicy {
  public static final int ORDINARY_MAXIMUM_BYTES = 4 * 1024 * 1024;
  private static final int FIXED_DEMO_CATALOG_MAXIMUM_BYTES = 1024;
  // The fixture target and actor display name have bounded UTF-8 fields plus proto framing.
  private static final int FIXED_DEMO_ASSIGNMENT_MAXIMUM_BYTES = 2 * 1024;
  // The canonical World evidence is accompanied by the bounded room reference and proto framing.
  private static final int FIXED_DEMO_LOOK_MAXIMUM_BYTES =
      WorldRunOwnedFixtureLifecycleEvidence.MAX_CANONICAL_BYTES + 128;
  private final Map<MethodDescriptor<?, ?>, Integer> exceptions;
  private final int ordinaryMaximumBytes;

  record MethodBound(MethodDescriptor<?, ?> method, int maximumBytes) {
    MethodBound {
      Objects.requireNonNull(method);
      if (maximumBytes <= 0 || maximumBytes == Integer.MAX_VALUE) {
        throw new IllegalArgumentException("A finite positive method byte bound is required");
      }
    }
  }

  GrpcRequestBytePolicy(List<MethodBound> bounds) {
    this(ORDINARY_MAXIMUM_BYTES, bounds);
  }

  private GrpcRequestBytePolicy(int ordinaryMaximumBytes, List<MethodBound> bounds) {
    this.ordinaryMaximumBytes = ordinaryMaximumBytes;
    exceptions = new IdentityHashMap<>();
    Set<String> names = new HashSet<>();
    for (MethodBound bound : bounds) {
      if (!names.add(bound.method().getFullMethodName())) {
        throw new IllegalArgumentException("Duplicate gRPC request bound");
      }
      exceptions.put(bound.method(), bound.maximumBytes());
    }
  }

  public static GrpcRequestBytePolicy ordinary() {
    return new GrpcRequestBytePolicy(List.of());
  }

  /** Dedicated Account tenant creation original authorization read, no mutation. */
  public static GrpcRequestBytePolicy ordinaryDevAccountTenantCurrentAuthorization() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.account.v1.TenantCreationCurrentAuthorizationReadServiceGrpc
                    .getResolveCurrentTenantCreationAuthorizationMethod(),
                net.firedevops.firemud.common.tenant.CurrentTenantCreationAuthorizationGrpcCodec
                    .MAX_WIRE_BYTES)));
  }

  public static GrpcRequestBytePolicy createdRosterRetirement() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                CanonicalGameplayRosterOwnerReadServiceGrpc
                    .getAcknowledgeCanonicalGameplayRosterRetirementMethod(),
                CanonicalGameplayRosterRetirementEvidence.MAX_PLAYER_CREATED_REQUEST_BYTES),
            new MethodBound(
                CanonicalGameplayRosterOwnerReadServiceGrpc
                    .getConfirmCanonicalGameplayRosterRetirementAcknowledgementMethod(),
                CanonicalGameplayRosterRetirementEvidence.MAX_PLAYER_CREATED_CONFIRMATION_BYTES)));
  }

  public static GrpcRequestBytePolicy accountStartSessionAdmissionProtectionAcquisition() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                AccountStartSessionAdmissionProtectionServiceGrpc
                    .getAcquireStartSessionAdmissionProtectionMethod(),
                AccountStartSessionAdmissionProtectionAcquisitionGrpcCodec
                    .MAX_REQUEST_WIRE_BYTES)));
  }

  // Source identity and published-start selectors contain only bounded UUIDs, slugs,
  // digests and request framing. The legacy publication digest request has bounded 256-byte
  // text fields. Freeze/inventory include at most a 1MiB Account binding and acknowledgement.
  private static final int AUTHORING_SELECTOR_BYTES = 16 * 1024;

  /** Every World authoring method is enumerated; no unrelated ordinary descriptor is registered. */
  public static GrpcRequestBytePolicy ordinaryDevWorldAuthoring() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc
                    .getVerifyMountedAuthoringTargetMethod(),
                net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec
                    .MAX_MOUNT_WIRE_BYTES),
            new MethodBound(
                WorldAuthoredSourceIntakeServiceGrpc.getIntakeAuthoredWorldSourceMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                WorldAuthoredSourceIntakeServiceGrpc.getReadAuthoredWorldSourceIntakeMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                WorldAuthoredSourceIntakeServiceGrpc.getReadAuthoredWorldSourceIntakeByIdMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                WorldAuthoredVersionIdentityServiceGrpc.getAssociateAuthoredWorldVersionMethod(),
                WorldAuthoredVersionIdentityGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                WorldOriginalDraftGraphApplyServiceGrpc.getStageWorldPartMethod(),
                DevReviewedDraftGrpcCodec.MAX_PART_WIRE_BYTES),
            new MethodBound(
                WorldOriginalDraftGraphApplyServiceGrpc.getApplyOriginalDraftGraphMethod(),
                WorldOriginalDraftGraphApplyGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                WorldDraftTerminalReadServiceGrpc.getReadWorldDraftTerminalOutcomeMethod(),
                DraftTerminalReadGrpcLimits.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                WorldSelectedDraftPublicationFreezeServiceGrpc
                    .getBeginVersionPublicationFreezeMethod(),
                ORDINARY_MAXIMUM_BYTES),
            new MethodBound(
                WorldSelectedDraftPublicationFreezeServiceGrpc
                    .getReadSelectedPublicationArtifactInventoryMethod(),
                ORDINARY_MAXIMUM_BYTES),
            new MethodBound(
                WorldSelectedOwnerInventoryReadServiceGrpc
                    .getReadSelectedOwnerWorldInventoryMethod(),
                SelectedOwnerWorldInventoryReadEvidence.MAX_WIRE_BYTES),
            new MethodBound(
                WorldPublishedStartLocationReadServiceGrpc
                    .getReadWorldPublishedStartLocationMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                WorldPublicationTerminalCompletionServiceGrpc.getCompleteVersionPublicationMethod(),
                WorldPublicationTerminalCompletionGrpcCodec.MAX_MESSAGE_BYTES),
            new MethodBound(
                WorldPublicationTerminalReadServiceGrpc.getReadPublicationTerminalMethod(),
                WorldPublicationTerminalCompletionGrpcCodec.MAX_MESSAGE_BYTES),
            new MethodBound(
                WorldManagementServiceGrpc.getGetDraftDesignDigestMethod(),
                AUTHORING_SELECTOR_BYTES)));
  }

  /** Exact Account-authorized tenant creation and explicit original close. */
  public static GrpcRequestBytePolicy ordinaryDevGdsTenantCreation() {
    return new GrpcRequestBytePolicy(
        4096,
        List.of(
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.TenantCreationServiceGrpc
                    .getCreateAuthorizedTenantMethod(),
                4096),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.TenantCreationServiceGrpc
                    .getCloseOriginalTenantCreationMethod(),
                4096)));
  }

  /** Explicit private Account-only initial Draft source delivery. */
  public static GrpcRequestBytePolicy ordinaryDevGdsDraftSourceDelivery() {
    int maximum =
        net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec
            .MAX_REQUEST_WIRE_BYTES;
    return new GrpcRequestBytePolicy(
        maximum,
        List.of(
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryServiceGrpc
                    .getDeliverInitialDraftSourceMethod(),
                maximum)));
  }

  /** Private Account-only reviewed Draft proposal and its credential-bound commit and publish. */
  public static GrpcRequestBytePolicy ordinaryDevGdsReviewedDraft() {
    return new GrpcRequestBytePolicy(
        DevReviewedDraftGrpcCodec.MAX_PUBLISH_REQUEST_WIRE_BYTES,
        List.of(
            new MethodBound(
                DevReviewedDraftProposalServiceGrpc.getStageWorldPartMethod(),
                DevReviewedDraftGrpcCodec.MAX_PART_WIRE_BYTES),
            new MethodBound(
                DevReviewedDraftProposalServiceGrpc.getPrepareReviewedDraftMethod(),
                DevReviewedDraftGrpcCodec.MAX_PROPOSAL_REQUEST_WIRE_BYTES),
            new MethodBound(
                DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod(),
                DevReviewedDraftGrpcCodec.MAX_COMMIT_REQUEST_WIRE_BYTES),
            new MethodBound(
                DevReviewedDraftPhaseServiceGrpc.getPublishCommittedDraftMethod(),
                DevReviewedDraftGrpcCodec.MAX_PUBLISH_REQUEST_WIRE_BYTES)));
  }

  /** Original Draft order callbacks: Game Design claims it and World reads the held order. */
  public static GrpcRequestBytePolicy ordinaryDevAccountDraftOrder() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                AccountOriginalDraftOrderServiceGrpc.getClaimOriginalDraftMethod(),
                AccountOriginalDraftOrderGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountDraftCommitOrderReadServiceGrpc.getReadHeldOriginalCommitOrderMethod(),
                DraftTerminalReadGrpcLimits.MAX_REQUEST_WIRE_BYTES)));
  }

  /** Exact private Game Design source and immutable original owner readbacks. */
  public static GrpcRequestBytePolicy ordinaryDevGdsSourceReads() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc
                    .getResolveAuthoredWorldSourceMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.AuthoredWorldVersionStateServiceGrpc
                    .getGetAuthoredWorldVersionStateMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.OriginalTenantCreationOutcomeReadServiceGrpc
                    .getResolveOriginalTenantCreationOutcomeMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.GameDesignDraftTerminalReadServiceGrpc
                    .getReadGameDesignDraftTerminalOutcomeMethod(),
                DraftTerminalReadGrpcLimits.MAX_REQUEST_WIRE_BYTES)));
  }

  /** World's two first-walk registration reads for Game Session; no write and no other owner. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkWorldReads() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstanceReadServiceGrpc
                    .getReadCurrentFirstWalkInstanceMethod(),
                net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec
                    .MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkIssuerCohortReadServiceGrpc
                    .getReadCurrentFirstWalkIssuerCohortMethod(),
                net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec
                    .MAX_REQUEST_WIRE_BYTES)));
  }

  // One complete original StartSession tuple plus bounded selectors and protobuf framing.
  private static final int LAUNCH_TUPLE_REQUEST_BYTES =
      net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple
              .MAX_CANONICAL_TUPLE_BYTES
          + AUTHORING_SELECTOR_BYTES;

  // World accepts at most two 64KiB canonical values plus a read UUID in one hold request.
  private static final int INITIAL_ADMISSION_HOLD_REQUEST_BYTES =
      2 * 64 * 1024 + AUTHORING_SELECTOR_BYTES;

  /** World's player placement and movement owners for Game Session in the first walk. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkWorldPlayer() {
    var bounds = new ArrayList<MethodBound>();
    for (var service :
        List.of(
            CanonicalInitialPlayerLocationServiceGrpc.getServiceDescriptor(),
            CanonicalPlayerMovementServiceGrpc.getServiceDescriptor())) {
      for (var method : service.getMethods()) {
        bounds.add(new MethodBound(method, ORDINARY_MAXIMUM_BYTES));
      }
    }
    return new GrpcRequestBytePolicy(bounds);
  }

  /** World's current room of one admitted first-walk player, asked for by Game Logic. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkWorldLook() {
    return ordinaryFirstWalkLook(OrdinaryLookWorldServiceGrpc.getReadOrdinaryLookRoomMethod());
  }

  /** Entity's part of one first-walk LOOK, asked for by Game Logic. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkEntityLook() {
    return ordinaryFirstWalkLook(OrdinaryLookEntityServiceGrpc.getReadOrdinaryLookGroundMethod());
  }

  /** Game Logic's first-walk LOOK, asked for by Game Session. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkGameLogicLook() {
    return ordinaryFirstWalkLook(OrdinaryLookServiceGrpc.getResolveOrdinaryLookMethod());
  }

  private static GrpcRequestBytePolicy ordinaryFirstWalkLook(MethodDescriptor<?, ?> method) {
    return new GrpcRequestBytePolicy(List.of(new MethodBound(method, 32 * 1024)));
  }

  /** Game Session's read of the original movement dispatch, asked for by World before a move. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkGameSessionMovementDispatch() {
    return new GrpcRequestBytePolicy(
        CanonicalMovementDispatchReadServiceGrpc.getServiceDescriptor().getMethods().stream()
            .map(method -> new MethodBound(method, ORDINARY_MAXIMUM_BYTES))
            .toList());
  }

  /** World's preparation, protected activation and first-admission hold for one ordinary launch. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkWorldLaunch() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldCanonicalInstancePreparationServiceGrpc
                    .getPrepareCanonicalWorldInstanceMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldStartSessionExecutionTerminalReadServiceGrpc
                    .getReadWorldStartSessionExecutionTerminalMethod(),
                net.firedevops.firemud.common.world.WorldStartSessionExecutionTerminal
                        .MAX_CANONICAL_BYTES
                    + LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldStartSessionExecutionTerminalReadServiceGrpc
                    .getResolveExpiredWorldStartSessionExecutionMethod(),
                net.firedevops.firemud.common.world.WorldStartSessionExecutionTerminal
                        .MAX_CANONICAL_BYTES
                    + LAUNCH_TUPLE_REQUEST_BYTES
                    + net.firedevops.firemud.common.gamesession
                        .OriginalStartSessionCurrentAttemptEvidenceGrpcCodec.MAX_RESPONSE_BYTES
                    + 32),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldOriginalStartSessionProtectedActivationServiceGrpc
                    .getActivateOriginalStartSessionProtectedMethod(),
                net.firedevops.firemud.common.world
                    .WorldOriginalStartSessionProtectedActivationGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldOriginalStartSessionActivationTerminalReadServiceGrpc
                    .getReadOriginalStartSessionActivationTerminalEvidenceMethod(),
                net.firedevops.firemud.common.world
                    .WorldOriginalStartSessionActivationTerminalReadGrpcCodec
                    .MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldOriginalStartSessionActivationTerminalReadServiceGrpc
                    .getResolveExpiredOriginalStartSessionActivationMethod(),
                net.firedevops.firemud.common.world
                    .WorldOriginalStartSessionActivationTerminalReadGrpcCodec
                    .MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldCanonicalInstanceLifecycleReadServiceGrpc
                    .getReadWorldCanonicalInstanceLifecycleMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldCanonicalInitialAdmissionHoldServiceGrpc
                    .getAcquireCanonicalInitialAdmissionHoldMethod(),
                INITIAL_ADMISSION_HOLD_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldCanonicalInitialAdmissionHoldServiceGrpc
                    .getReadCanonicalInitialAdmissionHoldIdentityMethod(),
                INITIAL_ADMISSION_HOLD_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldCanonicalInitialAdmissionHoldServiceGrpc
                    .getReadCanonicalInitialAdmissionHoldStateMethod(),
                INITIAL_ADMISSION_HOLD_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.worldmanagement.v1
                    .WorldCanonicalInitialAdmissionHoldServiceGrpc
                    .getSettleCanonicalInitialAdmissionHoldMethod(),
                INITIAL_ADMISSION_HOLD_REQUEST_BYTES)));
  }

  // One operation id, one request digest and protobuf framing.
  private static final int FIRST_WALK_LAUNCH_SELECTOR_BYTES = 256;

  /** Game Design's immutable reads for one ordinary launch; no publication or draft write. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkGameDesignLaunchReads() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc
                    .getResolveAuthoredWorldSourceMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.TenantIdentityServiceGrpc
                    .getResolveFreshTenantCreationMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.PublishedRealmEntryPolicyServiceGrpc
                    .getResolvePublishedRealmEntryPolicyMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.PublishedRealmEntryPolicyServiceGrpc
                    .getListPublishedRealmEntryPoliciesMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.PublishedRealmEntryPolicyServiceGrpc
                    .getReadPublishedHelpTopicsMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1
                    .GameDesignStartSessionTemplateAssociationReadServiceGrpc
                    .getReadStartSessionTemplateAssociationMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1
                    .GameDesignStartSessionLaunchDescriptorServiceGrpc
                    .getResolveStartSessionLaunchDescriptorMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc
                    .getResolveLaunchDescriptorMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc
                    .getGetLaunchDescriptorMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc
                    .getGetCompleteLaunchBindingMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES)));
  }

  /** Game Session's original launch and admission evidence for World, Account and Game Design. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkGameSessionLaunchReads() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.gamesession.v1
                    .HistoricalOriginalStartSessionOwnerEvidenceReadServiceGrpc
                    .getReadHistoricalOriginalStartSessionOwnerEvidenceMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1
                    .OriginalStartSessionCurrentAttemptReadServiceGrpc
                    .getReadOriginalStartSessionCurrentAttemptMethod(),
                net.firedevops.firemud.common.gamesession.OriginalStartSessionCurrentAttemptEvidence
                    .MAX_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc
                    .getGetCanonicalGameInstanceLaunchAssociationMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc
                    .getVerifyPendingWorldLaunchReadMethod(),
                LAUNCH_TUPLE_REQUEST_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1
                    .CanonicalInitialAdmissionOwnerProofReadServiceGrpc
                    .getGetCanonicalInitialAdmissionOwnerProofMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1
                    .AccountInitialAdmissionSettlementReadServiceGrpc
                    .getGetAccountInitialAdmissionSettlementMethod(),
                net.firedevops.firemud.common.account.startsession
                    .AccountInitialAdmissionSettlementReadGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1.FirstWalkLaunchReceiptReadServiceGrpc
                    .getReadFirstWalkLaunchReceiptMethod(),
                FIRST_WALK_LAUNCH_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1.FirstWalkLaunchReceiptReadServiceGrpc
                    .getResolveExpiredFirstWalkLaunchMethod(),
                net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRefusal
                        .MAX_CANONICAL_BYTES
                    + 16)));
  }

  /** Account's three protections of one original launch, each acquired and settled exactly. */
  public static GrpcRequestBytePolicy ordinaryFirstWalkAccountLaunchProtections() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.account.v1
                    .AccountStartSessionWorldParticipationAcquisitionServiceGrpc
                    .getAcquireStartSessionWorldParticipationMethod(),
                ORDINARY_MAXIMUM_BYTES),
            new MethodBound(
                net.firedevops.firemud.account.v1
                    .AccountStartSessionWorldParticipationSettlementServiceGrpc
                    .getSettleOriginalStartSessionWorldParticipationMethod(),
                net.firedevops.firemud.common.account.startsession
                    .AccountStartSessionWorldParticipationSettlementGrpcCodec
                    .MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                net.firedevops.firemud.account.v1
                    .AccountStartSessionWorldParticipationHistoricalReadServiceGrpc
                    .getReadHistoricalStartSessionWorldParticipationMethod(),
                net.firedevops.firemud.common.account.startsession
                    .AccountStartSessionWorldParticipationHistoricalReadGrpcCodec
                    .MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                AccountStartSessionActivationProtectionAcquisitionServiceGrpc
                    .getAcquireOriginalStartSessionActivationProtectionMethod(),
                AccountStartSessionActivationProtectionAcquisitionGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                AccountStartSessionActivationProtectionSettlementServiceGrpc
                    .getSettleOriginalStartSessionActivationProtectionMethod(),
                AccountStartSessionActivationProtectionSettlementGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                AccountStartSessionAdmissionProtectionServiceGrpc
                    .getAcquireStartSessionAdmissionProtectionMethod(),
                AccountStartSessionAdmissionProtectionAcquisitionGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                net.firedevops.firemud.account.v1
                    .AccountStartSessionAdmissionProtectionSettlementServiceGrpc
                    .getSettleOriginalStartSessionAdmissionProtectionMethod(),
                net.firedevops.firemud.common.account.startsession
                    .AccountStartSessionAdmissionProtectionSettlementGrpcCodec
                    .MAX_REQUEST_WIRE_BYTES)));
  }

  /** Account custody keeps its server bound; the operation read has a smaller request cap. */
  public static GrpcRequestBytePolicy devOperatorCustody() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                net.firedevops.firemud.account.v1.DevOperatorCustodyServiceGrpc
                    .getReadPreseededOperationMethod(),
                net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec
                    .MAX_REQUEST_BYTES)));
  }

  /** Entity's ordinary assignment write plus its Account, World and Game Session reads. */
  public static GrpcRequestBytePolicy ordinaryDevEntityPreseededAssignment() {
    int limit =
        net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES;
    return new GrpcRequestBytePolicy(
        limit,
        List.of(
            new MethodBound(
                net.firedevops.firemud.entitymanagement.v1
                    .OrdinaryDevPreseededActorAssignmentServiceGrpc.getAssignPreseededActorMethod(),
                limit),
            new MethodBound(
                net.firedevops.firemud.entitymanagement.v1
                    .OrdinaryDevPreseededActorAssignmentServiceGrpc
                    .getReadAssignmentReceiptMethod(),
                limit),
            new MethodBound(
                net.firedevops.firemud.entitymanagement.v1
                    .OrdinaryDevPreseededActorAssignmentServiceGrpc
                    .getResolveExpiredAssignmentMethod(),
                limit),
            new MethodBound(
                net.firedevops.firemud.entitymanagement.v1
                    .OrdinaryDevPreseededActorAssignmentServiceGrpc
                    .getReadAssignmentOutcomeMethod(),
                limit),
            new MethodBound(
                CanonicalPreseededActorAssignmentServiceGrpc
                    .getReadPreseededActorRuntimeReferenceMethod(),
                limit),
            new MethodBound(
                CanonicalPreseededActorAssignmentServiceGrpc
                    .getReadPreseededActorAssignmentReceiptMethod(),
                limit),
            new MethodBound(
                net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterServiceGrpc
                    .getListPreseededRosterMethod(),
                limit),
            new MethodBound(
                net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterServiceGrpc
                    .getReadSelectedPreseededAssignmentMethod(),
                limit)));
  }

  /** Game Session's reverse owner reads for Entity; no retirement and no mutation. */
  public static GrpcRequestBytePolicy ordinaryDevGameSessionPreseededRosterReads() {
    return new GrpcRequestBytePolicy(
        net.firedevops.firemud.common.world.CanonicalGameplayRosterReferenceEvidence
            .MAX_REQUEST_BYTES,
        List.of(
            new MethodBound(
                CanonicalGameplayRosterOwnerReadServiceGrpc
                    .getGetCanonicalGameplayRosterOwnerReadMethod(),
                net.firedevops.firemud.common.world.CanonicalGameplayRosterOwnerReadGrpcCodec
                    .MAX_REQUEST_BYTES),
            new MethodBound(
                CanonicalGameplayRosterOwnerReadServiceGrpc
                    .getGetPreseededActorAssignmentOwnerReadMethod(),
                net.firedevops.firemud.common.world.PreseededActorAssignmentOwnerReadGrpcCodec
                    .MAX_REQUEST_BYTES),
            new MethodBound(
                CanonicalGameplayRosterOwnerReadServiceGrpc
                    .getGetCanonicalGameplayRosterReferenceMethod(),
                net.firedevops.firemud.common.world.CanonicalGameplayRosterReferenceEvidence
                    .MAX_REQUEST_BYTES)));
  }

  /** Game Session's published-realm discovery and owner read for Account's assignment. */
  public static GrpcRequestBytePolicy ordinaryDevGameSessionAssignmentSource() {
    return new GrpcRequestBytePolicy(
        AUTHORING_SELECTOR_BYTES,
        List.of(
            new MethodBound(
                net.firedevops.firemud.gamesession.v1
                    .CanonicalGameplayAdmissionDecisionReadServiceGrpc
                    .getListVisiblePublicProductionAdmissionTargetsMethod(),
                AUTHORING_SELECTOR_BYTES),
            new MethodBound(
                net.firedevops.firemud.gamesession.v1
                    .CanonicalGameplayAdmissionDecisionReadServiceGrpc
                    .getGetPublishedRealmAdmissionOwnerReadMethod(),
                AUTHORING_SELECTOR_BYTES)));
  }

  public void requireExactlyRegistered(List<ServerServiceDefinition> services) {
    Set<MethodDescriptor<?, ?>> found =
        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    int count = 0;
    for (ServerServiceDefinition service : services) {
      for (ServerMethodDefinition<?, ?> method : service.getMethods()) {
        count++;
        found.add(method.getMethodDescriptor());
      }
    }
    if (count != exceptions.size() || !found.equals(exceptions.keySet())) {
      throw new IllegalArgumentException(
          "Exact closed private authoring method descriptors required");
    }
  }

  /** Closed, purpose-specific preparse bounds for the paired original activation receivers. */
  public static GrpcRequestBytePolicy accountStartSessionActivationProtection() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                AccountStartSessionActivationProtectionAcquisitionServiceGrpc
                    .getAcquireOriginalStartSessionActivationProtectionMethod(),
                AccountStartSessionActivationProtectionAcquisitionGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                AccountStartSessionActivationProtectionSettlementServiceGrpc
                    .getSettleOriginalStartSessionActivationProtectionMethod(),
                AccountStartSessionActivationProtectionSettlementGrpcCodec
                    .MAX_REQUEST_WIRE_BYTES)));
  }

  /** Retains the catalog ceiling for the installed fixture assignment and LOOK RPCs. */
  public static void configureFixedDemoObserver(
      NettyServerBuilder builder, List<ServerServiceDefinition> services) {
    var look = RunOwnedFixtureLookEntityServiceGrpc.getReadRunOwnedFixtureGroundMethod();
    var lookActor = RunOwnedFixtureLookEntityServiceGrpc.getReadRunOwnedFixtureActorReceiptMethod();
    var assign = CanonicalPreseededActorAssignmentServiceGrpc.getAssignPreseededActorMethod();
    var bounds = new ArrayList<MethodBound>();
    for (ServerServiceDefinition service : services) {
      for (ServerMethodDefinition<?, ?> method : service.getMethods()) {
        if (method.getMethodDescriptor() == look) {
          bounds.add(new MethodBound(look, FIXED_DEMO_LOOK_MAXIMUM_BYTES));
        } else if (method.getMethodDescriptor() == lookActor) {
          bounds.add(new MethodBound(lookActor, FIXED_DEMO_ASSIGNMENT_MAXIMUM_BYTES));
        } else if (method.getMethodDescriptor() == assign) {
          bounds.add(new MethodBound(assign, FIXED_DEMO_ASSIGNMENT_MAXIMUM_BYTES));
        }
      }
    }
    if (bounds.isEmpty()) {
      builder.maxInboundMessageSize(FIXED_DEMO_CATALOG_MAXIMUM_BYTES);
      services.forEach(builder::addService);
      return;
    }
    var policy = new GrpcRequestBytePolicy(FIXED_DEMO_CATALOG_MAXIMUM_BYTES, bounds);
    int transportMaximum = policy.transportMaximumBytes();
    builder.maxInboundMessageSize(transportMaximum);
    services.forEach(service -> builder.addService(policy.guard(service, transportMaximum)));
  }

  public int transportMaximumBytes() {
    return Math.max(
        ordinaryMaximumBytes,
        exceptions.values().stream()
            .mapToInt(Integer::intValue)
            .max()
            .orElse(ordinaryMaximumBytes));
  }

  void requireRegistered(List<ServerServiceDefinition> services) {
    Set<MethodDescriptor<?, ?>> found =
        java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    for (ServerServiceDefinition service : services) {
      service.getMethods().forEach(method -> found.add(method.getMethodDescriptor()));
    }
    if (!found.containsAll(exceptions.keySet())) {
      throw new IllegalStateException(
          "Configured gRPC request bound has no exact registered descriptor");
    }
  }

  ServerServiceDefinition guard(ServerServiceDefinition service, int transportMaximum) {
    ServerServiceDefinition raw = BoundedGrpcRequestMarshaller.rawMessages(service);
    ServerServiceDefinition.Builder result =
        ServerServiceDefinition.builder(raw.getServiceDescriptor());
    for (ServerMethodDefinition<?, ?> method : service.getMethods()) {
      MethodDescriptor<?, ?> original = method.getMethodDescriptor();
      int maximum =
          Math.min(transportMaximum, exceptions.getOrDefault(original, ordinaryMaximumBytes));
      ServerMethodDefinition<InputStream, InputStream> rawMethod =
          streamMethod(raw.getMethod(original.getFullMethodName()));
      result.addMethod(
          rawMethod.withServerCallHandler(
              BoundedGrpcRequestMarshaller.guard(rawMethod.getServerCallHandler(), maximum)));
    }
    return result.build();
  }

  @SuppressWarnings("unchecked")
  private static ServerMethodDefinition<InputStream, InputStream> streamMethod(
      ServerMethodDefinition<?, ?> method) {
    // rawMessages uses the public adapter with InputStream request and response marshallers.
    return (ServerMethodDefinition<InputStream, InputStream>) method;
  }
}
