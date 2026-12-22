package net.firedevops.firemud.gamesession.service.impl;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.annotation.Timed;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcAppErrors;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.AdminAuthorizationException;
import net.firedevops.firemud.common.security.AdminRoleGuard;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.data.RunOwnedCanonicalLaunchPreparationOwner;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidence;
import net.firedevops.firemud.gamesession.service.AdmissionPointerVersionMismatchException;
import net.firedevops.firemud.gamesession.service.InitialAdmissionBindHoldBinding;
import net.firedevops.firemud.gamesession.service.InitialAdmissionBindOwnerProof;
import net.firedevops.firemud.gamesession.service.InitialAdmissionBindOwnerProofReader;
import net.firedevops.firemud.gamesession.service.impl.GameSessionAdmissionPointerControlPlaneService.AdmissionPointerMutationPreconditionException;
import net.firedevops.firemud.gamesession.v1.EnqueueAutomationCommandIfAbsentRequest;
import net.firedevops.firemud.gamesession.v1.EnqueueAutomationCommandIfAbsentResponse;
import net.firedevops.firemud.gamesession.v1.ExecutePreparedVersionCutoverRequest;
import net.firedevops.firemud.gamesession.v1.ExecutePreparedVersionCutoverResponse;
import net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc;
import net.firedevops.firemud.gamesession.v1.GetGameInstanceRuntimeStateRequest;
import net.firedevops.firemud.gamesession.v1.GetGameInstanceRuntimeStateResponse;
import net.firedevops.firemud.gamesession.v1.GetGameSessionPinConvergenceRequest;
import net.firedevops.firemud.gamesession.v1.GetGameSessionPinConvergenceResponse;
import net.firedevops.firemud.gamesession.v1.GetGameplayCommandStatusRequest;
import net.firedevops.firemud.gamesession.v1.GetGameplayCommandStatusResponse;
import net.firedevops.firemud.gamesession.v1.GetInitialAdmissionBindProofRequest;
import net.firedevops.firemud.gamesession.v1.GetInitialAdmissionBindProofResponse;
import net.firedevops.firemud.gamesession.v1.GetPinnedScriptPatchVersionRequest;
import net.firedevops.firemud.gamesession.v1.GetPinnedScriptPatchVersionResponse;
import net.firedevops.firemud.gamesession.v1.GetPreparedVersionUpgradeRequest;
import net.firedevops.firemud.gamesession.v1.GetPreparedVersionUpgradeResponse;
import net.firedevops.firemud.gamesession.v1.GetRemoteCommandCoordinatorRequest;
import net.firedevops.firemud.gamesession.v1.GetRemoteCommandCoordinatorResponse;
import net.firedevops.firemud.gamesession.v1.GetRemoteFollowupRequest;
import net.firedevops.firemud.gamesession.v1.GetRemoteFollowupResponse;
import net.firedevops.firemud.gamesession.v1.GetRemoteFollowupResultRequest;
import net.firedevops.firemud.gamesession.v1.GetRemoteFollowupResultResponse;
import net.firedevops.firemud.gamesession.v1.GetRunOwnedFixtureLaunchAssociationRequest;
import net.firedevops.firemud.gamesession.v1.GetRunOwnedFixtureLaunchAssociationResponse;
import net.firedevops.firemud.gamesession.v1.GetRuntimeOwnershipStatusRequest;
import net.firedevops.firemud.gamesession.v1.GetRuntimeOwnershipStatusResponse;
import net.firedevops.firemud.gamesession.v1.InitialAdmissionBindOwnerProofOutcome;
import net.firedevops.firemud.gamesession.v1.ListAdmissionPointerAuditRequest;
import net.firedevops.firemud.gamesession.v1.ListAdmissionPointerAuditResponse;
import net.firedevops.firemud.gamesession.v1.ListAdmissionPointersRequest;
import net.firedevops.firemud.gamesession.v1.ListAdmissionPointersResponse;
import net.firedevops.firemud.gamesession.v1.ListRemoteCommandCoordinatorsRequest;
import net.firedevops.firemud.gamesession.v1.ListRemoteCommandCoordinatorsResponse;
import net.firedevops.firemud.gamesession.v1.ListRemoteFollowupResultsRequest;
import net.firedevops.firemud.gamesession.v1.ListRemoteFollowupResultsResponse;
import net.firedevops.firemud.gamesession.v1.ListRemoteFollowupsRequest;
import net.firedevops.firemud.gamesession.v1.ListRemoteFollowupsResponse;
import net.firedevops.firemud.gamesession.v1.PauseTicksForScopeRequest;
import net.firedevops.firemud.gamesession.v1.PauseTicksForScopeResponse;
import net.firedevops.firemud.gamesession.v1.PrepareVersionUpgradeRequest;
import net.firedevops.firemud.gamesession.v1.PrepareVersionUpgradeResponse;
import net.firedevops.firemud.gamesession.v1.PurgeQueuedTickCommandsForPluginVersionRequest;
import net.firedevops.firemud.gamesession.v1.PurgeQueuedTickCommandsForPluginVersionResponse;
import net.firedevops.firemud.gamesession.v1.PurgeQueuedTickCommandsForScriptPatchRequest;
import net.firedevops.firemud.gamesession.v1.PurgeQueuedTickCommandsForScriptPatchResponse;
import net.firedevops.firemud.gamesession.v1.ResumeTicksForScopeRequest;
import net.firedevops.firemud.gamesession.v1.ResumeTicksForScopeResponse;
import net.firedevops.firemud.gamesession.v1.RollbackScriptPatchVersionRequest;
import net.firedevops.firemud.gamesession.v1.RollbackScriptPatchVersionResponse;
import net.firedevops.firemud.gamesession.v1.RuntimeOwnershipStatus;
import net.firedevops.firemud.gamesession.v1.ScheduleRemoteFollowupRequest;
import net.firedevops.firemud.gamesession.v1.ScheduleRemoteFollowupResponse;
import net.firedevops.firemud.gamesession.v1.SetAdmissionPointerRequest;
import net.firedevops.firemud.gamesession.v1.SetAdmissionPointerResponse;
import net.firedevops.firemud.gamesession.v1.SetPinnedScriptPatchVersionRequest;
import net.firedevops.firemud.gamesession.v1.SetPinnedScriptPatchVersionResponse;
import net.firedevops.firemud.gamesession.v1.ValidateBuiltInCommandAliasRequest;
import net.firedevops.firemud.gamesession.v1.ValidateBuiltInCommandAliasResponse;
import net.firedevops.firemud.gamesession.v1.ValidateInstanceCutoverCompatibilityRequest;
import net.firedevops.firemud.gamesession.v1.ValidateInstanceCutoverCompatibilityResponse;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.grpc.server.service.GrpcService;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@GrpcService
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification =
        "Injected repository/services and config properties are internal Spring collaborators")
public final class GameSessionControlPlaneGrpcService
    extends GameSessionControlPlaneServiceGrpc.GameSessionControlPlaneServiceImplBase {
  private static final String AUTOMATION_SCRIPTING_SERVICE = "automation-scripting-service";
  private static final String AUTOMATION_ADMISSION_RECEIVER_FENCE_UNAVAILABLE =
      "automation_admission_receiver_fence_unavailable";
  private static final Logger logger =
      LoggerFactory.getLogger(GameSessionControlPlaneGrpcService.class);
  private final GameSessionCommandControlPlaneService commandControlPlaneService;
  private final GameSessionRemoteControlPlaneService remoteControlPlaneService;
  private final GameSessionRuntimeControlPlaneReadService runtimeControlPlaneReadService;
  private final GameSessionAdmissionPointerControlPlaneService admissionPointerControlPlaneService;
  private final GameSessionOperatorControlPlaneService operatorControlPlaneService;
  private final GameSessionVersionUpgradeControlPlaneService versionUpgradeControlPlaneService;
  private final MeterRegistry meterRegistry;
  private InitialAdmissionBindOwnerProofReader initialAdmissionBindOwnerProofReader;
  private InitialAdmissionBindOwnerReadWorkloadGuard initialAdmissionBindOwnerReadWorkloadGuard;
  private RunOwnedCanonicalLaunchPreparationOwner runOwnedLaunchPreparationOwner;
  private String fixtureReadWorkloadNamespace;
  private boolean fixtureLaunchReadEnabled;

  private static final Pattern SHA_256 = Pattern.compile("[0-9a-f]{64}");

  @Value("${game.tick-duration-ms:1000}")
  private long tickDurationMs = 1000L;

  @Autowired
  public GameSessionControlPlaneGrpcService(
      GameSessionCommandControlPlaneService commandControlPlaneService,
      GameSessionRemoteControlPlaneService remoteControlPlaneService,
      GameSessionRuntimeControlPlaneReadService runtimeControlPlaneReadService,
      GameSessionAdmissionPointerControlPlaneService admissionPointerControlPlaneService,
      GameSessionOperatorControlPlaneService operatorControlPlaneService,
      GameSessionVersionUpgradeControlPlaneService versionUpgradeControlPlaneService,
      MeterRegistry meterRegistry) {
    this.commandControlPlaneService = commandControlPlaneService;
    this.remoteControlPlaneService = remoteControlPlaneService;
    this.runtimeControlPlaneReadService = runtimeControlPlaneReadService;
    this.admissionPointerControlPlaneService = admissionPointerControlPlaneService;
    this.operatorControlPlaneService = operatorControlPlaneService;
    this.versionUpgradeControlPlaneService = versionUpgradeControlPlaneService;
    this.meterRegistry = meterRegistry;
  }

  @Autowired
  public void configureInitialAdmissionBindOwnerReadBoundary(
      InitialAdmissionBindOwnerProofReader proofReader,
      @Value("${firemud.grpc.workload-namespace:}") String workloadNamespace) {
    this.initialAdmissionBindOwnerProofReader = proofReader;
    this.initialAdmissionBindOwnerReadWorkloadGuard =
        new InitialAdmissionBindOwnerReadWorkloadGuard(workloadNamespace);
  }

  @Autowired(required = false)
  public void configureRunOwnedFixtureLaunchAssociationReadBoundary(
      RunOwnedCanonicalLaunchPreparationOwner fixtureOwner,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:false}") boolean fixtureEnabled,
      @Value("${firemud.grpc.workload-namespace:}") String workloadNamespace) {
    this.runOwnedLaunchPreparationOwner = fixtureOwner;
    this.fixtureLaunchReadEnabled = fixtureEnabled;
    this.fixtureReadWorkloadNamespace = workloadNamespace;
  }

  private long parseTenantId(String tenantId) {
    return ControlPlaneRequestParser.parsePositiveLong(tenantId, "tenant_id");
  }

  private long requireTenantAccess(String tenantId) {
    long parsedTenantId = parseTenantId(tenantId);
    if (!SessionContext.hasTenantAccess(parsedTenantId)) {
      throw new AdminAuthorizationException("Tenant access required");
    }
    return parsedTenantId;
  }

  private long parseGameInstanceId(String gameInstanceId) {
    return ControlPlaneRequestParser.parsePositiveLong(gameInstanceId, "game_instance_id");
  }

  private void requireAdminRole() {
    AdminRoleGuard.requireAdminRole();
  }

  private static void requireAutomationScriptingInternalService(String operation) {
    if (!SessionContext.isInternalService()
        || !AUTOMATION_SCRIPTING_SERVICE.equals(SessionContext.getServiceName())) {
      throw new AdminAuthorizationException(
          operation + " requires automation-scripting-service as an internal service caller");
    }
  }

  private ErrorDetail authorizationError(String operation, AdminAuthorizationException ex) {
    return GrpcAppErrors.error(
        meterRegistry, logger, operation, "PERMISSION_DENIED", ex.getMessage());
  }

  private ErrorDetail invalidArgumentError(String operation, IllegalArgumentException ex) {
    return GrpcAppErrors.error(
        meterRegistry, logger, operation, "INVALID_ARGUMENT", ex.getMessage());
  }

  private ErrorDetail notFoundError(String operation, RuntimeException ex) {
    return GrpcAppErrors.error(meterRegistry, logger, operation, "NOT_FOUND", ex.getMessage());
  }

  private ErrorDetail automationAdmissionReceiverFenceUnavailable(String operation) {
    return GrpcAppErrors.error(
        meterRegistry,
        logger,
        operation,
        "FAILED_PRECONDITION",
        AUTOMATION_ADMISSION_RECEIVER_FENCE_UNAVAILABLE);
  }

  private ErrorDetail admissionPointerAuthorityUnavailableError(String operation) {
    return authorityUnavailableError(operation, "Admission pointer authority unavailable");
  }

  private ErrorDetail authorityUnavailableError(String operation, String message) {
    return GrpcAppErrors.error(meterRegistry, logger, operation, "AUTHORITY_UNAVAILABLE", message);
  }

  private static boolean isPersistenceAvailabilityFailure(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < 32; depth++) {
      if (cause instanceof DataAccessResourceFailureException
          || cause instanceof QueryTimeoutException
          || cause instanceof TransientDataAccessResourceException
          || cause instanceof SQLNonTransientConnectionException
          || cause instanceof SQLRecoverableException
          || cause instanceof SQLTimeoutException
          || cause instanceof SQLTransientConnectionException) {
        return true;
      }
      if (cause instanceof SQLException sqlException) {
        String sqlState = sqlException.getSQLState();
        if (sqlState != null
            && (sqlState.startsWith("08")
                || "57014".equals(sqlState)
                || "HYT00".equals(sqlState)
                || "HYT01".equals(sqlState)
                || "57P01".equals(sqlState)
                || "57P02".equals(sqlState)
                || "57P03".equals(sqlState))) {
          return true;
        }
      }
      Throwable next = cause.getCause();
      if (next == cause) {
        break;
      }
      cause = next;
    }
    return false;
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getInitialAdmissionBindProof")
  public void getInitialAdmissionBindProof(
      GetInitialAdmissionBindProofRequest request,
      StreamObserver<GetInitialAdmissionBindProofResponse> responseObserver) {
    GetInitialAdmissionBindProofResponse.Builder response =
        request == null
            ? GetInitialAdmissionBindProofResponse.newBuilder()
            : echoInitialAdmissionBindTuple(request);
    try {
      if (request == null) {
        throw new IllegalArgumentException("request is required");
      }
      if (initialAdmissionBindOwnerProofReader == null
          || initialAdmissionBindOwnerReadWorkloadGuard == null) {
        throw new AdminAuthorizationException(
            "Initial admission owner proof boundary is not configured");
      }
      initialAdmissionBindOwnerReadWorkloadGuard.requireWorldManagementOwnerReadCaller();
      InitialAdmissionBindHoldBinding binding = parseInitialAdmissionBindTuple(request);
      InitialAdmissionBindOwnerProof proof = initialAdmissionBindOwnerProofReader.read(binding);
      if (proof == null) {
        throw new IllegalStateException("Initial admission owner proof read returned no result");
      }
      if (!matchesExactInitialAdmissionBindTuple(binding, proof)) {
        throw new IllegalStateException(
            "Initial admission owner proof did not match the requested hold tuple");
      }
      response
          .setOutcome(toWireOutcome(proof.outcome()))
          .setOwnerProofId(nullToEmpty(proof.ownerProofId()))
          .setPointerAuditId(nullToEmpty(proof.pointerAuditId()))
          .setPointerVersion(proof.pointerVersion())
          .setPointerAuditRequestDigest(nullToEmpty(proof.pointerAuditRequestDigest()))
          .setFutureCommitPrevented(proof.futureCommitPrevented());
    } catch (AdminAuthorizationException exception) {
      response.setError(authorizationError("GetInitialAdmissionBindProof", exception));
    } catch (IllegalArgumentException exception) {
      response.setError(invalidArgumentError("GetInitialAdmissionBindProof", exception));
    } catch (Exception exception) {
      logger.error("GetInitialAdmissionBindProof failed", exception);
      response.setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"));
    }
    responseObserver.onNext(response.build());
    responseObserver.onCompleted();
  }

  /**
   * Fixed, default-off read of the exact verified fixture source and its immutable GS owner row.
   */
  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getRunOwnedFixtureLaunchAssociation")
  public void getRunOwnedFixtureLaunchAssociation(
      GetRunOwnedFixtureLaunchAssociationRequest request,
      StreamObserver<GetRunOwnedFixtureLaunchAssociationResponse> responseObserver) {
    Objects.requireNonNull(responseObserver, "responseObserver");
    try {
      requireWorldFixtureLaunchAssociationReadCaller();
      if (!fixtureLaunchReadEnabled || runOwnedLaunchPreparationOwner == null) {
        throw new IllegalStateException("Fixed fixture owner read is disabled");
      }
      if (TransactionSynchronizationManager.isActualTransactionActive()
          || TransactionSynchronizationManager.isSynchronizationActive()) {
        throw new IllegalStateException(
            "Fixture launch owner read cannot run inside an ambient transaction");
      }
      if (request == null) {
        responseObserver.onError(
            Status.INVALID_ARGUMENT
                .withDescription("Fixture launch owner selector is invalid")
                .asRuntimeException());
        return;
      }

      // Authentication and the fixed default-off boundary precede strict wire decoding.
      RunOwnedInitialAdmissionLaunchEvidence evidence =
          runOwnedLaunchPreparationOwner.loadFixedVerifiedEvidenceForWorldPeer();
      CanonicalGameInstanceLaunchAssociationReadEvidence.FixtureRequest selector;
      try {
        selector = CanonicalGameInstanceLaunchAssociationReadGrpcCodec.fromFixtureRequest(request);
      } catch (IllegalArgumentException malformedSelector) {
        responseObserver.onError(
            Status.INVALID_ARGUMENT
                .withDescription("Fixture launch owner selector is invalid")
                .asRuntimeException());
        return;
      }
      if (!fixtureReadWorkloadNamespace.equals(selector.targetNamespace())
          || !evidence.sourceEvidence().targetNamespace().equals(selector.targetNamespace())
          || !evidence
              .fixtureCapability()
              .operationId()
              .equals(selector.fixtureOperationId().toString())
          || !evidence
              .fixturePolicySeal()
              .evidenceDigest()
              .equals(selector.expectedFixturePolicyEvidenceDigest())) {
        responseObserver.onError(
            Status.INVALID_ARGUMENT
                .withDescription("Fixture launch owner selector is invalid")
                .asRuntimeException());
        return;
      }

      var launch = runOwnedLaunchPreparationOwner.readFixedFixtureLaunch(evidence);
      var catalog = launch.catalog().snapshot();
      var result =
          new CanonicalGameInstanceLaunchAssociationReadEvidence.FixtureResult(
              selector,
              launch.catalog().association().gameSessionTenantId(),
              launch.gameInstanceId(),
              catalog.tenantId(),
              launch.gameInstanceUuid(),
              UUID.fromString(evidence.publishedReleaseBundle().getCanonicalVersionId()),
              catalog.realmId(),
              catalog.playableStateNamespaceId(),
              catalog.catalogRevision(),
              launch.status(),
              launch.rowVersion(),
              evidence.fixturePolicyRequestBytes(),
              evidence.fixturePolicySeal());
      responseObserver.onNext(
          CanonicalGameInstanceLaunchAssociationReadGrpcCodec.toFixtureResponse(result));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException unauthorized) {
      responseObserver.onError(
          Status.PERMISSION_DENIED
              .withDescription("Fixture launch owner read is not authorized")
              .asRuntimeException());
    } catch (IllegalArgumentException invalidOwnerState) {
      logger.warn("GetRunOwnedFixtureLaunchAssociation rejected; category=INVALID_OWNER_STATE");
      responseObserver.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Exact fixed fixture launch owner read is unavailable")
              .asRuntimeException());
    } catch (IllegalStateException unavailable) {
      logger.warn("GetRunOwnedFixtureLaunchAssociation rejected; category=OWNER_READ_UNAVAILABLE");
      responseObserver.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Exact fixed fixture launch owner read is unavailable")
              .asRuntimeException());
    } catch (RuntimeException failure) {
      if (isPersistenceAvailabilityFailure(failure)) {
        responseObserver.onError(
            Status.UNAVAILABLE
                .withDescription("Fixture launch owner storage is temporarily unavailable")
                .asRuntimeException());
        return;
      }
      logger.error("GetRunOwnedFixtureLaunchAssociation failed", failure);
      responseObserver.onError(
          Status.INTERNAL.withDescription("Fixture launch owner read failed").asRuntimeException());
    }
  }

  private void requireWorldFixtureLaunchAssociationReadCaller() {
    GrpcPeerIdentity peerIdentity = GrpcPeerIdentity.current();
    if (!GameSessionControlPlaneServiceGrpc.getGetRunOwnedFixtureLaunchAssociationMethod()
            .getFullMethodName()
            .equals(
                "game_session.v1.GameSessionControlPlaneService/GetRunOwnedFixtureLaunchAssociation")
        || fixtureReadWorkloadNamespace == null
        || !GrpcPeerIdentity.isValidNamespace(fixtureReadWorkloadNamespace)
        || peerIdentity == null
        || !"world-management-service".equals(peerIdentity.service())
        || !fixtureReadWorkloadNamespace.equals(peerIdentity.namespace())
        || !("spiffe://firemud/ns/" + fixtureReadWorkloadNamespace + "/sa/world-management-service")
            .equals(peerIdentity.uri())
        || SessionContext.hasAuthenticatedCallerContext()) {
      throw new AdminAuthorizationException(
          "Fixture launch read requires the exact authenticated World Management workload peer");
    }
  }

  private GetInitialAdmissionBindProofResponse.Builder echoInitialAdmissionBindTuple(
      GetInitialAdmissionBindProofRequest request) {
    return GetInitialAdmissionBindProofResponse.newBuilder()
        .setHoldId(request.getHoldId())
        .setHoldFence(request.getHoldFence())
        .setTenantId(request.getTenantId())
        .setRealmUuid(request.getRealmUuid())
        .setPlayableStateNamespaceUuid(request.getPlayableStateNamespaceUuid())
        .setPlayableStateScopeValue(request.getPlayableStateScopeValue())
        .setGameInstanceId(request.getGameInstanceId())
        .setVersionId(request.getVersionId())
        .setActiveLifecycleEpoch(request.getActiveLifecycleEpoch())
        .setInitialAdmissionRequestId(request.getInitialAdmissionRequestId())
        .setRequestDigest(request.getRequestDigest())
        .setExpectedNoPriorPointer(request.getExpectedNoPriorPointer())
        .setExpectedCatalogRevision(request.getExpectedCatalogRevision());
  }

  private InitialAdmissionBindHoldBinding parseInitialAdmissionBindTuple(
      GetInitialAdmissionBindProofRequest request) {
    if (request == null) {
      throw new IllegalArgumentException("request is required");
    }
    String scope =
        switch (request.getPlayableStateScope()) {
          case PLAYABLE_STATE_SCOPE_SHARED -> "SHARED";
          case PLAYABLE_STATE_SCOPE_ISOLATED -> "ISOLATED";
          case PLAYABLE_STATE_SCOPE_UNSPECIFIED, UNRECOGNIZED ->
              throw new IllegalArgumentException("playable_state_scope is unsupported");
        };
    if (request.getInitialAdmissionRequestId().isBlank()
        || request.getInitialAdmissionRequestId().length() > 128) {
      throw new IllegalArgumentException("initial_admission_request_id is invalid");
    }
    if (!SHA_256.matcher(request.getRequestDigest()).matches()) {
      throw new IllegalArgumentException("request_digest must be lowercase SHA-256 hex");
    }
    if (!request.getExpectedNoPriorPointer()) {
      throw new IllegalArgumentException("expected_no_prior_pointer must be true");
    }
    return new InitialAdmissionBindHoldBinding(
        requireCanonicalUuid(request.getHoldId(), "hold_id"),
        requireCanonicalUuid(request.getHoldFence(), "hold_fence"),
        ControlPlaneRequestParser.parsePositiveLong(request.getTenantId(), "tenant_id"),
        requireCanonicalUuid(request.getRealmUuid(), "realm_uuid"),
        requireCanonicalUuid(
            request.getPlayableStateNamespaceUuid(), "playable_state_namespace_uuid"),
        scope,
        ControlPlaneRequestParser.parsePositiveLong(
            request.getGameInstanceId(), "game_instance_id"),
        ControlPlaneRequestParser.parsePositiveLong(request.getVersionId(), "version_id"),
        ControlPlaneRequestParser.requirePositive(
            request.getActiveLifecycleEpoch(), "active_lifecycle_epoch"),
        request.getInitialAdmissionRequestId(),
        request.getRequestDigest(),
        true,
        ControlPlaneRequestParser.requirePositive(
            request.getExpectedCatalogRevision(), "expected_catalog_revision"));
  }

  private boolean matchesExactInitialAdmissionBindTuple(
      InitialAdmissionBindHoldBinding binding, InitialAdmissionBindOwnerProof proof) {
    return Objects.equals(binding.holdId(), proof.holdId())
        && Objects.equals(binding.holdFence(), proof.holdFence())
        && binding.tenantId() == proof.tenantId()
        && Objects.equals(binding.realmUuid(), proof.realmUuid())
        && Objects.equals(binding.playableStateNamespaceUuid(), proof.playableStateNamespaceUuid())
        && Objects.equals(binding.playableStateScope(), proof.playableStateScope())
        && binding.gameInstanceId() == proof.gameInstanceId()
        && binding.versionId() == proof.versionId()
        && binding.activeLifecycleEpoch() == proof.activeLifecycleEpoch()
        && Objects.equals(binding.initialAdmissionRequestId(), proof.initialAdmissionRequestId())
        && Objects.equals(binding.requestDigest(), proof.requestDigest())
        && binding.expectedNoPriorPointer() == proof.expectedNoPriorPointer()
        && binding.expectedCatalogRevision() == proof.expectedCatalogRevision();
  }

  private String requireCanonicalUuid(String value, String fieldName) {
    try {
      if (value == null || !UUID.fromString(value).toString().equals(value)) {
        throw new IllegalArgumentException(fieldName + " must be a canonical UUID");
      }
      return value;
    } catch (IllegalArgumentException exception) {
      throw new IllegalArgumentException(fieldName + " must be a canonical UUID", exception);
    }
  }

  private InitialAdmissionBindOwnerProofOutcome toWireOutcome(
      InitialAdmissionBindOwnerProof.Outcome outcome) {
    if (outcome == null) {
      return InitialAdmissionBindOwnerProofOutcome.INITIAL_ADMISSION_BIND_OWNER_PROOF_OUTCOME_ERROR;
    }
    return switch (outcome) {
      case COMMITTED ->
          InitialAdmissionBindOwnerProofOutcome
              .INITIAL_ADMISSION_BIND_OWNER_PROOF_OUTCOME_COMMITTED;
      case ABORTED ->
          InitialAdmissionBindOwnerProofOutcome.INITIAL_ADMISSION_BIND_OWNER_PROOF_OUTCOME_ABORTED;
      case NOT_FOUND ->
          InitialAdmissionBindOwnerProofOutcome
              .INITIAL_ADMISSION_BIND_OWNER_PROOF_OUTCOME_NOT_FOUND;
      case PENDING ->
          InitialAdmissionBindOwnerProofOutcome.INITIAL_ADMISSION_BIND_OWNER_PROOF_OUTCOME_PENDING;
      case UNAVAILABLE ->
          InitialAdmissionBindOwnerProofOutcome
              .INITIAL_ADMISSION_BIND_OWNER_PROOF_OUTCOME_UNAVAILABLE;
      case ERROR ->
          InitialAdmissionBindOwnerProofOutcome.INITIAL_ADMISSION_BIND_OWNER_PROOF_OUTCOME_ERROR;
    };
  }

  private String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.listAdmissionPointers")
  public void listAdmissionPointers(
      ListAdmissionPointersRequest request,
      StreamObserver<ListAdmissionPointersResponse> responseObserver) {
    try {
      List<Long> tenantIds = validateAdmissionPointerListScope(request.getTenantIdsList());
      responseObserver.onNext(admissionPointerControlPlaneService.listAdmissionPointers(tenantIds));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      ListAdmissionPointersResponse response =
          ListAdmissionPointersResponse.newBuilder()
              .setError(authorizationError("ListAdmissionPointers", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      ListAdmissionPointersResponse response =
          ListAdmissionPointersResponse.newBuilder()
              .setError(invalidArgumentError("ListAdmissionPointers", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdmissionPointerAuditUnavailableException ex) {
      logger.warn("ListAdmissionPointers authority unavailable", ex);
      ListAdmissionPointersResponse response =
          ListAdmissionPointersResponse.newBuilder()
              .setError(admissionPointerAuthorityUnavailableError("ListAdmissionPointers"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      if (isPersistenceAvailabilityFailure(ex)) {
        logger.warn("ListAdmissionPointers persistence unavailable", ex);
        ListAdmissionPointersResponse response =
            ListAdmissionPointersResponse.newBuilder()
                .setError(admissionPointerAuthorityUnavailableError("ListAdmissionPointers"))
                .build();
        responseObserver.onNext(response);
        responseObserver.onCompleted();
        return;
      }
      logger.error("ListAdmissionPointers failed", ex);
      ListAdmissionPointersResponse response =
          ListAdmissionPointersResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  private List<Long> validateAdmissionPointerListScope(List<String> tenantIds) {
    if (tenantIds.isEmpty()) {
      requireAdminRole();
      return List.of();
    }

    List<Long> validatedTenantIds =
        tenantIds.stream()
            .map(tenantId -> ControlPlaneRequestParser.parsePositiveLong(tenantId, "tenant_ids"))
            .distinct()
            .toList();
    for (long tenantId : validatedTenantIds) {
      if (!SessionContext.hasTenantAccess(tenantId)) {
        throw new AdminAuthorizationException("Tenant access required for admission pointer list");
      }
    }
    return validatedTenantIds;
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.listAdmissionPointerAudit")
  public void listAdmissionPointerAudit(
      ListAdmissionPointerAuditRequest request,
      StreamObserver<ListAdmissionPointerAuditResponse> responseObserver) {
    try {
      requireTenantAccess(request.getTenantId());
      responseObserver.onNext(
          admissionPointerControlPlaneService.listAdmissionPointerAudit(request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      ListAdmissionPointerAuditResponse response =
          ListAdmissionPointerAuditResponse.newBuilder()
              .setError(authorizationError("ListAdmissionPointerAudit", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      ListAdmissionPointerAuditResponse response =
          ListAdmissionPointerAuditResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(
                      meterRegistry,
                      logger,
                      "ListAdmissionPointerAudit",
                      "INVALID_ARGUMENT",
                      ex.getMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      if (isPersistenceAvailabilityFailure(ex)) {
        logger.warn("ListAdmissionPointerAudit persistence unavailable", ex);
        ListAdmissionPointerAuditResponse response =
            ListAdmissionPointerAuditResponse.newBuilder()
                .setError(admissionPointerAuthorityUnavailableError("ListAdmissionPointerAudit"))
                .build();
        responseObserver.onNext(response);
        responseObserver.onCompleted();
        return;
      }
      logger.error("ListAdmissionPointerAudit failed", ex);
      ListAdmissionPointerAuditResponse response =
          ListAdmissionPointerAuditResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getGameplayCommandStatus")
  public void getGameplayCommandStatus(
      GetGameplayCommandStatusRequest request,
      StreamObserver<GetGameplayCommandStatusResponse> responseObserver) {
    try {
      requireAdminRole();
      GetGameplayCommandStatusResponse response =
          commandControlPlaneService.getGameplayCommandStatus(request);
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      GetGameplayCommandStatusResponse response =
          GetGameplayCommandStatusResponse.newBuilder()
              .setError(authorizationError("GetGameplayCommandStatus", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      GetGameplayCommandStatusResponse response =
          GetGameplayCommandStatusResponse.newBuilder()
              .setError(invalidArgumentError("GetGameplayCommandStatus", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("GetGameplayCommandStatus failed", ex);
      GetGameplayCommandStatusResponse response =
          GetGameplayCommandStatusResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getRuntimeOwnershipStatus")
  public void getRuntimeOwnershipStatus(
      GetRuntimeOwnershipStatusRequest request,
      StreamObserver<GetRuntimeOwnershipStatusResponse> responseObserver) {
    try {
      requireAdminRole();
      long tenantId = parseTenantId(request.getTenantId());
      RuntimeOwnershipStatus status =
          runtimeControlPlaneReadService.getRuntimeOwnershipStatus(
              tenantId, request, tickDurationMs);
      GetRuntimeOwnershipStatusResponse response =
          GetRuntimeOwnershipStatusResponse.newBuilder().setOwnership(status).build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      GetRuntimeOwnershipStatusResponse response =
          GetRuntimeOwnershipStatusResponse.newBuilder()
              .setError(authorizationError("GetRuntimeOwnershipStatus", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      GetRuntimeOwnershipStatusResponse response =
          GetRuntimeOwnershipStatusResponse.newBuilder()
              .setError(invalidArgumentError("GetRuntimeOwnershipStatus", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("GetRuntimeOwnershipStatus failed", ex);
      GetRuntimeOwnershipStatusResponse response =
          GetRuntimeOwnershipStatusResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getRemoteCommandCoordinator")
  public void getRemoteCommandCoordinator(
      GetRemoteCommandCoordinatorRequest request,
      StreamObserver<GetRemoteCommandCoordinatorResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          remoteControlPlaneService.getRemoteCommandCoordinator(
              parseTenantId(request.getTenantId()), request.getCoordinatorId()));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      responseObserver.onNext(
          GetRemoteCommandCoordinatorResponse.newBuilder()
              .setError(authorizationError("GetRemoteCommandCoordinator", ex))
              .build());
      responseObserver.onCompleted();
    } catch (GameSessionRemoteControlPlaneService.NotFoundException ex) {
      responseObserver.onNext(
          GetRemoteCommandCoordinatorResponse.newBuilder()
              .setError(notFoundError("GetRemoteCommandCoordinator", ex))
              .build());
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      responseObserver.onNext(
          GetRemoteCommandCoordinatorResponse.newBuilder()
              .setError(invalidArgumentError("GetRemoteCommandCoordinator", ex))
              .build());
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("GetRemoteCommandCoordinator failed", ex);
      responseObserver.onNext(
          GetRemoteCommandCoordinatorResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build());
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getRemoteFollowup")
  public void getRemoteFollowup(
      GetRemoteFollowupRequest request,
      StreamObserver<GetRemoteFollowupResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          remoteControlPlaneService.getRemoteFollowup(
              parseTenantId(request.getTenantId()), request.getFollowupId()));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      responseObserver.onNext(
          GetRemoteFollowupResponse.newBuilder()
              .setError(authorizationError("GetRemoteFollowup", ex))
              .build());
      responseObserver.onCompleted();
    } catch (GameSessionRemoteControlPlaneService.NotFoundException ex) {
      responseObserver.onNext(
          GetRemoteFollowupResponse.newBuilder()
              .setError(notFoundError("GetRemoteFollowup", ex))
              .build());
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      responseObserver.onNext(
          GetRemoteFollowupResponse.newBuilder()
              .setError(invalidArgumentError("GetRemoteFollowup", ex))
              .build());
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("GetRemoteFollowup failed", ex);
      responseObserver.onNext(
          GetRemoteFollowupResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build());
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getRemoteFollowupResult")
  public void getRemoteFollowupResult(
      GetRemoteFollowupResultRequest request,
      StreamObserver<GetRemoteFollowupResultResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          remoteControlPlaneService.getRemoteFollowupResult(
              parseTenantId(request.getTenantId()), request.getResultId()));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      responseObserver.onNext(
          GetRemoteFollowupResultResponse.newBuilder()
              .setError(authorizationError("GetRemoteFollowupResult", ex))
              .build());
      responseObserver.onCompleted();
    } catch (GameSessionRemoteControlPlaneService.NotFoundException ex) {
      responseObserver.onNext(
          GetRemoteFollowupResultResponse.newBuilder()
              .setError(notFoundError("GetRemoteFollowupResult", ex))
              .build());
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      responseObserver.onNext(
          GetRemoteFollowupResultResponse.newBuilder()
              .setError(invalidArgumentError("GetRemoteFollowupResult", ex))
              .build());
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("GetRemoteFollowupResult failed", ex);
      responseObserver.onNext(
          GetRemoteFollowupResultResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build());
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.listRemoteCommandCoordinators")
  public void listRemoteCommandCoordinators(
      ListRemoteCommandCoordinatorsRequest request,
      StreamObserver<ListRemoteCommandCoordinatorsResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          remoteControlPlaneService.listRemoteCommandCoordinators(
              parseTenantId(request.getTenantId()), request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      responseObserver.onNext(
          ListRemoteCommandCoordinatorsResponse.newBuilder()
              .setError(authorizationError("ListRemoteCommandCoordinators", ex))
              .build());
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      responseObserver.onNext(
          ListRemoteCommandCoordinatorsResponse.newBuilder()
              .setError(invalidArgumentError("ListRemoteCommandCoordinators", ex))
              .build());
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ListRemoteCommandCoordinators failed", ex);
      responseObserver.onNext(
          ListRemoteCommandCoordinatorsResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build());
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.scheduleRemoteFollowup")
  public void scheduleRemoteFollowup(
      ScheduleRemoteFollowupRequest request,
      StreamObserver<ScheduleRemoteFollowupResponse> responseObserver) {
    try {
      requireAutomationScriptingInternalService("ScheduleRemoteFollowup");
      responseObserver.onNext(
          ScheduleRemoteFollowupResponse.newBuilder()
              .setError(automationAdmissionReceiverFenceUnavailable("ScheduleRemoteFollowup"))
              .build());
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      responseObserver.onNext(
          ScheduleRemoteFollowupResponse.newBuilder()
              .setError(authorizationError("ScheduleRemoteFollowup", ex))
              .build());
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      responseObserver.onNext(
          ScheduleRemoteFollowupResponse.newBuilder()
              .setError(invalidArgumentError("ScheduleRemoteFollowup", ex))
              .build());
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ScheduleRemoteFollowup failed", ex);
      responseObserver.onNext(
          ScheduleRemoteFollowupResponse.newBuilder()
              .setError(GrpcAppErrors.internal(meterRegistry, logger, "ScheduleRemoteFollowup", ex))
              .build());
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.listRemoteFollowups")
  public void listRemoteFollowups(
      ListRemoteFollowupsRequest request,
      StreamObserver<ListRemoteFollowupsResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          remoteControlPlaneService.listRemoteFollowups(
              parseTenantId(request.getTenantId()), request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      responseObserver.onNext(
          ListRemoteFollowupsResponse.newBuilder()
              .setError(authorizationError("ListRemoteFollowups", ex))
              .build());
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      responseObserver.onNext(
          ListRemoteFollowupsResponse.newBuilder()
              .setError(invalidArgumentError("ListRemoteFollowups", ex))
              .build());
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ListRemoteFollowups failed", ex);
      responseObserver.onNext(
          ListRemoteFollowupsResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build());
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.listRemoteFollowupResults")
  public void listRemoteFollowupResults(
      ListRemoteFollowupResultsRequest request,
      StreamObserver<ListRemoteFollowupResultsResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          remoteControlPlaneService.listRemoteFollowupResults(
              parseTenantId(request.getTenantId()), request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      responseObserver.onNext(
          ListRemoteFollowupResultsResponse.newBuilder()
              .setError(authorizationError("ListRemoteFollowupResults", ex))
              .build());
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      responseObserver.onNext(
          ListRemoteFollowupResultsResponse.newBuilder()
              .setError(invalidArgumentError("ListRemoteFollowupResults", ex))
              .build());
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ListRemoteFollowupResults failed", ex);
      responseObserver.onNext(
          ListRemoteFollowupResultsResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build());
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.setAdmissionPointer")
  public void setAdmissionPointer(
      SetAdmissionPointerRequest request,
      StreamObserver<SetAdmissionPointerResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          admissionPointerControlPlaneService.setAdmissionPointer(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getGameInstanceId()),
              request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      SetAdmissionPointerResponse response =
          SetAdmissionPointerResponse.newBuilder()
              .setError(authorizationError("SetAdmissionPointer", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      SetAdmissionPointerResponse response =
          SetAdmissionPointerResponse.newBuilder()
              .setError(invalidArgumentError("SetAdmissionPointer", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (CutoverPreparationValidationException ex) {
      SetAdmissionPointerResponse response =
          SetAdmissionPointerResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(
                      meterRegistry, "CUTOVER_PREPARATION_INVALID", ex.getMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdmissionPointerMutationPreconditionException ex) {
      SetAdmissionPointerResponse response =
          SetAdmissionPointerResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "FAILED_PRECONDITION", ex.getMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdmissionPointerVersionMismatchException ex) {
      SetAdmissionPointerResponse response =
          SetAdmissionPointerResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(meterRegistry, "POINTER_VERSION_MISMATCH", ex.getMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("SetAdmissionPointer failed", ex);
      SetAdmissionPointerResponse response =
          SetAdmissionPointerResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.executePreparedVersionCutover")
  public void executePreparedVersionCutover(
      ExecutePreparedVersionCutoverRequest request,
      StreamObserver<ExecutePreparedVersionCutoverResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          admissionPointerControlPlaneService.executePreparedVersionCutover(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getTargetGameInstanceId()),
              request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      ExecutePreparedVersionCutoverResponse response =
          ExecutePreparedVersionCutoverResponse.newBuilder()
              .setError(authorizationError("ExecutePreparedVersionCutover", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      ExecutePreparedVersionCutoverResponse response =
          ExecutePreparedVersionCutoverResponse.newBuilder()
              .setError(invalidArgumentError("ExecutePreparedVersionCutover", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (CutoverPreparationValidationException ex) {
      ExecutePreparedVersionCutoverResponse response =
          ExecutePreparedVersionCutoverResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(
                      meterRegistry, "CUTOVER_PREPARATION_INVALID", ex.getMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdmissionPointerMutationPreconditionException ex) {
      ExecutePreparedVersionCutoverResponse response =
          ExecutePreparedVersionCutoverResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "FAILED_PRECONDITION", ex.getMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdmissionPointerVersionMismatchException ex) {
      ExecutePreparedVersionCutoverResponse response =
          ExecutePreparedVersionCutoverResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(meterRegistry, "POINTER_VERSION_MISMATCH", ex.getMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ExecutePreparedVersionCutover failed", ex);
      ExecutePreparedVersionCutoverResponse response =
          ExecutePreparedVersionCutoverResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getPinnedScriptPatchVersion")
  public void getPinnedScriptPatchVersion(
      GetPinnedScriptPatchVersionRequest request,
      StreamObserver<GetPinnedScriptPatchVersionResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.getPinnedScriptPatchVersion(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getGameInstanceId())));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      GetPinnedScriptPatchVersionResponse response =
          GetPinnedScriptPatchVersionResponse.newBuilder()
              .setError(authorizationError("GetPinnedScriptPatchVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (GameSessionRuntimeControlPlaneReadService.RuntimeStateException ex) {
      GetPinnedScriptPatchVersionResponse response =
          GetPinnedScriptPatchVersionResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(
                      meterRegistry,
                      logger,
                      "GetPinnedScriptPatchVersion",
                      ex.code(),
                      ex.detailMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      GetPinnedScriptPatchVersionResponse response =
          GetPinnedScriptPatchVersionResponse.newBuilder()
              .setError(invalidArgumentError("GetPinnedScriptPatchVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("GetPinnedScriptPatchVersion failed", ex);
      GetPinnedScriptPatchVersionResponse response =
          GetPinnedScriptPatchVersionResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getGameSessionPinConvergence")
  public void getGameSessionPinConvergence(
      GetGameSessionPinConvergenceRequest request,
      StreamObserver<GetGameSessionPinConvergenceResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.getGameSessionPinConvergence(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getGameInstanceId())));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      GetGameSessionPinConvergenceResponse response =
          GetGameSessionPinConvergenceResponse.newBuilder()
              .setError(authorizationError("GetGameSessionPinConvergence", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (GameSessionRuntimeControlPlaneReadService.RuntimeStateException ex) {
      GetGameSessionPinConvergenceResponse response =
          GetGameSessionPinConvergenceResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(
                      meterRegistry,
                      logger,
                      "GetGameSessionPinConvergence",
                      ex.code(),
                      ex.detailMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      GetGameSessionPinConvergenceResponse response =
          GetGameSessionPinConvergenceResponse.newBuilder()
              .setError(invalidArgumentError("GetGameSessionPinConvergence", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("GetGameSessionPinConvergence failed", ex);
      GetGameSessionPinConvergenceResponse response =
          GetGameSessionPinConvergenceResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getGameInstanceRuntimeState")
  public void getGameInstanceRuntimeState(
      GetGameInstanceRuntimeStateRequest request,
      StreamObserver<GetGameInstanceRuntimeStateResponse> responseObserver) {
    try {
      long tenantId = requireTenantAccess(request.getTenantId());
      GetGameInstanceRuntimeStateResponse response =
          GetGameInstanceRuntimeStateResponse.newBuilder()
              .setRuntimeState(
                  runtimeControlPlaneReadService.getGameInstanceRuntimeState(tenantId, request))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      GetGameInstanceRuntimeStateResponse response =
          GetGameInstanceRuntimeStateResponse.newBuilder()
              .setError(authorizationError("GetGameInstanceRuntimeState", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (GameSessionRuntimeControlPlaneReadService.RuntimeStateException ex) {
      GetGameInstanceRuntimeStateResponse response =
          GetGameInstanceRuntimeStateResponse.newBuilder()
              .setError(
                  GrpcAppErrors.error(
                      meterRegistry,
                      logger,
                      "GetGameInstanceRuntimeState",
                      ex.code(),
                      ex.detailMessage()))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      GetGameInstanceRuntimeStateResponse response =
          GetGameInstanceRuntimeStateResponse.newBuilder()
              .setError(invalidArgumentError("GetGameInstanceRuntimeState", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      if (isPersistenceAvailabilityFailure(ex)) {
        logger.warn("GetGameInstanceRuntimeState persistence unavailable", ex);
        GetGameInstanceRuntimeStateResponse response =
            GetGameInstanceRuntimeStateResponse.newBuilder()
                .setError(
                    authorityUnavailableError(
                        "GetGameInstanceRuntimeState", "Runtime state authority unavailable"))
                .build();
        responseObserver.onNext(response);
        responseObserver.onCompleted();
        return;
      }
      logger.error("GetGameInstanceRuntimeState failed", ex);
      GetGameInstanceRuntimeStateResponse response =
          GetGameInstanceRuntimeStateResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.validateBuiltInCommandAlias")
  public void validateBuiltInCommandAlias(
      ValidateBuiltInCommandAliasRequest request,
      StreamObserver<ValidateBuiltInCommandAliasResponse> responseObserver) {
    try {
      requireAdminRole();
      ValidateBuiltInCommandAliasResponse response =
          commandControlPlaneService.validateBuiltInCommandAlias(request);
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      ValidateBuiltInCommandAliasResponse response =
          ValidateBuiltInCommandAliasResponse.newBuilder()
              .setError(authorizationError("ValidateBuiltInCommandAlias", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      ValidateBuiltInCommandAliasResponse response =
          ValidateBuiltInCommandAliasResponse.newBuilder()
              .setError(invalidArgumentError("ValidateBuiltInCommandAlias", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ValidateBuiltInCommandAlias failed", ex);
      ValidateBuiltInCommandAliasResponse response =
          ValidateBuiltInCommandAliasResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.setPinnedScriptPatchVersion")
  public void setPinnedScriptPatchVersion(
      SetPinnedScriptPatchVersionRequest request,
      StreamObserver<SetPinnedScriptPatchVersionResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.setPinnedScriptPatchVersion(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getGameInstanceId()),
              request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      SetPinnedScriptPatchVersionResponse response =
          SetPinnedScriptPatchVersionResponse.newBuilder()
              .setError(authorizationError("SetPinnedScriptPatchVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      SetPinnedScriptPatchVersionResponse response =
          SetPinnedScriptPatchVersionResponse.newBuilder()
              .setError(invalidArgumentError("SetPinnedScriptPatchVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("SetPinnedScriptPatchVersion failed", ex);
      SetPinnedScriptPatchVersionResponse response =
          SetPinnedScriptPatchVersionResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.rollbackScriptPatchVersion")
  public void rollbackScriptPatchVersion(
      RollbackScriptPatchVersionRequest request,
      StreamObserver<RollbackScriptPatchVersionResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.rollbackScriptPatchVersion(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getGameInstanceId()),
              request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      RollbackScriptPatchVersionResponse response =
          RollbackScriptPatchVersionResponse.newBuilder()
              .setError(authorizationError("RollbackScriptPatchVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      RollbackScriptPatchVersionResponse response =
          RollbackScriptPatchVersionResponse.newBuilder()
              .setError(invalidArgumentError("RollbackScriptPatchVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("RollbackScriptPatchVersion failed", ex);
      RollbackScriptPatchVersionResponse response =
          RollbackScriptPatchVersionResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.validateInstanceCutoverCompatibility")
  public void validateInstanceCutoverCompatibility(
      ValidateInstanceCutoverCompatibilityRequest request,
      StreamObserver<ValidateInstanceCutoverCompatibilityResponse> responseObserver) {
    try {
      long tenantId = requireTenantAccess(request.getTenantId());
      responseObserver.onNext(
          versionUpgradeControlPlaneService.validateInstanceCutoverCompatibility(
              tenantId,
              parseGameInstanceId(request.getSourceGameInstanceId()),
              parseGameInstanceId(request.getTargetVersionId())));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      ValidateInstanceCutoverCompatibilityResponse response =
          ValidateInstanceCutoverCompatibilityResponse.newBuilder()
              .setError(authorizationError("ValidateInstanceCutoverCompatibility", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      ValidateInstanceCutoverCompatibilityResponse response =
          ValidateInstanceCutoverCompatibilityResponse.newBuilder()
              .setError(invalidArgumentError("ValidateInstanceCutoverCompatibility", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ValidateInstanceCutoverCompatibility failed", ex);
      ValidateInstanceCutoverCompatibilityResponse response =
          ValidateInstanceCutoverCompatibilityResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.prepareVersionUpgrade")
  public void prepareVersionUpgrade(
      PrepareVersionUpgradeRequest request,
      StreamObserver<PrepareVersionUpgradeResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          versionUpgradeControlPlaneService.prepareVersionUpgrade(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getSourceGameInstanceId()),
              parseGameInstanceId(request.getTargetVersionId()),
              request.getControlPlaneRequestId()));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      PrepareVersionUpgradeResponse response =
          PrepareVersionUpgradeResponse.newBuilder()
              .setError(authorizationError("PrepareVersionUpgrade", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      PrepareVersionUpgradeResponse response =
          PrepareVersionUpgradeResponse.newBuilder()
              .setError(invalidArgumentError("PrepareVersionUpgrade", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("PrepareVersionUpgrade failed", ex);
      PrepareVersionUpgradeResponse response =
          PrepareVersionUpgradeResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.getPreparedVersionUpgrade")
  public void getPreparedVersionUpgrade(
      GetPreparedVersionUpgradeRequest request,
      StreamObserver<GetPreparedVersionUpgradeResponse> responseObserver) {
    try {
      long tenantId = requireTenantAccess(request.getTenantId());
      responseObserver.onNext(
          versionUpgradeControlPlaneService.getPreparedVersionUpgrade(
              tenantId, request.getPreparationId()));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      GetPreparedVersionUpgradeResponse response =
          GetPreparedVersionUpgradeResponse.newBuilder()
              .setError(authorizationError("GetPreparedVersionUpgrade", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      GetPreparedVersionUpgradeResponse response =
          GetPreparedVersionUpgradeResponse.newBuilder()
              .setError(invalidArgumentError("GetPreparedVersionUpgrade", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      if (isPersistenceAvailabilityFailure(ex)) {
        logger.warn("GetPreparedVersionUpgrade persistence unavailable", ex);
        GetPreparedVersionUpgradeResponse response =
            GetPreparedVersionUpgradeResponse.newBuilder()
                .setError(
                    authorityUnavailableError(
                        "GetPreparedVersionUpgrade",
                        "Prepared version upgrade authority unavailable"))
                .build();
        responseObserver.onNext(response);
        responseObserver.onCompleted();
        return;
      }
      logger.error("GetPreparedVersionUpgrade failed", ex);
      GetPreparedVersionUpgradeResponse response =
          GetPreparedVersionUpgradeResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.enqueueAutomationCommandIfAbsent")
  public void enqueueAutomationCommandIfAbsent(
      EnqueueAutomationCommandIfAbsentRequest request,
      StreamObserver<EnqueueAutomationCommandIfAbsentResponse> responseObserver) {
    try {
      requireAutomationScriptingInternalService("EnqueueAutomationCommandIfAbsent");
      EnqueueAutomationCommandIfAbsentResponse response =
          EnqueueAutomationCommandIfAbsentResponse.newBuilder()
              .setAccepted(false)
              .setAdmissionOutcome("REJECTED")
              .setError(
                  automationAdmissionReceiverFenceUnavailable("EnqueueAutomationCommandIfAbsent"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      EnqueueAutomationCommandIfAbsentResponse response =
          EnqueueAutomationCommandIfAbsentResponse.newBuilder()
              .setAccepted(false)
              .setAdmissionOutcome("REJECTED")
              .setError(authorizationError("EnqueueAutomationCommandIfAbsent", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      EnqueueAutomationCommandIfAbsentResponse response =
          EnqueueAutomationCommandIfAbsentResponse.newBuilder()
              .setAccepted(false)
              .setAdmissionOutcome("REJECTED")
              .setError(invalidArgumentError("EnqueueAutomationCommandIfAbsent", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("EnqueueAutomationCommandIfAbsent failed", ex);
      EnqueueAutomationCommandIfAbsentResponse response =
          EnqueueAutomationCommandIfAbsentResponse.newBuilder()
              .setAccepted(false)
              .setAdmissionOutcome("INTERNAL_ERROR")
              .setError(
                  GrpcAppErrors.internal(
                      meterRegistry, logger, "EnqueueAutomationCommandIfAbsent", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.purgeQueuedTickCommandsForScriptPatch")
  public void purgeQueuedTickCommandsForScriptPatch(
      PurgeQueuedTickCommandsForScriptPatchRequest request,
      StreamObserver<PurgeQueuedTickCommandsForScriptPatchResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.purgeQueuedTickCommandsForScriptPatch(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getGameInstanceId()),
              request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      PurgeQueuedTickCommandsForScriptPatchResponse response =
          PurgeQueuedTickCommandsForScriptPatchResponse.newBuilder()
              .setError(authorizationError("PurgeQueuedTickCommandsForScriptPatch", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      PurgeQueuedTickCommandsForScriptPatchResponse response =
          PurgeQueuedTickCommandsForScriptPatchResponse.newBuilder()
              .setError(invalidArgumentError("PurgeQueuedTickCommandsForScriptPatch", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("PurgeQueuedTickCommandsForScriptPatch failed", ex);
      PurgeQueuedTickCommandsForScriptPatchResponse response =
          PurgeQueuedTickCommandsForScriptPatchResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.purgeQueuedTickCommandsForPluginVersion")
  public void purgeQueuedTickCommandsForPluginVersion(
      PurgeQueuedTickCommandsForPluginVersionRequest request,
      StreamObserver<PurgeQueuedTickCommandsForPluginVersionResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.purgeQueuedTickCommandsForPluginVersion(
              parseTenantId(request.getTenantId()),
              parseGameInstanceId(request.getGameInstanceId()),
              request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      PurgeQueuedTickCommandsForPluginVersionResponse response =
          PurgeQueuedTickCommandsForPluginVersionResponse.newBuilder()
              .setError(authorizationError("PurgeQueuedTickCommandsForPluginVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      PurgeQueuedTickCommandsForPluginVersionResponse response =
          PurgeQueuedTickCommandsForPluginVersionResponse.newBuilder()
              .setError(invalidArgumentError("PurgeQueuedTickCommandsForPluginVersion", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("PurgeQueuedTickCommandsForPluginVersion failed", ex);
      PurgeQueuedTickCommandsForPluginVersionResponse response =
          PurgeQueuedTickCommandsForPluginVersionResponse.newBuilder()
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Timed(value = "gamesessionGrpc.controlPlane.pauseTicksForScope")
  public void pauseTicksForScope(
      PauseTicksForScopeRequest request,
      StreamObserver<PauseTicksForScopeResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.pauseTicksForScope(
              parseTenantId(request.getTenantId()), request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      PauseTicksForScopeResponse response =
          PauseTicksForScopeResponse.newBuilder()
              .setSuccess(false)
              .setError(authorizationError("PauseTicksForScope", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      PauseTicksForScopeResponse response =
          PauseTicksForScopeResponse.newBuilder()
              .setSuccess(false)
              .setError(invalidArgumentError("PauseTicksForScope", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("PauseTicksForScope failed", ex);
      PauseTicksForScopeResponse response =
          PauseTicksForScopeResponse.newBuilder()
              .setSuccess(false)
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }

  @Override
  @Timed(value = "gamesessionGrpc.controlPlane.resumeTicksForScope")
  public void resumeTicksForScope(
      ResumeTicksForScopeRequest request,
      StreamObserver<ResumeTicksForScopeResponse> responseObserver) {
    try {
      requireAdminRole();
      responseObserver.onNext(
          operatorControlPlaneService.resumeTicksForScope(
              parseTenantId(request.getTenantId()), request));
      responseObserver.onCompleted();
    } catch (AdminAuthorizationException ex) {
      ResumeTicksForScopeResponse response =
          ResumeTicksForScopeResponse.newBuilder()
              .setSuccess(false)
              .setError(authorizationError("ResumeTicksForScope", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (IllegalArgumentException ex) {
      ResumeTicksForScopeResponse response =
          ResumeTicksForScopeResponse.newBuilder()
              .setSuccess(false)
              .setError(invalidArgumentError("ResumeTicksForScope", ex))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    } catch (Exception ex) {
      logger.error("ResumeTicksForScope failed", ex);
      ResumeTicksForScopeResponse response =
          ResumeTicksForScopeResponse.newBuilder()
              .setSuccess(false)
              .setError(GrpcAppErrors.error(meterRegistry, "INTERNAL", "Internal error"))
              .build();
      responseObserver.onNext(response);
      responseObserver.onCompleted();
    }
  }
}
