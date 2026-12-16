package net.firedevops.firemud.gamesession.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.annotation.Timed;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.firedevops.firemud.common.grpc.GrpcAppErrors;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.gamedesign.v1.GetPublishedPluginVersionResponse;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import net.firedevops.firemud.gamesession.client.GameDesignClient;
import net.firedevops.firemud.gamesession.command.text.BuiltInTextCommandAliasResolver;
import net.firedevops.firemud.gamesession.entity.GameInstance;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.entity.RemoteCommandCoordinator;
import net.firedevops.firemud.gamesession.entity.RemoteFollowup;
import net.firedevops.firemud.gamesession.entity.RemoteFollowupResult;
import net.firedevops.firemud.gamesession.entity.RuntimeRegionStatus;
import net.firedevops.firemud.gamesession.repository.GameInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameplayCommandRepository;
import net.firedevops.firemud.gamesession.repository.RemoteCommandCoordinatorRepository;
import net.firedevops.firemud.gamesession.repository.RemoteFollowupRepository;
import net.firedevops.firemud.gamesession.repository.RemoteFollowupResultRepository;
import net.firedevops.firemud.gamesession.repository.RuntimeRegionStatusRepository;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerAuthorityService;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerSnapshot;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerSnapshots;
import net.firedevops.firemud.gamesession.service.TickService;
import net.firedevops.firemud.gamesession.v1.AutomationCommandSettlement;
import net.firedevops.firemud.gamesession.v1.AutomationCommandSettlementBinding;
import net.firedevops.firemud.gamesession.v1.EnqueueAutomationCommandIfAbsentRequest;
import net.firedevops.firemud.gamesession.v1.EnqueueAutomationCommandIfAbsentResponse;
import net.firedevops.firemud.gamesession.v1.GameplayCommandStatus;
import net.firedevops.firemud.gamesession.v1.GetGameplayCommandStatusRequest;
import net.firedevops.firemud.gamesession.v1.GetGameplayCommandStatusResponse;
import net.firedevops.firemud.gamesession.v1.PluginPublicationLink;
import net.firedevops.firemud.gamesession.v1.RemoteCommandCoordinatorEntry;
import net.firedevops.firemud.gamesession.v1.RemoteFollowupEntry;
import net.firedevops.firemud.gamesession.v1.RemoteFollowupResultEntry;
import net.firedevops.firemud.gamesession.v1.ScriptPatchPublicationLink;
import net.firedevops.firemud.gamesession.v1.ValidateBuiltInCommandAliasRequest;
import net.firedevops.firemud.gamesession.v1.ValidateBuiltInCommandAliasResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public final class GameSessionCommandControlPlaneService {
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
  private static final Set<String> TERMINAL_AUTOMATION_OUTCOMES =
      Set.of("APPLIED", "COMPLETED", "FAILED", "ABANDONED", "LOST_BEFORE_STAGING", "REJECTED");
  private static final Set<String> TERMINAL_GAMEPLAY_RESULTS =
      Set.of("APPLIED", "NOT_APPLIED", "PARTIAL", "TIMEOUT");

  private static final Logger logger =
      LoggerFactory.getLogger(GameSessionCommandControlPlaneService.class);
  private final GameInstanceRepository gameInstanceRepository;
  private final GameplayCommandRepository gameplayCommandRepository;
  private final RuntimeRegionStatusRepository runtimeRegionStatusRepository;
  private final RemoteFollowupRepository remoteFollowupRepository;
  private final RemoteCommandCoordinatorRepository remoteCommandCoordinatorRepository;
  private final RemoteFollowupResultRepository remoteFollowupResultRepository;
  private final GameplayAdmissionPointerAuthorityService gameplayAdmissionPointerAuthorityService;
  private final GameDesignClient gameDesignClient;
  private final TickService tickService;
  private final BuiltInTextCommandAliasResolver builtInTextCommandAliasResolver;
  private final MeterRegistry meterRegistry;
  private final TransactionOperations transactionOperations;

  @Autowired
  public GameSessionCommandControlPlaneService(
      GameInstanceRepository gameInstanceRepository,
      GameplayCommandRepository gameplayCommandRepository,
      RuntimeRegionStatusRepository runtimeRegionStatusRepository,
      RemoteFollowupRepository remoteFollowupRepository,
      RemoteCommandCoordinatorRepository remoteCommandCoordinatorRepository,
      RemoteFollowupResultRepository remoteFollowupResultRepository,
      GameplayAdmissionPointerAuthorityService gameplayAdmissionPointerAuthorityService,
      GameDesignClient gameDesignClient,
      BuiltInTextCommandAliasResolver builtInTextCommandAliasResolver,
      TickService tickService,
      MeterRegistry meterRegistry,
      PlatformTransactionManager transactionManager) {
    this(
        gameInstanceRepository,
        gameplayCommandRepository,
        runtimeRegionStatusRepository,
        remoteFollowupRepository,
        remoteCommandCoordinatorRepository,
        remoteFollowupResultRepository,
        gameplayAdmissionPointerAuthorityService,
        gameDesignClient,
        builtInTextCommandAliasResolver,
        tickService,
        meterRegistry,
        new TransactionTemplate(transactionManager));
  }

  GameSessionCommandControlPlaneService(
      GameInstanceRepository gameInstanceRepository,
      GameplayCommandRepository gameplayCommandRepository,
      RuntimeRegionStatusRepository runtimeRegionStatusRepository,
      RemoteFollowupRepository remoteFollowupRepository,
      RemoteCommandCoordinatorRepository remoteCommandCoordinatorRepository,
      RemoteFollowupResultRepository remoteFollowupResultRepository,
      GameplayAdmissionPointerAuthorityService gameplayAdmissionPointerAuthorityService,
      GameDesignClient gameDesignClient,
      BuiltInTextCommandAliasResolver builtInTextCommandAliasResolver,
      TickService tickService,
      MeterRegistry meterRegistry,
      TransactionOperations transactionOperations) {
    this.gameInstanceRepository = gameInstanceRepository;
    this.gameplayCommandRepository = gameplayCommandRepository;
    this.runtimeRegionStatusRepository = runtimeRegionStatusRepository;
    this.remoteFollowupRepository = remoteFollowupRepository;
    this.remoteCommandCoordinatorRepository = remoteCommandCoordinatorRepository;
    this.remoteFollowupResultRepository = remoteFollowupResultRepository;
    this.gameplayAdmissionPointerAuthorityService = gameplayAdmissionPointerAuthorityService;
    this.gameDesignClient = gameDesignClient;
    this.builtInTextCommandAliasResolver = builtInTextCommandAliasResolver;
    this.tickService = tickService;
    this.meterRegistry = meterRegistry;
    this.transactionOperations = transactionOperations;
  }

  private long parseTenantId(String tenantId) {
    return ControlPlaneRequestParser.parsePositiveLong(tenantId, "tenant_id");
  }

  private long parseGameInstanceId(String gameInstanceId) {
    return ControlPlaneRequestParser.parsePositiveLong(gameInstanceId, "game_instance_id");
  }

  private Long parseOptionalGameInstanceId(String gameInstanceId) {
    if (gameInstanceId == null || gameInstanceId.isBlank()) {
      return null;
    }
    return parseGameInstanceId(gameInstanceId);
  }

  private GameInstance getInstanceOrThrow(long gameInstanceId) {
    return gameInstanceRepository
        .findById(gameInstanceId)
        .orElseThrow(() -> new IllegalArgumentException("Game instance not found"));
  }

  @Timed(value = "gamesessionGrpc.controlPlane.getGameplayCommandStatus")
  public GetGameplayCommandStatusResponse getGameplayCommandStatus(
      GetGameplayCommandStatusRequest request) {
    if (request.hasAutomationSettlement()) {
      return readAutomationSettlement(request);
    }
    GameplayCommand command = findGameplayCommandStatus(request);
    return GetGameplayCommandStatusResponse.newBuilder().setCommand(toStatus(command)).build();
  }

  private GetGameplayCommandStatusResponse readAutomationSettlement(
      GetGameplayCommandStatusRequest request) {
    var binding = request.getAutomationSettlement();
    long tenantId = parseTenantId(request.getTenantId());
    long instanceId = parseGameInstanceId(request.getGameInstanceId());
    requireText(request.getCommandId(), "command_id is required");
    requireText(request.getRegionId(), "region_id is required");
    ControlPlaneRequestParser.requirePositive(request.getRegionEpoch(), "region_epoch");
    requireText(request.getAutomationDispatchId(), "automation_dispatch_id is required");
    requireText(binding.getAutomationWorkItemId(), "automation_work_item_id is required");
    requireText(binding.getScriptId(), "script_id is required");
    requireText(binding.getScriptPatchVersion(), "script_patch_version is required");
    ControlPlaneRequestParser.requirePositive(binding.getScriptPinEpoch(), "script_pin_epoch");
    ControlPlaneRequestParser.requirePositive(
        binding.getScriptPatchBaseVersionId(), "script_patch_base_version_id");
    requireText(
        binding.getScriptPinControlPlaneRequestId(),
        "script_pin_control_plane_request_id is required");

    GameplayCommand command =
        gameplayCommandRepository
            .findByTenantIdAndGameInstanceIdAndRegionIdAndRegionEpochAndAutomationDispatchId(
                tenantId,
                instanceId,
                request.getRegionId(),
                request.getRegionEpoch(),
                request.getAutomationDispatchId())
            .orElseThrow(() -> new IllegalArgumentException("Exact Automation command not found"));
    if (!request.getCommandId().equals(command.getCommandId())
        || !"AUTOMATION".equals(command.getSourceType())
        || !binding.getAutomationWorkItemId().equals(command.getAutomationWorkItemId())
        || !binding.getScriptId().equals(command.getScriptId())
        || !binding.getScriptPatchVersion().equals(command.getScriptPatchVersion())
        || !Objects.equals(binding.getScriptPinEpoch(), command.getScriptPinEpoch())
        || !Objects.equals(
            binding.getScriptPatchBaseVersionId(), command.getScriptPatchBaseVersionId())
        || !binding
            .getScriptPinControlPlaneRequestId()
            .equals(command.getScriptPinControlPlaneRequestId())) {
      throw new IllegalArgumentException("Exact Automation command not found");
    }
    if (command.getExecutionOutcome() == null
        || !TERMINAL_AUTOMATION_OUTCOMES.contains(command.getExecutionOutcome())
        || command.getGameplayResult() == null
        || !TERMINAL_GAMEPLAY_RESULTS.contains(command.getGameplayResult())
        || command.getAcceptedAt() == null
        || command.getCompletedAt() == null
        || command.getCompletedAt().isBefore(command.getAcceptedAt())) {
      return GetGameplayCommandStatusResponse.newBuilder()
          .setError(
              GrpcAppErrors.error(
                  meterRegistry,
                  "FAILED_PRECONDITION",
                  "Committed Automation settlement is unavailable"))
          .build();
    }
    var settlement =
        AutomationCommandSettlement.newBuilder()
            .setBinding(
                AutomationCommandSettlementBinding.newBuilder()
                    .setAutomationWorkItemId(command.getAutomationWorkItemId())
                    .setScriptId(command.getScriptId())
                    .setScriptPatchVersion(command.getScriptPatchVersion())
                    .setScriptPinEpoch(command.getScriptPinEpoch())
                    .setScriptPatchBaseVersionId(command.getScriptPatchBaseVersionId())
                    .setScriptPinControlPlaneRequestId(command.getScriptPinControlPlaneRequestId()))
            .setTenantId(Long.toString(tenantId))
            .setGameInstanceId(Long.toString(instanceId))
            .setRegionId(request.getRegionId())
            .setRegionEpoch(request.getRegionEpoch())
            .setAutomationDispatchId(request.getAutomationDispatchId())
            .setCommandId(command.getCommandId())
            .setAcceptedAtMs(toEpochMillis(command.getAcceptedAt()))
            .setCompletedAtMs(toEpochMillis(command.getCompletedAt()))
            .setExecutionOutcome(command.getExecutionOutcome())
            .setGameplayResult(command.getGameplayResult());
    if (command.getFailureCode() != null) {
      settlement.setFailureCode(command.getFailureCode());
    }
    if (command.getAdmittedReleaseBundleId() != null && command.getAdmittedVersionId() != null) {
      settlement.setAdmittedReleaseBundleId(command.getAdmittedReleaseBundleId());
      settlement.setAdmittedVersionId(command.getAdmittedVersionId());
    }
    return GetGameplayCommandStatusResponse.newBuilder()
        .setAutomationSettlement(settlement)
        .build();
  }

  private GameplayCommand findGameplayCommandStatus(GetGameplayCommandStatusRequest request) {
    requireText(request.getCommandId(), "command_id is required");
    long tenantId = parseTenantId(request.getTenantId());
    long gameInstanceId = parseGameInstanceId(request.getGameInstanceId());
    return gameplayCommandRepository
        .findByTenantIdAndGameInstanceIdAndCommandId(
            tenantId, gameInstanceId, request.getCommandId())
        .orElseThrow(() -> new IllegalArgumentException("Gameplay command not found"));
  }

  @Timed(value = "gamesessionGrpc.controlPlane.validateBuiltInCommandAlias")
  public ValidateBuiltInCommandAliasResponse validateBuiltInCommandAlias(
      ValidateBuiltInCommandAliasRequest request) {
    String alias = request.getAlias();
    if (alias == null || alias.isBlank()) {
      throw new IllegalArgumentException("alias is required");
    }
    return builtInTextCommandAliasResolver
        .resolve(alias)
        .map(normalized ->
            ValidateBuiltInCommandAliasResponse.newBuilder()
                .setSupported(true)
                .setNormalizedAlias(normalized)
                .build())
        .orElseGet(() -> ValidateBuiltInCommandAliasResponse.newBuilder().build());
  }

  @Timed(value = "gamesessionGrpc.controlPlane.enqueueAutomationCommandIfAbsent")
  public EnqueueAutomationCommandIfAbsentResponse enqueueAutomationCommandIfAbsent(
      EnqueueAutomationCommandIfAbsentRequest request) {
    return enqueueAutomationCommand(request);
  }

  private EnqueueAutomationCommandIfAbsentResponse enqueueAutomationCommand(
      EnqueueAutomationCommandIfAbsentRequest request) {
    AutomationGameplayCommandAdmissionSupport.AdmissionRequest admissionRequest =
        toAutomationAdmissionRequest(request);
    AutomationGameplayCommandAdmissionSupport.DurableAdmission durableAdmission =
        transactionOperations.execute(status ->
            AutomationGameplayCommandAdmissionSupport.admitIfAbsentDurably(
                admissionRequest,
                gameInstanceRepository,
                gameplayCommandRepository,
                runtimeRegionStatusRepository,
                gameplayAdmissionPointerAuthorityService));
    if (durableAdmission == null) {
      throw new IllegalStateException(
          "Gameplay command admission transaction returned no admission result");
    }
    AutomationGameplayCommandAdmissionSupport.AdmissionResult result =
        AutomationGameplayCommandAdmissionSupport.materializeAcceptedCommand(
            durableAdmission, admissionRequest, gameplayCommandRepository, tickService);
    return enqueueAutomationCommandResponse(result);
  }

  private AutomationGameplayCommandAdmissionSupport.AdmissionRequest toAutomationAdmissionRequest(
      EnqueueAutomationCommandIfAbsentRequest request) {
    return new AutomationGameplayCommandAdmissionSupport.AdmissionRequest(
        parseTenantId(request.getTenantId()),
        parseGameInstanceId(request.getGameInstanceId()),
        request.getRegionId(),
        request.getRegionEpoch(),
        "AUTOMATION",
        request.getAutomationDispatchId(),
        request.getAutomationWorkItemId(),
        request.getScriptId(),
        request.getScriptPatchVersion(),
        request.getScriptPatchBaseVersionId() > 0 ? request.getScriptPatchBaseVersionId() : null,
        normalizeBlank(request.getPluginId()),
        normalizeBlank(request.getPluginVersionId()),
        normalizePlayableStateScope(request.getPlayableStateScope()),
        normalizeBlank(request.getWorldSlug()),
        normalizeBlank(request.getRealmSlug()),
        parsePointerVersionClaim(request.getPointerVersion()),
        normalizeBlank(request.getOriginSourceKind()),
        normalizeBlank(request.getOriginSourceState()),
        request.getOriginSourceOrdinal() > 0 ? request.getOriginSourceOrdinal() : null,
        request.getOriginSourceDueTickId() > 0 ? request.getOriginSourceDueTickId() : null,
        request.getOriginSourceDueAtMs() > 0 ? request.getOriginSourceDueAtMs() : null,
        request.getTargetEntityId(),
        null,
        null,
        request.getCommand(),
        request.getRequiresSoloTick(),
        request.getDueTickId() > 0 ? request.getDueTickId() : null,
        request.getScriptPinEpoch() > 0 ? request.getScriptPinEpoch() : null,
        normalizeBlank(request.getScriptPinControlPlaneRequestId()));
  }

  private EnqueueAutomationCommandIfAbsentResponse enqueueAutomationCommandResponse(
      AutomationGameplayCommandAdmissionSupport.AdmissionResult result) {
    EnqueueAutomationCommandIfAbsentResponse.Builder builder =
        EnqueueAutomationCommandIfAbsentResponse.newBuilder()
            .setAccepted(result.accepted())
            .setAdmissionOutcome(result.admissionOutcome());
    if (result.commandId() != null) {
      builder.setCommandId(result.commandId());
    }
    if (result.errorCode() != null) {
      builder.setError(
          GrpcAppErrors.error(meterRegistry, result.errorCode(), result.errorMessage()));
    }
    return builder.build();
  }

  private String normalizeBlank(String value) {
    return value == null || value.isBlank() ? "" : value;
  }

  private CurrentRoutingAuthority resolveCurrentRoutingAuthority(GameInstance instance) {
    Optional<GameplayAdmissionPointerSnapshot> pointer =
        GameplayAdmissionPointerSnapshots.singularCompletePointer(
            gameplayAdmissionPointerAuthorityService.listByRuntimeTarget(
                instance.getTenantId(), instance.getId()));
    if (pointer.isEmpty()) {
      return new CurrentRoutingAuthority(
          new GameplayRoutingBundle(
              PlayableStateScope.PLAYABLE_STATE_SCOPE_UNSPECIFIED, "", "", 0L),
          false);
    }
    return new CurrentRoutingAuthority(
        new GameplayRoutingBundle(
            switch (normalizeBlank(pointer.get().stateScope())) {
              case "SHARED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
              case "ISOLATED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED;
              default -> PlayableStateScope.PLAYABLE_STATE_SCOPE_UNSPECIFIED;
            },
            normalizeBlank(pointer.get().worldSlug()),
            normalizeBlank(pointer.get().realmSlug()),
            pointer.get().pointerVersion()),
        true);
  }

  private static String normalizePlayableStateScope(PlayableStateScope playableStateScope) {
    if (playableStateScope == null) {
      return "";
    }
    return switch (playableStateScope) {
      case PLAYABLE_STATE_SCOPE_SHARED -> "SHARED";
      case PLAYABLE_STATE_SCOPE_ISOLATED -> "ISOLATED";
      case PLAYABLE_STATE_SCOPE_UNSPECIFIED, UNRECOGNIZED -> "";
    };
  }

  private static Long parsePointerVersionClaim(String pointerVersion) {
    if (pointerVersion == null || pointerVersion.isBlank()) {
      return null;
    }
    return ControlPlaneRequestParser.parsePositiveLong(pointerVersion, "pointer_version");
  }

  private record GameplayRoutingBundle(
      PlayableStateScope playableStateScope,
      String worldSlug,
      String realmSlug,
      long pointerVersion) {}

  private record CurrentRoutingAuthority(
      GameplayRoutingBundle routingBundle, boolean singularRoutingAuthority) {}

  private int boundedRemoteListLimit(int requestedLimit) {
    if (requestedLimit <= 0) {
      return 100;
    }
    return Math.min(requestedLimit, 500);
  }

  private void requireText(String value, String message) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(message);
    }
  }

  private RemoteCommandCoordinatorEntry toRemoteCoordinatorEntry(
      RemoteCommandCoordinator coordinator,
      RemoteFollowup followup,
      RemoteFollowupResult latestResult,
      GameplayCommand targetCommand) {
    RemoteCommandCoordinatorEntry.Builder builder =
        RemoteCommandCoordinatorEntry.newBuilder()
            .setCoordinatorId(coordinator.getCoordinatorId())
            .setTenantId(Long.toString(coordinator.getTenantId()))
            .setCommandId(coordinator.getCommandId())
            .setFollowupId(coordinator.getFollowupId())
            .setOriginGameInstanceId(Long.toString(coordinator.getOriginGameInstanceId()))
            .setOriginRegionId(coordinator.getOriginRegionId())
            .setOriginRegionEpoch(coordinator.getOriginRegionEpoch())
            .setTargetGameInstanceId(Long.toString(coordinator.getTargetGameInstanceId()))
            .setTargetRegionId(coordinator.getTargetRegionId())
            .setTargetRegionEpoch(coordinator.getTargetRegionEpoch())
            .setTargetDueTickId(coordinator.getTargetDueTickId())
            .setOriginDeadlineRegionEpoch(coordinator.getOriginDeadlineRegionEpoch())
            .setOriginDeadlineTickId(coordinator.getOriginDeadlineTickId())
            .setState(coordinator.getState())
            .setLateResultPolicy(coordinator.getLateResultPolicy())
            .setUpdatedAtMs(
                coordinator.getUpdatedAt() == null
                    ? 0L
                    : coordinator.getUpdatedAt().toEpochMilli());
    if (coordinator.getExecutionOutcome() != null) {
      builder.setExecutionOutcome(coordinator.getExecutionOutcome());
    }
    if (coordinator.getGameplayResult() != null) {
      builder.setGameplayResult(coordinator.getGameplayResult());
    }
    if (followup != null) {
      if (followup.getTargetEntityId() != null) {
        builder.setTargetEntityId(followup.getTargetEntityId());
      }
      if (followup.getClaimTargetAggregate() != null) {
        builder.setFollowupClaimTargetAggregate(followup.getClaimTargetAggregate());
      }
      if (followup.getEffectKey() != null) {
        builder.setFollowupEffectKey(followup.getEffectKey());
      }
      builder.setFollowupStatus(followup.getStatus());
      if (followup.getClaimedTickBatchId() != null) {
        builder.setFollowupClaimedTickBatchId(followup.getClaimedTickBatchId());
      }
      if (followup.getClaimOrdinal() != null) {
        builder.setFollowupClaimOrdinal(followup.getClaimOrdinal());
      }
      if (followup.getFailureCode() != null) {
        builder.setFollowupFailureCode(followup.getFailureCode());
      }
      if (followup.getFailureMessage() != null) {
        builder.setFollowupFailureMessage(followup.getFailureMessage());
      }
      applyTriggerScriptEventSummary(builder, followup);
      applyPayloadSummary(
          builder,
          followup.getPayloadJson(),
          followup.getPayloadKind(),
          followup.getRequestedCommand(),
          followup.isRequiresSoloTick());
      applyFollowupOriginSource(builder, followup);
      applyFollowupQueueSource(builder, followup);
      applyClaimTargetAggregate(builder, followup);
    }
    if (latestResult != null) {
      builder.setLatestResultOutcome(latestResult.getOutcome());
      if (latestResult.getResultPayloadJson() != null) {
        builder.setLatestResultPayloadJson(latestResult.getResultPayloadJson());
      }
      if (latestResult.getObservedAt() != null) {
        builder.setLatestResultObservedAtMs(latestResult.getObservedAt().toEpochMilli());
      }
      applyResultSummary(
          builder,
          latestResult.getResultPayloadJson(),
          latestResult.getResultCommandId(),
          latestResult.getResultErrorCode(),
          latestResult.getResultMessage());
    }
    applyDirectCommandProvenance(
        builder,
        coordinator.getTenantId(),
        coordinator.getScriptPatchBaseVersionId(),
        coordinator.getScriptPatchVersion(),
        coordinator.getPluginId(),
        coordinator.getPluginVersionId());
    applyDirectCommandIdentity(
        builder,
        coordinator.getAutomationDispatchId(),
        coordinator.getAutomationWorkItemId(),
        coordinator.getScriptId());
    applyRoutingBundle(
        builder,
        coordinator.getPlayableStateScope(),
        coordinator.getWorldSlug(),
        coordinator.getRealmSlug(),
        coordinator.getPointerVersion());
    applyTargetCommandStatus(builder, targetCommand);
    applyCurrentRuntimeScope(
        builder, coordinator.getTenantId(), coordinator.getOriginGameInstanceId(), true);
    applyCurrentRuntimeScope(
        builder, coordinator.getTenantId(), coordinator.getTargetGameInstanceId(), false);
    builder.setIsOriginRoutingBundleStale(
        isCurrentRoutingBundleStale(
            coordinator.getTenantId(),
            coordinator.getOriginGameInstanceId(),
            coordinator.getPlayableStateScope(),
            coordinator.getWorldSlug(),
            coordinator.getRealmSlug(),
            coordinator.getPointerVersion()));
    builder.setIsTargetRoutingBundleStale(
        isCurrentRoutingBundleStale(
            coordinator.getTenantId(),
            coordinator.getTargetGameInstanceId(),
            coordinator.getPlayableStateScope(),
            coordinator.getWorldSlug(),
            coordinator.getRealmSlug(),
            coordinator.getPointerVersion()));
    return builder.build();
  }

  private RemoteFollowupEntry toRemoteFollowupEntry(
      RemoteFollowup followup,
      GameplayCommand targetCommand,
      RemoteCommandCoordinator coordinator) {
    RemoteFollowupEntry.Builder builder =
        RemoteFollowupEntry.newBuilder()
            .setFollowupId(followup.getFollowupId())
            .setTenantId(Long.toString(followup.getTenantId()))
            .setOriginGameInstanceId(Long.toString(followup.getOriginGameInstanceId()))
            .setOriginRegionId(followup.getOriginRegionId())
            .setOriginRegionEpoch(followup.getOriginRegionEpoch())
            .setTargetGameInstanceId(Long.toString(followup.getTargetGameInstanceId()))
            .setTargetRegionId(followup.getTargetRegionId())
            .setTargetRegionEpoch(followup.getTargetRegionEpoch())
            .setDueTickId(followup.getDueTickId())
            .setEffectKey(followup.getEffectKey())
            .setStatus(followup.getStatus())
            .setCreatedAtMs(
                followup.getCreatedAt() == null ? 0L : followup.getCreatedAt().toEpochMilli())
            .setUpdatedAtMs(
                followup.getUpdatedAt() == null ? 0L : followup.getUpdatedAt().toEpochMilli());
    if (followup.getTargetEntityId() != null) {
      builder.setTargetEntityId(followup.getTargetEntityId());
    }
    if (followup.getClaimTargetAggregate() != null) {
      builder.setClaimTargetAggregate(followup.getClaimTargetAggregate());
    }
    if (followup.getClaimedTickBatchId() != null) {
      builder.setClaimedTickBatchId(followup.getClaimedTickBatchId());
    }
    if (followup.getClaimOrdinal() != null) {
      builder.setClaimOrdinal(followup.getClaimOrdinal());
    }
    if (followup.getPayloadJson() != null) {
      builder.setPayloadJson(followup.getPayloadJson());
    }
    if (followup.getFailureCode() != null) {
      builder.setFailureCode(followup.getFailureCode());
    }
    if (followup.getFailureMessage() != null) {
      builder.setFailureMessage(followup.getFailureMessage());
    }
    applyTriggerScriptEventSummary(builder, followup);
    applyDirectCommandProvenance(
        builder,
        followup.getTenantId(),
        followup.getScriptPatchBaseVersionId(),
        followup.getScriptPatchVersion(),
        followup.getPluginId(),
        followup.getPluginVersionId());
    applyDirectCommandIdentity(
        builder,
        followup.getCommandId(),
        followup.getAutomationDispatchId(),
        followup.getAutomationWorkItemId(),
        followup.getScriptId());
    applyPayloadSummary(
        builder,
        followup.getPayloadJson(),
        followup.getPayloadKind(),
        followup.getRequestedCommand(),
        followup.isRequiresSoloTick());
    applyOriginSource(
        builder,
        followup.getOriginSourceKind(),
        followup.getOriginSourceState(),
        followup.getOriginSourceOrdinal(),
        followup.getOriginSourceDueTickId(),
        followup.getOriginSourceDueAtMs());
    applyQueueSource(builder, followup);
    applyClaimTargetAggregate(builder, followup);
    applyRoutingBundle(
        builder,
        followup.getPlayableStateScope(),
        followup.getWorldSlug(),
        followup.getRealmSlug(),
        followup.getPointerVersion());
    applyCoordinatorDeadlinePolicy(builder, coordinator);
    applyTargetCommandStatus(builder, targetCommand);
    applyCurrentRuntimeScope(
        builder, followup.getTenantId(), followup.getOriginGameInstanceId(), true);
    applyCurrentRuntimeScope(
        builder, followup.getTenantId(), followup.getTargetGameInstanceId(), false);
    builder.setIsOriginRoutingBundleStale(
        isCurrentRoutingBundleStale(
            followup.getTenantId(),
            followup.getOriginGameInstanceId(),
            followup.getPlayableStateScope(),
            followup.getWorldSlug(),
            followup.getRealmSlug(),
            followup.getPointerVersion()));
    builder.setIsTargetRoutingBundleStale(
        isCurrentRoutingBundleStale(
            followup.getTenantId(),
            followup.getTargetGameInstanceId(),
            followup.getPlayableStateScope(),
            followup.getWorldSlug(),
            followup.getRealmSlug(),
            followup.getPointerVersion()));
    return builder.build();
  }

  private RemoteFollowupResultEntry toRemoteFollowupResultEntry(
      RemoteFollowupResult result,
      RemoteCommandCoordinator coordinator,
      RemoteFollowup followup,
      GameplayCommand targetCommand) {
    RemoteFollowupResultEntry.Builder builder =
        RemoteFollowupResultEntry.newBuilder()
            .setResultId(result.getResultId())
            .setTenantId(Long.toString(result.getTenantId()))
            .setCoordinatorId(result.getCoordinatorId())
            .setFollowupId(result.getFollowupId())
            .setOriginGameInstanceId(Long.toString(result.getOriginGameInstanceId()))
            .setOriginRegionId(result.getOriginRegionId())
            .setOriginRegionEpoch(result.getOriginRegionEpoch())
            .setTargetGameInstanceId(Long.toString(result.getTargetGameInstanceId()))
            .setTargetRegionId(result.getTargetRegionId())
            .setTargetRegionEpoch(result.getTargetRegionEpoch())
            .setOutcome(result.getOutcome())
            .setObservedAtMs(
                result.getObservedAt() == null ? 0L : result.getObservedAt().toEpochMilli());
    if (result.getResultPayloadJson() != null) {
      builder.setResultPayloadJson(result.getResultPayloadJson());
    }
    applyDirectCommandProvenance(
        builder,
        result.getTenantId(),
        result.getScriptPatchBaseVersionId(),
        result.getScriptPatchVersion(),
        result.getPluginId(),
        result.getPluginVersionId());
    applyDirectCommandIdentity(
        builder,
        result.getCommandId(),
        result.getAutomationDispatchId(),
        result.getAutomationWorkItemId(),
        result.getScriptId());
    String resultCommandId =
        applyResultSummary(
            builder,
            result.getResultPayloadJson(),
            result.getResultCommandId(),
            result.getResultErrorCode(),
            result.getResultMessage());
    if (targetCommand == null && resultCommandId != null) {
      targetCommand =
          gameplayCommandRepository
              .findByTenantIdAndGameInstanceIdAndCommandId(
                  result.getTenantId(), result.getTargetGameInstanceId(), resultCommandId)
              .filter(candidate ->
                  Objects.equals(candidate.getTenantId(), result.getTenantId())
                      && Objects.equals(
                          candidate.getGameInstanceId(), result.getTargetGameInstanceId())
                      && Objects.equals(candidate.getRegionId(), result.getTargetRegionId())
                      && Objects.equals(candidate.getRegionEpoch(), result.getTargetRegionEpoch())
                      && Objects.equals(candidate.getRemoteFollowupId(), result.getFollowupId()))
              .orElse(null);
    }
    if (targetCommand != null && targetCommand.getCommandId() != null) {
      builder.setResultCommandId(targetCommand.getCommandId());
    }
    applyTargetCommandStatus(builder, targetCommand);
    applyRoutingBundle(
        builder,
        result.getPlayableStateScope(),
        result.getWorldSlug(),
        result.getRealmSlug(),
        result.getPointerVersion());
    applyFollowupIdentity(builder, followup);
    applyPayloadSummary(builder, followup);
    applyOriginSource(builder, followup);
    applyQueueSource(builder, followup);
    applyClaimTargetAggregate(builder, followup);
    applyTriggerScriptEventSummary(builder, followup);
    applyCoordinatorDeadlinePolicy(builder, coordinator);
    applyCurrentRuntimeScope(builder, result.getTenantId(), result.getOriginGameInstanceId(), true);
    applyCurrentRuntimeScope(
        builder, result.getTenantId(), result.getTargetGameInstanceId(), false);
    builder.setIsOriginRoutingBundleStale(
        isCurrentRoutingBundleStale(
            result.getTenantId(),
            result.getOriginGameInstanceId(),
            result.getPlayableStateScope(),
            result.getWorldSlug(),
            result.getRealmSlug(),
            result.getPointerVersion()));
    builder.setIsTargetRoutingBundleStale(
        isCurrentRoutingBundleStale(
            result.getTenantId(),
            result.getTargetGameInstanceId(),
            result.getPlayableStateScope(),
            result.getWorldSlug(),
            result.getRealmSlug(),
            result.getPointerVersion()));
    return builder.build();
  }

  private void applyCurrentRuntimeScope(
      RemoteCommandCoordinatorEntry.Builder builder,
      long tenantId,
      long gameInstanceId,
      boolean originScope) {
    currentRuntimeBoundary(tenantId, gameInstanceId)
        .ifPresent(currentBoundary -> {
          CurrentRuntimeScopeFieldEmitter.applyCurrentRuntimeScopeFields(
              currentBoundary.gameInstanceId(),
              currentBoundary.regionId(),
              currentBoundary.regionEpoch(),
              currentBoundary.playableStateScope(),
              currentBoundary.worldSlug(),
              currentBoundary.realmSlug(),
              currentBoundary.pointerVersion(),
              originScope,
              CurrentRuntimeScopeFieldEmitter.writerFor(builder));
        });
  }

  private void applyCurrentRuntimeScope(
      RemoteFollowupEntry.Builder builder,
      long tenantId,
      long gameInstanceId,
      boolean originScope) {
    currentRuntimeBoundary(tenantId, gameInstanceId)
        .ifPresent(currentBoundary -> {
          CurrentRuntimeScopeFieldEmitter.applyCurrentRuntimeScopeFields(
              currentBoundary.gameInstanceId(),
              currentBoundary.regionId(),
              currentBoundary.regionEpoch(),
              currentBoundary.playableStateScope(),
              currentBoundary.worldSlug(),
              currentBoundary.realmSlug(),
              currentBoundary.pointerVersion(),
              originScope,
              CurrentRuntimeScopeFieldEmitter.writerFor(builder));
        });
  }

  private void applyCurrentRuntimeScope(
      RemoteFollowupResultEntry.Builder builder,
      long tenantId,
      long gameInstanceId,
      boolean originScope) {
    currentRuntimeBoundary(tenantId, gameInstanceId)
        .ifPresent(currentBoundary -> {
          CurrentRuntimeScopeFieldEmitter.applyCurrentRuntimeScopeFields(
              currentBoundary.gameInstanceId(),
              currentBoundary.regionId(),
              currentBoundary.regionEpoch(),
              currentBoundary.playableStateScope(),
              currentBoundary.worldSlug(),
              currentBoundary.realmSlug(),
              currentBoundary.pointerVersion(),
              originScope,
              CurrentRuntimeScopeFieldEmitter.writerFor(builder));
        });
  }

  private Optional<CurrentRuntimeBoundary> currentRuntimeBoundary(
      long tenantId, long gameInstanceId) {
    return currentRuntimeOwnership(tenantId, gameInstanceId)
        .map(ownership -> {
          GameInstance instance = getInstanceOrThrow(ownership.getGameInstanceId());
          CurrentRoutingAuthority authority = resolveCurrentRoutingAuthority(instance);
          GameplayRoutingBundle routingBundle = authority.routingBundle();
          GameplayAdmissionPointerSnapshots.RoutingBundle normalizedRoutingBundle =
              GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
                  routingBundle.worldSlug(),
                  routingBundle.realmSlug(),
                  routingBundle.pointerVersion());
          boolean singularRoutingAuthority =
              authority.singularRoutingAuthority() && normalizedRoutingBundle != null;
          return new CurrentRuntimeBoundary(
              ownership.getGameInstanceId(),
              ownership.getRegionId(),
              ownership.getRegionEpoch(),
              routingBundle.playableStateScope(),
              singularRoutingAuthority,
              normalizedRoutingBundle == null ? "" : normalizedRoutingBundle.worldSlug(),
              normalizedRoutingBundle == null ? "" : normalizedRoutingBundle.realmSlug(),
              normalizedRoutingBundle == null ? null : normalizedRoutingBundle.pointerVersion());
        });
  }

  private boolean isCurrentRoutingBundleStale(
      long tenantId,
      long gameInstanceId,
      String persistedPlayableStateScope,
      String persistedWorldSlug,
      String persistedRealmSlug,
      Long persistedPointerVersion) {
    return currentRuntimeBoundary(tenantId, gameInstanceId)
        .map(currentBoundary -> {
          if (!currentBoundary.singularRoutingAuthority()) {
            return hasPersistedRoutingBundleClaim(
                persistedPlayableStateScope,
                persistedWorldSlug,
                persistedRealmSlug,
                persistedPointerVersion);
          }
          return isRoutingBundleStale(
              persistedPlayableStateScope,
              persistedWorldSlug,
              persistedRealmSlug,
              persistedPointerVersion,
              currentBoundary);
        })
        .orElseGet(() ->
            hasPersistedRoutingBundleClaim(
                persistedPlayableStateScope,
                persistedWorldSlug,
                persistedRealmSlug,
                persistedPointerVersion));
  }

  private static boolean hasPersistedRoutingBundleClaim(
      String persistedPlayableStateScope,
      String persistedWorldSlug,
      String persistedRealmSlug,
      Long persistedPointerVersion) {
    if (persistedPlayableStateScope != null && !persistedPlayableStateScope.isBlank()) {
      return true;
    }
    return GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
            persistedWorldSlug, persistedRealmSlug, persistedPointerVersion)
        != null;
  }

  private static boolean isRoutingBundleStale(
      String persistedPlayableStateScope,
      String persistedWorldSlug,
      String persistedRealmSlug,
      Long persistedPointerVersion,
      CurrentRuntimeBoundary currentBoundary) {
    GameplayAdmissionPointerSnapshots.RoutingBundle persistedRoutingBundle =
        GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
            persistedWorldSlug, persistedRealmSlug, persistedPointerVersion);
    GameplayAdmissionPointerSnapshots.RoutingBundle currentRoutingBundle =
        GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
            currentBoundary.worldSlug(),
            currentBoundary.realmSlug(),
            currentBoundary.pointerVersion());
    String normalizedPersistedPlayableStateScope =
        persistedPlayableStateScope == null || persistedPlayableStateScope.isBlank()
            ? ""
            : persistedPlayableStateScope;
    String currentPlayableStateScope =
        normalizePlayableStateScope(currentBoundary.playableStateScope());
    String normalizedPersistedWorldSlug =
        persistedRoutingBundle == null ? "" : persistedRoutingBundle.worldSlug();
    String normalizedPersistedRealmSlug =
        persistedRoutingBundle == null ? "" : persistedRoutingBundle.realmSlug();
    long normalizedPersistedPointerVersion =
        persistedRoutingBundle == null ? 0L : persistedRoutingBundle.pointerVersion();
    String currentWorldSlug = currentRoutingBundle == null ? "" : currentRoutingBundle.worldSlug();
    String currentRealmSlug = currentRoutingBundle == null ? "" : currentRoutingBundle.realmSlug();
    long currentPointerVersion =
        currentRoutingBundle == null ? 0L : currentRoutingBundle.pointerVersion();
    return !normalizedPersistedPlayableStateScope.equals(currentPlayableStateScope)
        || !normalizedPersistedWorldSlug.equals(currentWorldSlug)
        || !normalizedPersistedRealmSlug.equals(currentRealmSlug)
        || normalizedPersistedPointerVersion != currentPointerVersion;
  }

  private void applyDirectCommandProvenance(
      RemoteCommandCoordinatorEntry.Builder builder,
      long tenantId,
      Long baseVersionId,
      String scriptPatchVersion,
      String pluginId,
      String pluginVersionId) {
    if (scriptPatchVersion != null && !scriptPatchVersion.isBlank()) {
      builder.setScriptPatchVersion(scriptPatchVersion);
      builder.setPublication(
          scriptPatchPublicationLink(tenantId, scriptPatchVersion, baseVersionId));
    }
    if (pluginId != null) {
      builder.setPluginId(pluginId);
    }
    if (pluginVersionId != null) {
      builder.setPluginVersionId(pluginVersionId);
    }
    if (pluginId != null
        && !pluginId.isBlank()
        && pluginVersionId != null
        && !pluginVersionId.isBlank()) {
      builder.setPluginPublication(pluginPublicationLink(tenantId, pluginId, pluginVersionId));
    }
  }

  private static void applyDirectCommandIdentity(
      RemoteCommandCoordinatorEntry.Builder builder,
      String automationDispatchId,
      String automationWorkItemId,
      String scriptId) {
    if (automationDispatchId != null) {
      builder.setAutomationDispatchId(automationDispatchId);
    }
    if (automationWorkItemId != null) {
      builder.setAutomationWorkItemId(automationWorkItemId);
    }
    if (scriptId != null) {
      builder.setScriptId(scriptId);
    }
  }

  private static void applyFollowupOriginSource(
      RemoteCommandCoordinatorEntry.Builder builder, RemoteFollowup followup) {
    if (followup.getOriginSourceKind() != null) {
      builder.setFollowupOriginSourceKind(followup.getOriginSourceKind());
    }
    if (followup.getOriginSourceState() != null) {
      builder.setFollowupOriginSourceState(followup.getOriginSourceState());
    }
    if (followup.getOriginSourceOrdinal() != null) {
      builder.setFollowupOriginSourceOrdinal(followup.getOriginSourceOrdinal());
    }
    if (followup.getOriginSourceDueTickId() != null) {
      builder.setFollowupOriginSourceDueTickId(followup.getOriginSourceDueTickId());
    }
    if (followup.getOriginSourceDueAtMs() != null) {
      builder.setFollowupOriginSourceDueAtMs(followup.getOriginSourceDueAtMs());
    }
  }

  private static void applyFollowupQueueSource(
      RemoteCommandCoordinatorEntry.Builder builder, RemoteFollowup followup) {
    if (followup.getQueueSourceKind() != null) {
      builder.setFollowupQueueSourceKind(followup.getQueueSourceKind());
    }
    if (followup.getQueueSourceState() != null) {
      builder.setFollowupQueueSourceState(followup.getQueueSourceState());
    }
    if (followup.getQueueSourceOrdinal() != null) {
      builder.setFollowupQueueSourceOrdinal(followup.getQueueSourceOrdinal());
    }
    if (followup.getQueueSourceDueTickId() != null) {
      builder.setFollowupQueueSourceDueTickId(followup.getQueueSourceDueTickId());
    }
    if (followup.getQueueSourceDueAtMs() != null) {
      builder.setFollowupQueueSourceDueAtMs(followup.getQueueSourceDueAtMs());
    }
  }

  private static void applyOriginSource(
      RemoteFollowupEntry.Builder builder,
      String originSourceKind,
      String originSourceState,
      Long originSourceOrdinal,
      Long originSourceDueTickId,
      Long originSourceDueAtMs) {
    if (originSourceKind != null) {
      builder.setOriginSourceKind(originSourceKind);
    }
    if (originSourceState != null) {
      builder.setOriginSourceState(originSourceState);
    }
    if (originSourceOrdinal != null) {
      builder.setOriginSourceOrdinal(originSourceOrdinal);
    }
    if (originSourceDueTickId != null) {
      builder.setOriginSourceDueTickId(originSourceDueTickId);
    }
    if (originSourceDueAtMs != null) {
      builder.setOriginSourceDueAtMs(originSourceDueAtMs);
    }
  }

  private static void applyQueueSource(
      RemoteFollowupEntry.Builder builder, RemoteFollowup followup) {
    if (followup == null) {
      return;
    }
    if (followup.getQueueSourceKind() != null) {
      builder.setQueueSourceKind(followup.getQueueSourceKind());
    }
    if (followup.getQueueSourceState() != null) {
      builder.setQueueSourceState(followup.getQueueSourceState());
    }
    if (followup.getQueueSourceOrdinal() != null) {
      builder.setQueueSourceOrdinal(followup.getQueueSourceOrdinal());
    }
    if (followup.getQueueSourceDueTickId() != null) {
      builder.setQueueSourceDueTickId(followup.getQueueSourceDueTickId());
    }
    if (followup.getQueueSourceDueAtMs() != null) {
      builder.setQueueSourceDueAtMs(followup.getQueueSourceDueAtMs());
    }
  }

  private static void applyTriggerScriptEventSummary(
      RemoteCommandCoordinatorEntry.Builder builder, RemoteFollowup followup) {
    if (followup.getEventType() != null) {
      builder.setFollowupEventType(followup.getEventType());
    }
    if (followup.getEventSchemaVersion() != null) {
      builder.setFollowupEventSchemaVersion(followup.getEventSchemaVersion());
    }
    if (followup.getScriptEventId() != null) {
      builder.setFollowupScriptEventId(followup.getScriptEventId());
    }
    if (followup.getTriggerMode() != null) {
      builder.setFollowupTriggerMode(followup.getTriggerMode());
    }
    if (followup.getReadSnapshotToken() != null) {
      builder.setFollowupReadSnapshotToken(followup.getReadSnapshotToken());
    }
    if (followup.getEventPayloadJson() != null) {
      builder.setFollowupEventPayloadJson(followup.getEventPayloadJson());
    }
  }

  private static void applyTriggerScriptEventSummary(
      RemoteFollowupEntry.Builder builder, RemoteFollowup followup) {
    if (followup.getEventType() != null) {
      builder.setEventType(followup.getEventType());
    }
    if (followup.getEventSchemaVersion() != null) {
      builder.setEventSchemaVersion(followup.getEventSchemaVersion());
    }
    if (followup.getScriptEventId() != null) {
      builder.setScriptEventId(followup.getScriptEventId());
    }
    if (followup.getTriggerMode() != null) {
      builder.setTriggerMode(followup.getTriggerMode());
    }
    if (followup.getReadSnapshotToken() != null) {
      builder.setReadSnapshotToken(followup.getReadSnapshotToken());
    }
    if (followup.getEventPayloadJson() != null) {
      builder.setEventPayloadJson(followup.getEventPayloadJson());
    }
  }

  private static void applyRoutingBundle(
      RemoteCommandCoordinatorEntry.Builder builder,
      String playableStateScope,
      String worldSlug,
      String realmSlug,
      Long pointerVersion) {
    if (playableStateScope != null && !playableStateScope.isBlank()) {
      builder.setPlayableStateScope(toPlayableStateScopeStatus(playableStateScope));
    }
    GameplayAdmissionPointerSnapshots.RoutingBundle routingBundle =
        GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
            worldSlug, realmSlug, pointerVersion);
    if (routingBundle != null) {
      builder.setWorldSlug(routingBundle.worldSlug());
      builder.setRealmSlug(routingBundle.realmSlug());
      builder.setPointerVersion(routingBundle.pointerVersion());
    }
  }

  private static void applyTargetCommandStatus(
      RemoteCommandCoordinatorEntry.Builder builder, GameplayCommand targetCommand) {
    if (targetCommand == null) {
      return;
    }
    builder.setTargetCommandId(targetCommand.getCommandId());
    builder.setLatestResultCommandId(targetCommand.getCommandId());
    if (targetCommand.getExecutionOutcome() != null) {
      builder.setTargetCommandExecutionOutcome(targetCommand.getExecutionOutcome());
    }
    if (targetCommand.getGameplayResult() != null) {
      builder.setTargetCommandGameplayResult(targetCommand.getGameplayResult());
    }
  }

  private void applyDirectCommandProvenance(
      RemoteFollowupEntry.Builder builder,
      long tenantId,
      Long baseVersionId,
      String scriptPatchVersion,
      String pluginId,
      String pluginVersionId) {
    if (scriptPatchVersion != null && !scriptPatchVersion.isBlank()) {
      builder.setScriptPatchVersion(scriptPatchVersion);
      builder.setPublication(
          scriptPatchPublicationLink(tenantId, scriptPatchVersion, baseVersionId));
    }
    if (pluginId != null) {
      builder.setPluginId(pluginId);
    }
    if (pluginVersionId != null) {
      builder.setPluginVersionId(pluginVersionId);
    }
    if (pluginId != null
        && !pluginId.isBlank()
        && pluginVersionId != null
        && !pluginVersionId.isBlank()) {
      builder.setPluginPublication(pluginPublicationLink(tenantId, pluginId, pluginVersionId));
    }
  }

  private static void applyDirectCommandIdentity(
      RemoteFollowupEntry.Builder builder,
      String commandId,
      String automationDispatchId,
      String automationWorkItemId,
      String scriptId) {
    if (commandId != null) {
      builder.setCommandId(commandId);
    }
    if (automationDispatchId != null) {
      builder.setAutomationDispatchId(automationDispatchId);
    }
    if (automationWorkItemId != null) {
      builder.setAutomationWorkItemId(automationWorkItemId);
    }
    if (scriptId != null) {
      builder.setScriptId(scriptId);
    }
  }

  private static void applyClaimTargetAggregate(
      RemoteFollowupEntry.Builder builder, RemoteFollowup followup) {
    if (followup != null && followup.getClaimTargetAggregate() != null) {
      builder.setClaimTargetAggregate(followup.getClaimTargetAggregate());
    }
  }

  private static void applyClaimTargetAggregate(
      RemoteFollowupResultEntry.Builder builder, RemoteFollowup followup) {
    if (followup != null && followup.getClaimTargetAggregate() != null) {
      builder.setClaimTargetAggregate(followup.getClaimTargetAggregate());
    }
  }

  private static void applyClaimTargetAggregate(
      RemoteCommandCoordinatorEntry.Builder builder, RemoteFollowup followup) {
    if (followup != null && followup.getClaimTargetAggregate() != null) {
      builder.setFollowupClaimTargetAggregate(followup.getClaimTargetAggregate());
    }
  }

  private static void applyRoutingBundle(
      RemoteFollowupEntry.Builder builder,
      String playableStateScope,
      String worldSlug,
      String realmSlug,
      Long pointerVersion) {
    if (playableStateScope != null && !playableStateScope.isBlank()) {
      builder.setPlayableStateScope(toPlayableStateScopeStatus(playableStateScope));
    }
    GameplayAdmissionPointerSnapshots.RoutingBundle routingBundle =
        GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
            worldSlug, realmSlug, pointerVersion);
    if (routingBundle != null) {
      builder.setWorldSlug(routingBundle.worldSlug());
      builder.setRealmSlug(routingBundle.realmSlug());
      builder.setPointerVersion(routingBundle.pointerVersion());
    }
  }

  private static void applyTargetCommandStatus(
      RemoteFollowupEntry.Builder builder, GameplayCommand targetCommand) {
    if (targetCommand == null) {
      return;
    }
    builder.setTargetCommandId(targetCommand.getCommandId());
    if (targetCommand.getExecutionOutcome() != null) {
      builder.setTargetCommandExecutionOutcome(targetCommand.getExecutionOutcome());
    }
    if (targetCommand.getGameplayResult() != null) {
      builder.setTargetCommandGameplayResult(targetCommand.getGameplayResult());
    }
  }

  private static void applyCoordinatorDeadlinePolicy(
      RemoteFollowupEntry.Builder builder, RemoteCommandCoordinator coordinator) {
    if (coordinator == null) {
      return;
    }
    builder.setOriginDeadlineRegionEpoch(coordinator.getOriginDeadlineRegionEpoch());
    builder.setOriginDeadlineTickId(coordinator.getOriginDeadlineTickId());
    if (coordinator.getLateResultPolicy() != null) {
      builder.setLateResultPolicy(coordinator.getLateResultPolicy());
    }
  }

  private void applyDirectCommandProvenance(
      RemoteFollowupResultEntry.Builder builder,
      long tenantId,
      Long baseVersionId,
      String scriptPatchVersion,
      String pluginId,
      String pluginVersionId) {
    if (scriptPatchVersion != null && !scriptPatchVersion.isBlank()) {
      builder.setScriptPatchVersion(scriptPatchVersion);
      builder.setPublication(
          scriptPatchPublicationLink(tenantId, scriptPatchVersion, baseVersionId));
    }
    if (pluginId != null) {
      builder.setPluginId(pluginId);
    }
    if (pluginVersionId != null) {
      builder.setPluginVersionId(pluginVersionId);
    }
    if (pluginId != null
        && !pluginId.isBlank()
        && pluginVersionId != null
        && !pluginVersionId.isBlank()) {
      builder.setPluginPublication(pluginPublicationLink(tenantId, pluginId, pluginVersionId));
    }
  }

  private static void applyDirectCommandIdentity(
      RemoteFollowupResultEntry.Builder builder,
      String commandId,
      String automationDispatchId,
      String automationWorkItemId,
      String scriptId) {
    if (commandId != null) {
      builder.setCommandId(commandId);
    }
    if (automationDispatchId != null) {
      builder.setAutomationDispatchId(automationDispatchId);
    }
    if (automationWorkItemId != null) {
      builder.setAutomationWorkItemId(automationWorkItemId);
    }
    if (scriptId != null) {
      builder.setScriptId(scriptId);
    }
  }

  private static void applyRoutingBundle(
      RemoteFollowupResultEntry.Builder builder,
      String playableStateScope,
      String worldSlug,
      String realmSlug,
      Long pointerVersion) {
    if (playableStateScope != null && !playableStateScope.isBlank()) {
      builder.setPlayableStateScope(toPlayableStateScopeStatus(playableStateScope));
    }
    GameplayAdmissionPointerSnapshots.RoutingBundle routingBundle =
        GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
            worldSlug, realmSlug, pointerVersion);
    if (routingBundle != null) {
      builder.setWorldSlug(routingBundle.worldSlug());
      builder.setRealmSlug(routingBundle.realmSlug());
      builder.setPointerVersion(routingBundle.pointerVersion());
    }
  }

  private static void applyTargetCommandStatus(
      RemoteFollowupResultEntry.Builder builder, GameplayCommand targetCommand) {
    if (targetCommand == null) {
      return;
    }
    if (targetCommand.getExecutionOutcome() != null) {
      builder.setResultCommandExecutionOutcome(targetCommand.getExecutionOutcome());
    }
    if (targetCommand.getGameplayResult() != null) {
      builder.setResultCommandGameplayResult(targetCommand.getGameplayResult());
    }
  }

  private static void applyCoordinatorDeadlinePolicy(
      RemoteFollowupResultEntry.Builder builder, RemoteCommandCoordinator coordinator) {
    if (coordinator == null) {
      return;
    }
    builder.setOriginDeadlineRegionEpoch(coordinator.getOriginDeadlineRegionEpoch());
    builder.setOriginDeadlineTickId(coordinator.getOriginDeadlineTickId());
    if (coordinator.getLateResultPolicy() != null) {
      builder.setLateResultPolicy(coordinator.getLateResultPolicy());
    }
  }

  private static void applyFollowupIdentity(
      RemoteFollowupResultEntry.Builder builder, RemoteFollowup followup) {
    if (followup == null) {
      return;
    }
    if (followup.getTargetEntityId() != null) {
      builder.setTargetEntityId(followup.getTargetEntityId());
    }
    if (followup.getClaimTargetAggregate() != null) {
      builder.setClaimTargetAggregate(followup.getClaimTargetAggregate());
    }
    if (followup.getEffectKey() != null) {
      builder.setEffectKey(followup.getEffectKey());
    }
    if (followup.getFailureCode() != null) {
      builder.setFailureCode(followup.getFailureCode());
    }
    if (followup.getFailureMessage() != null) {
      builder.setFailureMessage(followup.getFailureMessage());
    }
  }

  private static void applyPayloadSummary(
      RemoteFollowupResultEntry.Builder builder, RemoteFollowup followup) {
    if (followup == null) {
      return;
    }
    PayloadSummary summary =
        payloadSummary(
            followup.getPayloadJson(),
            followup.getPayloadKind(),
            followup.getRequestedCommand(),
            followup.isRequiresSoloTick());
    if (summary.kind() != null) {
      builder.setPayloadKind(summary.kind());
    }
    if (summary.requiresSoloTick()) {
      builder.setRequiresSoloTick(true);
    }
  }

  private static void applyOriginSource(
      RemoteFollowupResultEntry.Builder builder, RemoteFollowup followup) {
    if (followup == null) {
      return;
    }
    if (followup.getOriginSourceKind() != null) {
      builder.setOriginSourceKind(followup.getOriginSourceKind());
    }
    if (followup.getOriginSourceState() != null) {
      builder.setOriginSourceState(followup.getOriginSourceState());
    }
    if (followup.getOriginSourceOrdinal() != null) {
      builder.setOriginSourceOrdinal(followup.getOriginSourceOrdinal());
    }
    if (followup.getOriginSourceDueTickId() != null) {
      builder.setOriginSourceDueTickId(followup.getOriginSourceDueTickId());
    }
    if (followup.getOriginSourceDueAtMs() != null) {
      builder.setOriginSourceDueAtMs(followup.getOriginSourceDueAtMs());
    }
  }

  private static void applyQueueSource(
      RemoteFollowupResultEntry.Builder builder, RemoteFollowup followup) {
    if (followup == null) {
      return;
    }
    if (followup.getQueueSourceKind() != null) {
      builder.setQueueSourceKind(followup.getQueueSourceKind());
    }
    if (followup.getQueueSourceState() != null) {
      builder.setQueueSourceState(followup.getQueueSourceState());
    }
    if (followup.getQueueSourceOrdinal() != null) {
      builder.setQueueSourceOrdinal(followup.getQueueSourceOrdinal());
    }
    if (followup.getQueueSourceDueTickId() != null) {
      builder.setQueueSourceDueTickId(followup.getQueueSourceDueTickId());
    }
    if (followup.getQueueSourceDueAtMs() != null) {
      builder.setQueueSourceDueAtMs(followup.getQueueSourceDueAtMs());
    }
  }

  private static void applyTriggerScriptEventSummary(
      RemoteFollowupResultEntry.Builder builder, RemoteFollowup followup) {
    if (followup == null) {
      return;
    }
    if (followup.getEventType() != null) {
      builder.setEventType(followup.getEventType());
    }
    if (followup.getEventSchemaVersion() != null) {
      builder.setEventSchemaVersion(followup.getEventSchemaVersion());
    }
    if (followup.getScriptEventId() != null) {
      builder.setScriptEventId(followup.getScriptEventId());
    }
    if (followup.getTriggerMode() != null) {
      builder.setTriggerMode(followup.getTriggerMode());
    }
    if (followup.getReadSnapshotToken() != null) {
      builder.setReadSnapshotToken(followup.getReadSnapshotToken());
    }
    if (followup.getEventPayloadJson() != null) {
      builder.setEventPayloadJson(followup.getEventPayloadJson());
    }
  }

  private static void applyPayloadSummary(
      RemoteCommandCoordinatorEntry.Builder builder,
      String payloadJson,
      String payloadKind,
      String requestedCommand,
      boolean requiresSoloTick) {
    PayloadSummary summary =
        payloadSummary(payloadJson, payloadKind, requestedCommand, requiresSoloTick);
    if (summary.kind() != null) {
      builder.setFollowupPayloadKind(summary.kind());
    }
    if (summary.command() != null) {
      builder.setFollowupRequestedCommand(summary.command());
    }
    if (summary.requiresSoloTick()) {
      builder.setFollowupRequiresSoloTick(true);
    }
  }

  private static void applyPayloadSummary(
      RemoteFollowupEntry.Builder builder,
      String payloadJson,
      String payloadKind,
      String requestedCommand,
      boolean requiresSoloTick) {
    PayloadSummary summary =
        payloadSummary(payloadJson, payloadKind, requestedCommand, requiresSoloTick);
    if (summary.kind() != null) {
      builder.setPayloadKind(summary.kind());
    }
    if (summary.command() != null) {
      builder.setRequestedCommand(summary.command());
    }
    if (summary.requiresSoloTick()) {
      builder.setRequiresSoloTick(true);
    }
  }

  private static void applyResultSummary(
      RemoteCommandCoordinatorEntry.Builder builder,
      String payloadJson,
      String durableCommandId,
      String durableErrorCode,
      String durableMessage) {
    ResultSummary summary =
        resultSummary(payloadJson, durableCommandId, durableErrorCode, durableMessage);
    if (summary.commandId() != null) {
      builder.setLatestResultCommandId(summary.commandId());
    }
    if (summary.errorCode() != null) {
      builder.setLatestResultErrorCode(summary.errorCode());
    }
    if (summary.message() != null) {
      builder.setLatestResultMessage(summary.message());
    }
  }

  private static String applyResultSummary(
      RemoteFollowupResultEntry.Builder builder,
      String payloadJson,
      String durableCommandId,
      String durableErrorCode,
      String durableMessage) {
    ResultSummary summary =
        resultSummary(payloadJson, durableCommandId, durableErrorCode, durableMessage);
    if (summary.commandId() != null) {
      builder.setResultCommandId(summary.commandId());
    }
    if (summary.errorCode() != null) {
      builder.setResultErrorCode(summary.errorCode());
    }
    if (summary.message() != null) {
      builder.setResultMessage(summary.message());
    }
    return summary.commandId();
  }

  private static void applyResultSummary(
      GameplayCommandStatus.Builder builder,
      String payloadJson,
      String durableCommandId,
      String durableErrorCode,
      String durableMessage) {
    ResultSummary summary =
        resultSummary(payloadJson, durableCommandId, durableErrorCode, durableMessage);
    if (summary.commandId() != null) {
      builder.setRemoteResultCommandId(summary.commandId());
    }
    if (summary.errorCode() != null) {
      builder.setRemoteResultErrorCode(summary.errorCode());
    }
    if (summary.message() != null) {
      builder.setRemoteResultMessage(summary.message());
    }
  }

  private static PayloadSummary payloadSummary(
      String payloadJson, String payloadKind, String requestedCommand, boolean requiresSoloTick) {
    if ((payloadKind != null && !payloadKind.isBlank())
        || (requestedCommand != null && !requestedCommand.isBlank())
        || requiresSoloTick) {
      return new PayloadSummary(
          blankToNull(payloadKind), blankToNull(requestedCommand), requiresSoloTick);
    }
    if (payloadJson == null || payloadJson.isBlank()) {
      return new PayloadSummary(null, null, false);
    }
    try {
      JsonNode root = OBJECT_MAPPER.readTree(payloadJson);
      String kind = blankToNull(root.path("kind").asText(""));
      String command = blankToNull(root.path("command").asText(""));
      return new PayloadSummary(kind, command, root.path("requiresSoloTick").asBoolean(false));
    } catch (IOException ignored) {
      return new PayloadSummary(null, null, false);
    }
  }

  private static ResultSummary resultSummary(
      String payloadJson, String durableCommandId, String durableErrorCode, String durableMessage) {
    ResultSummary payloadSummary = resultSummaryFromJson(payloadJson);
    if ((durableCommandId != null && !durableCommandId.isBlank())
        || payloadSummary.commandId() != null
        || (durableErrorCode != null && !durableErrorCode.isBlank())
        || payloadSummary.errorCode() != null
        || (durableMessage != null && !durableMessage.isBlank())
        || payloadSummary.message() != null) {
      return new ResultSummary(
          durableCommandId != null && !durableCommandId.isBlank()
              ? durableCommandId
              : payloadSummary.commandId(),
          durableErrorCode != null && !durableErrorCode.isBlank()
              ? durableErrorCode
              : payloadSummary.errorCode(),
          durableMessage != null && !durableMessage.isBlank()
              ? durableMessage
              : payloadSummary.message());
    }
    return new ResultSummary(null, null, null);
  }

  private static ResultSummary resultSummaryFromJson(String payloadJson) {
    if (payloadJson == null || payloadJson.isBlank()) {
      return new ResultSummary(null, null, null);
    }
    try {
      JsonNode root = OBJECT_MAPPER.readTree(payloadJson);
      String commandId = blankToNull(root.path("commandId").asText(""));
      String errorCode = blankToNull(root.path("errorCode").asText(""));
      if (errorCode == null && root.has("failureCode")) {
        errorCode = blankToNull(root.path("failureCode").asText(""));
      }
      String message = blankToNull(root.path("message").asText(""));
      return new ResultSummary(commandId, errorCode, message);
    } catch (IOException ignored) {
      return new ResultSummary(null, null, null);
    }
  }

  private record PayloadSummary(String kind, String command, boolean requiresSoloTick) {}

  private record ResultSummary(String commandId, String errorCode, String message) {}

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static String blankToEmpty(String value) {
    return value == null || value.isBlank() ? "" : value;
  }

  private GameplayCommandStatus toStatus(GameplayCommand command) {
    RemoteCommandCoordinator remoteCoordinator = resolveRemoteCoordinator(command);
    RemoteFollowup remoteFollowup = resolveRemoteFollowup(command, remoteCoordinator);
    GameplayCommand remoteTargetCommand =
        remoteCoordinator == null
            ? null
            : linkedTargetCommand(
                command.getTenantId(),
                remoteCoordinator.getTargetGameInstanceId(),
                remoteCoordinator.getTargetRegionId(),
                remoteCoordinator.getTargetRegionEpoch(),
                remoteCoordinator.getFollowupId());
    RemoteFollowupResult latestRemoteResult =
        remoteCoordinator == null || remoteFollowupResultRepository == null
            ? null
            : latestRemoteResult(remoteCoordinator);
    GameplayCommandStatus.Builder builder =
        GameplayCommandStatus.newBuilder()
            .setCommandId(command.getCommandId())
            .setTenantId(command.getTenantId().toString())
            .setGameInstanceId(command.getGameInstanceId().toString())
            .setSessionId(command.getSessionId().toString())
            .setCommandName(command.getCommandName())
            .setSanitizedCommandText(command.getSanitizedCommandText())
            .setRequiresSoloTick(command.isRequiresSoloTick())
            .setExecutionOutcome(command.getExecutionOutcome())
            .setGameplayResult(command.getGameplayResult())
            .setAcceptedAtMs(toEpochMillis(command.getAcceptedAt()))
            .setLastAttemptAtMs(toEpochMillis(command.getLastAttemptAt()))
            .setAttemptCount(command.getAttemptCount())
            .setPlayableStateScope(toPlayableStateScopeStatus(command.getPlayableStateScope()));
    if (command.getAccountUuid() != null
        && net.firedevops.firemud.gamesession.service.SessionContext.isCanonicalAccountIdentity(
            command.getAccountUuid().toString())) {
      builder.setAccountId(command.getAccountUuid().toString());
    }
    if (command.getCharacterId() != null) {
      builder.setCharacterId(command.getCharacterId().toString());
    }
    if (command.getStagedAt() != null) {
      builder.setStagedAtMs(toEpochMillis(command.getStagedAt()));
    }
    if (command.getCompletedAt() != null) {
      builder.setCompletedAtMs(toEpochMillis(command.getCompletedAt()));
    }
    if (command.getFailureCode() != null) {
      builder.setFailureCode(command.getFailureCode());
    }
    if (command.getFailureMessage() != null) {
      builder.setFailureMessage(command.getFailureMessage());
    }
    if (command.getSourceType() != null) {
      builder.setSourceType(command.getSourceType());
    }
    if (command.getAutomationDispatchId() != null) {
      builder.setAutomationDispatchId(command.getAutomationDispatchId());
    }
    if (command.getAutomationWorkItemId() != null) {
      builder.setAutomationWorkItemId(command.getAutomationWorkItemId());
    }
    if (command.getScriptId() != null) {
      builder.setScriptId(command.getScriptId());
    }
    if (command.getScriptPatchVersion() != null) {
      builder.setScriptPatchVersion(command.getScriptPatchVersion());
    }
    if (command.getPluginId() != null) {
      builder.setPluginId(command.getPluginId());
    }
    if (command.getPluginVersionId() != null) {
      builder.setPluginVersionId(command.getPluginVersionId());
    }
    if (command.getTargetEntityId() != null) {
      builder.setTargetEntityId(command.getTargetEntityId());
    }
    if (command.getRemoteCoordinatorId() != null) {
      builder.setRemoteCoordinatorId(command.getRemoteCoordinatorId());
    }
    if (command.getRemoteFollowupId() != null) {
      builder.setRemoteFollowupId(command.getRemoteFollowupId());
    }
    if (command.getRegionId() != null) {
      builder.setRegionId(command.getRegionId());
    }
    if (command.getRegionEpoch() != null) {
      builder.setRegionEpoch(command.getRegionEpoch());
    }
    if (command.getDueTickId() != null) {
      builder.setDueTickId(command.getDueTickId());
    }
    if (command.getEnqueueSeq() != null) {
      builder.setEnqueueSeq(command.getEnqueueSeq());
    }
    GameplayAdmissionPointerSnapshots.RoutingBundle routingBundle =
        GameplayAdmissionPointerSnapshots.normalizeRoutingBundle(
            command.getWorldSlug(), command.getRealmSlug(), command.getPointerVersion());
    if (routingBundle != null) {
      builder.setWorldSlug(routingBundle.worldSlug());
      builder.setRealmSlug(routingBundle.realmSlug());
      builder.setPointerVersion(routingBundle.pointerVersion());
    }
    if (command.getOriginSourceKind() != null) {
      builder.setOriginSourceKind(command.getOriginSourceKind());
    }
    if (command.getOriginSourceState() != null) {
      builder.setOriginSourceState(command.getOriginSourceState());
    }
    if (command.getOriginSourceOrdinal() != null) {
      builder.setOriginSourceOrdinal(command.getOriginSourceOrdinal());
    }
    if (command.getOriginSourceDueTickId() != null) {
      builder.setOriginSourceDueTickId(command.getOriginSourceDueTickId());
    }
    if (command.getOriginSourceDueAtMs() != null) {
      builder.setOriginSourceDueAtMs(command.getOriginSourceDueAtMs());
    }
    if (command.getQueueSourceKind() != null) {
      builder.setQueueSourceKind(command.getQueueSourceKind());
    }
    if (command.getQueueSourceState() != null) {
      builder.setQueueSourceState(command.getQueueSourceState());
    }
    if (command.getQueueSourceOrdinal() != null) {
      builder.setQueueSourceOrdinal(command.getQueueSourceOrdinal());
    }
    if (command.getQueueSourceDueTickId() != null) {
      builder.setQueueSourceDueTickId(command.getQueueSourceDueTickId());
    }
    if (command.getQueueSourceDueAtMs() != null) {
      builder.setQueueSourceDueAtMs(command.getQueueSourceDueAtMs());
    }
    currentRuntimeBoundary(command.getTenantId(), command.getGameInstanceId())
        .ifPresent(currentBoundary -> {
          if (currentBoundary.gameInstanceId() > 0) {
            builder.setCurrentRuntimeGameInstanceId(
                Long.toString(currentBoundary.gameInstanceId()));
          }
          if (currentBoundary.regionId() != null && !currentBoundary.regionId().isBlank()) {
            builder.setCurrentRuntimeRegionId(currentBoundary.regionId());
          }
          builder.setCurrentRuntimeRegionEpoch(currentBoundary.regionEpoch());
          if (currentBoundary.playableStateScope() != null) {
            builder.setCurrentRuntimePlayableStateScope(currentBoundary.playableStateScope());
          }
          if (currentBoundary.worldSlug() != null && !currentBoundary.worldSlug().isBlank()) {
            builder.setCurrentRuntimeWorldSlug(currentBoundary.worldSlug());
          }
          if (currentBoundary.realmSlug() != null && !currentBoundary.realmSlug().isBlank()) {
            builder.setCurrentRuntimeRealmSlug(currentBoundary.realmSlug());
          }
          if (currentBoundary.pointerVersion() != null && currentBoundary.pointerVersion() > 0) {
            builder.setCurrentRuntimePointerVersion(currentBoundary.pointerVersion());
          }
        });
    builder.setIsCurrentRuntimeRoutingBundleStale(
        isCurrentRoutingBundleStale(
            command.getTenantId(),
            command.getGameInstanceId(),
            command.getPlayableStateScope(),
            command.getWorldSlug(),
            command.getRealmSlug(),
            command.getPointerVersion()));
    if (remoteCoordinator != null) {
      builder.setRemoteCoordinatorId(remoteCoordinator.getCoordinatorId());
      builder.setRemoteFollowupId(remoteCoordinator.getFollowupId());
      builder.setRemoteState(remoteCoordinator.getState());
      if (remoteCoordinator.getOriginGameInstanceId() != null) {
        builder.setRemoteOriginGameInstanceId(
            Long.toString(remoteCoordinator.getOriginGameInstanceId()));
      }
      if (remoteCoordinator.getOriginRegionId() != null) {
        builder.setRemoteOriginRegionId(remoteCoordinator.getOriginRegionId());
      }
      builder.setRemoteOriginRegionEpoch(remoteCoordinator.getOriginRegionEpoch());
      if (remoteCoordinator.getTargetGameInstanceId() != null) {
        builder.setRemoteTargetGameInstanceId(
            Long.toString(remoteCoordinator.getTargetGameInstanceId()));
      }
      if (remoteCoordinator.getTargetRegionId() != null) {
        builder.setRemoteTargetRegionId(remoteCoordinator.getTargetRegionId());
      }
      builder.setRemoteTargetRegionEpoch(remoteCoordinator.getTargetRegionEpoch());
      builder.setRemoteOriginDeadlineRegionEpoch(remoteCoordinator.getOriginDeadlineRegionEpoch());
      builder.setRemoteOriginDeadlineTickId(remoteCoordinator.getOriginDeadlineTickId());
      if (remoteCoordinator.getLateResultPolicy() != null) {
        builder.setRemoteLateResultPolicy(remoteCoordinator.getLateResultPolicy());
      }
    }
    if (remoteFollowup != null) {
      if (remoteFollowup.getStatus() != null) {
        builder.setRemoteFollowupStatus(remoteFollowup.getStatus());
      }
      if (remoteFollowup.getPayloadKind() != null) {
        builder.setRemoteFollowupPayloadKind(remoteFollowup.getPayloadKind());
      }
      if (remoteFollowup.getRequestedCommand() != null) {
        builder.setRemoteFollowupRequestedCommand(remoteFollowup.getRequestedCommand());
      }
      if (remoteFollowup.isRequiresSoloTick()) {
        builder.setRemoteFollowupRequiresSoloTick(true);
      }
      if (remoteFollowup.getOriginSourceKind() != null) {
        builder.setRemoteFollowupOriginSourceKind(remoteFollowup.getOriginSourceKind());
      }
      if (remoteFollowup.getOriginSourceState() != null) {
        builder.setRemoteFollowupOriginSourceState(remoteFollowup.getOriginSourceState());
      }
      if (remoteFollowup.getOriginSourceOrdinal() != null) {
        builder.setRemoteFollowupOriginSourceOrdinal(remoteFollowup.getOriginSourceOrdinal());
      }
      if (remoteFollowup.getOriginSourceDueTickId() != null) {
        builder.setRemoteFollowupOriginSourceDueTickId(remoteFollowup.getOriginSourceDueTickId());
      }
      if (remoteFollowup.getOriginSourceDueAtMs() != null) {
        builder.setRemoteFollowupOriginSourceDueAtMs(remoteFollowup.getOriginSourceDueAtMs());
      }
      if (remoteFollowup.getTargetEntityId() != null) {
        builder.setRemoteTargetEntityId(remoteFollowup.getTargetEntityId());
      }
      if (remoteFollowup.getClaimTargetAggregate() != null) {
        builder.setRemoteFollowupClaimTargetAggregate(remoteFollowup.getClaimTargetAggregate());
      }
      if (remoteFollowup.getEffectKey() != null) {
        builder.setRemoteFollowupEffectKey(remoteFollowup.getEffectKey());
      }
      if (remoteFollowup.getFailureCode() != null) {
        builder.setRemoteFollowupFailureCode(remoteFollowup.getFailureCode());
      }
      if (remoteFollowup.getFailureMessage() != null) {
        builder.setRemoteFollowupFailureMessage(remoteFollowup.getFailureMessage());
      }
      if (remoteFollowup.getEventType() != null) {
        builder.setRemoteFollowupEventType(remoteFollowup.getEventType());
      }
      if (remoteFollowup.getEventSchemaVersion() != null) {
        builder.setRemoteFollowupEventSchemaVersion(remoteFollowup.getEventSchemaVersion());
      }
      if (remoteFollowup.getScriptEventId() != null) {
        builder.setRemoteFollowupScriptEventId(remoteFollowup.getScriptEventId());
      }
      if (remoteFollowup.getTriggerMode() != null) {
        builder.setRemoteFollowupTriggerMode(remoteFollowup.getTriggerMode());
      }
    }
    if (latestRemoteResult != null) {
      builder.setRemoteResultOutcome(latestRemoteResult.getOutcome());
      if (latestRemoteResult.getResultPayloadJson() != null) {
        builder.setRemoteResultPayloadJson(latestRemoteResult.getResultPayloadJson());
      }
      if (latestRemoteResult.getObservedAt() != null) {
        builder.setRemoteResultObservedAtMs(latestRemoteResult.getObservedAt().toEpochMilli());
      }
      applyResultSummary(
          builder,
          latestRemoteResult.getResultPayloadJson(),
          latestRemoteResult.getResultCommandId(),
          latestRemoteResult.getResultErrorCode(),
          latestRemoteResult.getResultMessage());
    }
    if (remoteTargetCommand != null && remoteTargetCommand.getCommandId() != null) {
      builder.setRemoteResultCommandId(remoteTargetCommand.getCommandId());
    }
    if (remoteTargetCommand != null && remoteTargetCommand.getExecutionOutcome() != null) {
      builder.setRemoteTargetCommandExecutionOutcome(remoteTargetCommand.getExecutionOutcome());
    }
    if (remoteTargetCommand != null && remoteTargetCommand.getGameplayResult() != null) {
      builder.setRemoteTargetCommandGameplayResult(remoteTargetCommand.getGameplayResult());
    }
    if (command.getScriptPatchVersion() != null && !command.getScriptPatchVersion().isBlank()) {
      builder.setPublication(
          scriptPatchPublicationLink(
              command.getTenantId(),
              command.getScriptPatchVersion(),
              command.getScriptPatchBaseVersionId()));
    }
    if (command.getPluginId() != null
        && !command.getPluginId().isBlank()
        && command.getPluginVersionId() != null
        && !command.getPluginVersionId().isBlank()) {
      builder.setPluginPublication(
          pluginPublicationLink(
              command.getTenantId(), command.getPluginId(), command.getPluginVersionId()));
    }
    return builder.build();
  }

  private Optional<RuntimeRegionStatus> currentRuntimeOwnership(
      long tenantId, long gameInstanceId) {
    if (tenantId <= 0 || gameInstanceId <= 0) {
      return Optional.empty();
    }
    return runtimeRegionStatusRepository.findByTenantIdAndGameInstanceId(tenantId, gameInstanceId);
  }

  private RemoteCommandCoordinator resolveRemoteCoordinator(GameplayCommand command) {
    if (remoteCommandCoordinatorRepository == null) {
      return null;
    }
    Optional<RemoteCommandCoordinator> coordinator;
    if (command.getRemoteCoordinatorId() != null && !command.getRemoteCoordinatorId().isBlank()) {
      coordinator =
          remoteCommandCoordinatorRepository.findByTenantIdAndCoordinatorId(
              command.getTenantId(), command.getRemoteCoordinatorId());
    } else {
      coordinator =
          remoteCommandCoordinatorRepository.findByTenantIdAndOriginGameInstanceIdAndCommandId(
              command.getTenantId(), command.getGameInstanceId(), command.getCommandId());
    }
    return coordinator.filter(candidate -> matchesCommandOrigin(candidate, command)).orElse(null);
  }

  private RemoteFollowup resolveRemoteFollowup(
      GameplayCommand command, RemoteCommandCoordinator remoteCoordinator) {
    if (remoteFollowupRepository == null || remoteCoordinator == null) {
      return null;
    }
    String followupId =
        command.getRemoteFollowupId() != null && !command.getRemoteFollowupId().isBlank()
            ? command.getRemoteFollowupId()
            : remoteCoordinator.getFollowupId();
    if (followupId == null || followupId.isBlank()) {
      return null;
    }
    return remoteFollowupRepository
        .findByTenantIdAndFollowupId(command.getTenantId(), followupId)
        .filter(followup ->
            matchesFollowupCoordinator(followup, remoteCoordinator)
                && Objects.equals(followup.getFollowupId(), followupId))
        .orElse(null);
  }

  private RemoteFollowupResult latestRemoteResult(RemoteCommandCoordinator coordinator) {
    if (remoteFollowupResultRepository == null || coordinator == null) {
      return null;
    }
    return remoteFollowupResultRepository
        .findLatestForCoordinator(coordinator)
        .filter(result -> matchesCoordinatorScope(result, coordinator))
        .orElse(null);
  }

  private GameplayCommand linkedTargetCommand(
      long tenantId,
      Long targetGameInstanceId,
      String targetRegionId,
      Long targetRegionEpoch,
      String followupId) {
    if (gameplayCommandRepository == null
        || followupId == null
        || followupId.isBlank()
        || targetGameInstanceId == null
        || targetRegionId == null
        || targetRegionId.isBlank()
        || targetRegionEpoch == null) {
      return null;
    }
    return gameplayCommandRepository
        .findByTenantIdAndGameInstanceIdAndRegionIdAndRegionEpochAndRemoteFollowupId(
            tenantId, targetGameInstanceId, targetRegionId, targetRegionEpoch, followupId)
        .filter(candidate ->
            matchesTargetScope(
                candidate, tenantId, targetGameInstanceId, targetRegionId, targetRegionEpoch))
        .orElse(null);
  }

  private static boolean matchesTargetScope(
      GameplayCommand candidate,
      long tenantId,
      Long targetGameInstanceId,
      String targetRegionId,
      Long targetRegionEpoch) {
    return Objects.equals(candidate.getTenantId(), tenantId)
        && Objects.equals(candidate.getGameInstanceId(), targetGameInstanceId)
        && Objects.equals(candidate.getRegionId(), targetRegionId)
        && Objects.equals(candidate.getRegionEpoch(), targetRegionEpoch);
  }

  private static boolean matchesCommandOrigin(
      RemoteCommandCoordinator coordinator, GameplayCommand command) {
    return coordinator != null
        && command != null
        && hasCompleteRuntimeScope(
            command.getGameInstanceId(), command.getRegionId(), command.getRegionEpoch())
        && hasCompleteRuntimeScope(
            coordinator.getOriginGameInstanceId(),
            coordinator.getOriginRegionId(),
            coordinator.getOriginRegionEpoch())
        && Objects.equals(coordinator.getTenantId(), command.getTenantId())
        && Objects.equals(coordinator.getCommandId(), command.getCommandId())
        && Objects.equals(coordinator.getOriginGameInstanceId(), command.getGameInstanceId())
        && Objects.equals(coordinator.getOriginRegionId(), command.getRegionId())
        && Objects.equals(coordinator.getOriginRegionEpoch(), command.getRegionEpoch())
        && matchesOptionalIdentity(command.getRemoteCoordinatorId(), coordinator.getCoordinatorId())
        && matchesOptionalIdentity(command.getRemoteFollowupId(), coordinator.getFollowupId());
  }

  private static boolean matchesFollowupCoordinator(
      RemoteFollowup followup, RemoteCommandCoordinator coordinator) {
    return followup != null
        && coordinator != null
        && hasCompleteRuntimeScope(
            followup.getOriginGameInstanceId(),
            followup.getOriginRegionId(),
            followup.getOriginRegionEpoch())
        && hasCompleteRuntimeScope(
            followup.getTargetGameInstanceId(),
            followup.getTargetRegionId(),
            followup.getTargetRegionEpoch())
        && hasCompleteRuntimeScope(
            coordinator.getOriginGameInstanceId(),
            coordinator.getOriginRegionId(),
            coordinator.getOriginRegionEpoch())
        && hasCompleteRuntimeScope(
            coordinator.getTargetGameInstanceId(),
            coordinator.getTargetRegionId(),
            coordinator.getTargetRegionEpoch())
        && Objects.equals(followup.getTenantId(), coordinator.getTenantId())
        && Objects.equals(followup.getFollowupId(), coordinator.getFollowupId())
        && matchesOptionalIdentity(followup.getCommandId(), coordinator.getCommandId())
        && Objects.equals(followup.getOriginGameInstanceId(), coordinator.getOriginGameInstanceId())
        && Objects.equals(followup.getOriginRegionId(), coordinator.getOriginRegionId())
        && Objects.equals(followup.getOriginRegionEpoch(), coordinator.getOriginRegionEpoch())
        && Objects.equals(followup.getTargetGameInstanceId(), coordinator.getTargetGameInstanceId())
        && Objects.equals(followup.getTargetRegionId(), coordinator.getTargetRegionId())
        && Objects.equals(followup.getTargetRegionEpoch(), coordinator.getTargetRegionEpoch());
  }

  private static boolean hasCompleteRuntimeScope(
      Long gameInstanceId, String regionId, Long regionEpoch) {
    return gameInstanceId != null
        && gameInstanceId > 0
        && regionId != null
        && !regionId.isBlank()
        && regionEpoch != null
        && regionEpoch > 0;
  }

  private static boolean matchesOptionalIdentity(String expected, String actual) {
    return expected == null || expected.isBlank() || Objects.equals(expected, actual);
  }

  private static boolean matchesCoordinatorScope(
      RemoteFollowupResult result, RemoteCommandCoordinator coordinator) {
    return result != null
        && coordinator != null
        && hasCompleteRuntimeScope(
            result.getOriginGameInstanceId(),
            result.getOriginRegionId(),
            result.getOriginRegionEpoch())
        && hasCompleteRuntimeScope(
            result.getTargetGameInstanceId(),
            result.getTargetRegionId(),
            result.getTargetRegionEpoch())
        && hasCompleteRuntimeScope(
            coordinator.getOriginGameInstanceId(),
            coordinator.getOriginRegionId(),
            coordinator.getOriginRegionEpoch())
        && hasCompleteRuntimeScope(
            coordinator.getTargetGameInstanceId(),
            coordinator.getTargetRegionId(),
            coordinator.getTargetRegionEpoch())
        && Objects.equals(result.getTenantId(), coordinator.getTenantId())
        && Objects.equals(result.getCoordinatorId(), coordinator.getCoordinatorId())
        && Objects.equals(result.getFollowupId(), coordinator.getFollowupId())
        && Objects.equals(result.getOriginGameInstanceId(), coordinator.getOriginGameInstanceId())
        && Objects.equals(result.getOriginRegionId(), coordinator.getOriginRegionId())
        && result.getOriginRegionEpoch() == coordinator.getOriginRegionEpoch()
        && Objects.equals(result.getTargetGameInstanceId(), coordinator.getTargetGameInstanceId())
        && Objects.equals(result.getTargetRegionId(), coordinator.getTargetRegionId())
        && result.getTargetRegionEpoch() == coordinator.getTargetRegionEpoch();
  }

  private static List<String> distinctNonBlank(List<String> values) {
    LinkedHashSet<String> distinct = new LinkedHashSet<>();
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        distinct.add(value);
      }
    }
    return List.copyOf(distinct);
  }

  private static PlayableStateScope toPlayableStateScopeStatus(String playableStateScope) {
    if (playableStateScope == null || playableStateScope.isBlank()) {
      return PlayableStateScope.PLAYABLE_STATE_SCOPE_UNSPECIFIED;
    }
    return switch (playableStateScope) {
      case "SHARED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
      case "ISOLATED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED;
      default -> PlayableStateScope.PLAYABLE_STATE_SCOPE_UNSPECIFIED;
    };
  }

  private long toEpochMillis(Instant instant) {
    return instant == null ? 0L : instant.toEpochMilli();
  }

  private ScriptPatchPublicationLink scriptPatchPublicationLink(
      long tenantId, String scriptPatchVersion, Long baseVersionId) {
    return ScriptPatchPublicationLinkResolver.resolve(
        gameDesignClient, tenantId, scriptPatchVersion, baseVersionId);
  }

  private PluginPublicationLink pluginPublicationLink(
      long tenantId, String pluginId, String pluginVersionId) {
    String normalizedPluginVersionId = pluginVersionId == null ? "" : pluginVersionId;
    GetPublishedPluginVersionResponse response =
        gameDesignClient == null
            ? GetPublishedPluginVersionResponse.getDefaultInstance()
            : gameDesignClient.getPublishedPluginVersion(
                tenantId, pluginId, normalizedPluginVersionId);
    if (response.hasError() && !response.getError().getCode().isBlank()) {
      return PluginPublicationLink.newBuilder()
          .setPluginVersionId(normalizedPluginVersionId)
          .setPublicationId(0L)
          .setPublicationState(VersionLifecycleState.VERSION_LIFECYCLE_STATE_UNSPECIFIED)
          .setStatusReason("")
          .setLastChangedAtMs(0L)
          .setLookupErrorCode(response.getError().getCode())
          .setLookupErrorMessage(response.getError().getMessage())
          .build();
    }
    return PluginPublicationLink.newBuilder()
        .setPluginVersionId(response.getPluginVersion().getPluginVersionId())
        .setPublicationId(response.getPluginVersion().getPublicationId())
        .setPublicationState(response.getPluginVersion().getPublicationState())
        .setStatusReason(response.getPluginVersion().getStatusReason())
        .setLastChangedAtMs(response.getPluginVersion().getLastChangedAtMs())
        .build();
  }

  private record CurrentRuntimeBoundary(
      long gameInstanceId,
      String regionId,
      long regionEpoch,
      PlayableStateScope playableStateScope,
      boolean singularRoutingAuthority,
      String worldSlug,
      String realmSlug,
      Long pointerVersion) {}
}
