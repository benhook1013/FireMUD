package net.firedevops.firemud.common.grpc;

import java.util.List;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeAuthorizationServiceGrpc;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountGameLogicIntakeSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountPublicationAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeSourceReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedOwnerIntakeWorldClosureAuthorizationReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedPublicationOrderServiceGrpc;
import net.firedevops.firemud.account.v1.AccountSelectedPublicationSettlementServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationScriptingServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationSelectedSourceIntakeCommandServiceGrpc;
import net.firedevops.firemud.automationscripting.v1.AutomationSelectedSourceIntakeTerminalReadServiceGrpc;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeAuthorizationProducerProtoCodec;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeAuthorizationReadGrpcCodec;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeSettlementGrpcCodec;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeSourceReadProtoCodec;
import net.firedevops.firemud.common.account.sourceintake.SelectedOwnerIntakeWorldClosureAuthorizationReadGrpcCodec;
import net.firedevops.firemud.common.automation.sourceintake.AutomationSelectedSourceIntakeCommandGrpcCodec;
import net.firedevops.firemud.common.entity.sourceintake.EntitySelectedSourceIntakeCommandGrpcCodec;
import net.firedevops.firemud.common.entity.sourceintake.EntitySelectedSourceIntakeTerminalReadGrpcCodec;
import net.firedevops.firemud.common.gamedesign.SelectedOwnerIntakeSourceProtoCodec;
import net.firedevops.firemud.common.gamelogic.AccountGameLogicIntakeSettlementEvidence;
import net.firedevops.firemud.common.gamelogic.GameLogicGameplayRuleIntakeTerminal;
import net.firedevops.firemud.common.gamelogic.GameLogicIntakeAuthorizationGrpcCodec;
import net.firedevops.firemud.common.gamelogic.GameLogicIntakeRetainProtoCodec;
import net.firedevops.firemud.common.gamelogic.GameLogicIntakeSourceReadProtoCodec;
import net.firedevops.firemud.common.gamelogic.GameLogicPublicationSourceReadGrpcCodec;
import net.firedevops.firemud.common.gamelogic.GameplayRuleSourceReadGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy.MethodBound;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationReadGrpcCodec;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationOrderGrpcCodec;
import net.firedevops.firemud.common.publication.AccountSelectedPublicationSettlementGrpcCodec;
import net.firedevops.firemud.common.publication.GameDesignPublicationOperationBinding;
import net.firedevops.firemud.entitymanagement.v1.EntityManagementServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.EntitySelectedSourceIntakeCommandServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.EntitySelectedSourceIntakeTerminalReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignGameplayRuleSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignPublicationTerminalReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignSelectedDraftPublicationReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignSelectedOwnerIntakeSourceServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.GameLogicGameplayRuleIntakeServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.GameLogicGameplayRuleIntakeTerminalReadServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.GameLogicServiceGrpc;

/**
 * Closed method lists for the private playable-dev listeners one publication calls. Each owner has
 * its own list, so opening one never exposes another owner's or an unrelated method.
 */
public final class OrdinaryDevPublicationRequestPolicies {
  // Digest selectors hold bounded identifiers only.
  private static final int SELECTOR_BYTES = 16 * 1024;

  private OrdinaryDevPublicationRequestPolicies() {}

  /** Account orders, source permissions, held reads and settlements for one publication. */
  public static GrpcRequestBytePolicy account() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                AccountGameLogicIntakeAuthorizationServiceGrpc.getAuthorizeIntakeMethod(),
                GameLogicIntakeAuthorizationGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountGameLogicIntakeAuthorizationServiceGrpc.getRecoverIntakeMethod(),
                GameLogicIntakeAuthorizationGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountGameLogicIntakeAuthorizationServiceGrpc.getAbortIntakeMethod(),
                GameLogicIntakeAuthorizationGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountGameLogicIntakeSourceReadServiceGrpc.getReadSourceScopeMethod(),
                GameLogicIntakeSourceReadProtoCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountGameLogicIntakeSourceReadServiceGrpc.getReadFinalizedIntakeMethod(),
                GameLogicIntakeSourceReadProtoCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountGameLogicIntakeAuthorizationReadServiceGrpc
                    .getReadHeldGameLogicIntakeAuthorizationMethod(),
                GameLogicIntakeAuthorizationGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountGameLogicIntakeSettlementServiceGrpc.getSettleGameLogicIntakeMethod(),
                AccountGameLogicIntakeSettlementEvidence.MAX_WIRE_BYTES),
            new MethodBound(
                AccountSelectedPublicationOrderServiceGrpc.getAuthorizeSelectedPublicationMethod(),
                AccountSelectedPublicationOrderGrpcCodec.MAX_SELECTION_BYTES + 1024),
            new MethodBound(
                AccountPublicationAuthorizationReadServiceGrpc
                    .getReadHeldPublicationAuthorizationMethod(),
                AccountPublicationAuthorizationReadGrpcCodec.MAX_MESSAGE_BYTES),
            new MethodBound(
                AccountSelectedPublicationSettlementServiceGrpc
                    .getSettleSelectedPublicationMethod(),
                AccountSelectedPublicationSettlementGrpcCodec.MAX_MESSAGE_BYTES),
            new MethodBound(
                AccountSelectedOwnerIntakeAuthorizationProducerServiceGrpc
                    .getAuthorizeSelectedOwnerIntakeMethod(),
                SelectedOwnerIntakeAuthorizationProducerProtoCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountSelectedOwnerIntakeSourceReadServiceGrpc.getReadSourceScopeMethod(),
                SelectedOwnerIntakeSourceReadProtoCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountSelectedOwnerIntakeAuthorizationReadServiceGrpc
                    .getReadHeldSelectedOwnerIntakeAuthorizationMethod(),
                SelectedOwnerIntakeAuthorizationReadGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountSelectedOwnerIntakeWorldClosureAuthorizationReadServiceGrpc
                    .getReadHeldSelectedOwnerWorldClosureAuthorizationMethod(),
                SelectedOwnerIntakeWorldClosureAuthorizationReadGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                AccountSelectedOwnerIntakeSettlementServiceGrpc
                    .getSettleSelectedOwnerIntakeMethod(),
                SelectedOwnerIntakeSettlementGrpcCodec.MAX_REQUEST_BYTES)));
  }

  /** Game Design's immutable selection, selected sources and publication terminal. */
  public static GrpcRequestBytePolicy gameDesign() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                GameDesignSelectedDraftPublicationReadServiceGrpc
                    .getReadSelectedDraftPublicationMethod(),
                GrpcRequestBytePolicy.ORDINARY_MAXIMUM_BYTES),
            new MethodBound(
                GameDesignPublicationTerminalReadServiceGrpc
                    .getReadGameDesignPublicationTerminalMethod(),
                GameDesignPublicationOperationBinding.MAX_OPERATION_BYTES + SELECTOR_BYTES),
            new MethodBound(
                GameDesignGameplayRuleSourceReadServiceGrpc
                    .getReadSelectedGameplayRuleSourceMethod(),
                GameplayRuleSourceReadGrpcCodec.MAX_WIRE_BYTES),
            new MethodBound(
                GameDesignSelectedOwnerIntakeSourceServiceGrpc.getReadSelectedSourceMethod(),
                SelectedOwnerIntakeSourceProtoCodec.MAX_WIRE_BYTES)));
  }

  /** Game Logic's rule intake, its terminal and the retained digest only. */
  public static GrpcRequestBytePolicy gameLogic() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                GameLogicGameplayRuleIntakeServiceGrpc.getRetainGameplayRuleIntakeMethod(),
                GameLogicIntakeRetainProtoCodec.MAX_WIRE_BYTES),
            new MethodBound(
                GameLogicGameplayRuleIntakeTerminalReadServiceGrpc
                    .getReadGameplayRuleIntakeTerminalMethod(),
                GameLogicGameplayRuleIntakeTerminal.MAX_WIRE_BYTES),
            new MethodBound(
                GameLogicServiceGrpc.getGetDraftDesignDigestMethod(),
                GameLogicPublicationSourceReadGrpcCodec.MAX_WIRE_BYTES)));
  }

  /** Entity's empty-content intake, its terminal and the retained digest only. */
  public static GrpcRequestBytePolicy entity() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                EntitySelectedSourceIntakeCommandServiceGrpc.getRetainSelectedEntitySourceMethod(),
                EntitySelectedSourceIntakeCommandGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                EntitySelectedSourceIntakeTerminalReadServiceGrpc
                    .getReadSelectedSourceIntakeTerminalMethod(),
                EntitySelectedSourceIntakeTerminalReadGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                EntityManagementServiceGrpc.getGetDraftDesignDigestMethod(), SELECTOR_BYTES)));
  }

  /** Automation's empty-content intake, its terminal and the retained digest only. */
  public static GrpcRequestBytePolicy automation() {
    return new GrpcRequestBytePolicy(
        List.of(
            new MethodBound(
                AutomationSelectedSourceIntakeCommandServiceGrpc.getRetainSelectedSourceMethod(),
                AutomationSelectedSourceIntakeCommandGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            // The terminal read carries the same original Account authorization as the command.
            new MethodBound(
                AutomationSelectedSourceIntakeTerminalReadServiceGrpc
                    .getReadSelectedSourceIntakeTerminalMethod(),
                AutomationSelectedSourceIntakeCommandGrpcCodec.MAX_REQUEST_WIRE_BYTES),
            new MethodBound(
                AutomationScriptingServiceGrpc.getGetDraftDesignDigestMethod(), SELECTOR_BYTES)));
  }
}
