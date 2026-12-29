package net.firedevops.firemud.gamesession.client;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.math.BigInteger;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.account.v1.AccountGameplayAdmissionLeaseServiceGrpc;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesRequest;
import net.firedevops.firemud.account.v1.WatchAuthorityChangesResponse;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionExpirySettlementGrpcCodec;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.AcquireRequest;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.CommittedCapacityRequest;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OperationEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalFinalAdmissionConfirmation;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalFinalAdmissionConfirmationRequest;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalLeaseRequest;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredential;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredentialRequest;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionNeverAdmittedGrpcCodec;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Candidate;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayAdmissionDecisionReadGrpcCodec.Target;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;

/**
 * Manual Game Session to Account transport for NEW lease and ORIGINAL-NEW credential operations.
 */
public final class AccountGameplayAdmissionLeaseClient
    extends AbstractReloadingBlockingGrpcClient<
        AccountGameplayAdmissionLeaseServiceGrpc.AccountGameplayAdmissionLeaseServiceBlockingStub> {
  private static final long CALL_DEADLINE_SECONDS = 5L;
  // Every live gameplay use waits on this read, so it is shorter than the admission calls.
  private static final long LINEAGE_DEADLINE_SECONDS = 2L;
  private static final long LINEAGE_CHECK_DEADLINE_SECONDS = 5L;

  private final String workloadNamespace;

  public AccountGameplayAdmissionLeaseClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      String workloadNamespace) {
    super(
        endpoints,
        requireFileBackedMtls(tlsProperties, "Gameplay admission lease"),
        channelFactory,
        AccountGameplayAdmissionLeaseClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException("Fixed Game Session workload namespace required");
    }
    this.workloadNamespace = workloadNamespace;
  }

  /** Initializes this manually composed client outside SQL transactions and synchronizations. */
  public void init() throws SSLException, IOException {
    requireNoAmbientSql("Gameplay admission lease client initialization requires no ambient SQL");
    initOnce("Gameplay admission lease client is closed", "Account lease service unavailable");
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getAccountService();
  }

  @Override
  protected String defaultTarget() {
    return "account-service:6565";
  }

  @Override
  protected AccountGameplayAdmissionLeaseServiceGrpc
          .AccountGameplayAdmissionLeaseServiceBlockingStub
      buildStub(ManagedChannel channel) {
    String peer = "spiffe://firemud/ns/" + workloadNamespace + "/sa/account-service";
    return AccountGameplayAdmissionLeaseServiceGrpc.newBlockingStub(channel)
        .withMaxInboundMessageSize(AccountGameplayAdmissionLeaseGrpcCodec.MAX_RESPONSE_WIRE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer))
        .withCompression("gzip");
  }

  /** Acquires the exact Account-owned lease for the supplied NEW-binding comparison values. */
  public OperationEvidence acquire(
      UUID requestId,
      String presentedInitialGsACompactJwt,
      Candidate expectedCandidate,
      Target expectedTarget,
      BigInteger bindingGeneration) {
    requireNoAmbientSql("Gameplay admission lease acquisition requires no ambient SQL");
    var wireRequest =
        AccountGameplayAdmissionLeaseGrpcCodec.toAcquireRequest(
            requestId,
            presentedInitialGsACompactJwt,
            expectedCandidate,
            expectedTarget,
            bindingGeneration);
    AcquireRequest expected =
        AccountGameplayAdmissionLeaseGrpcCodec.parseAcquireRequest(wireRequest);
    try {
      OperationEvidence response =
          AccountGameplayAdmissionLeaseGrpcCodec.parseAcquireResponse(
              expected,
              requireInitializedStub("Account lease service is not initialized")
                  .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                  .acquireGameplayAdmissionLease(wireRequest));
      requireLeaseCorrelation(response.originalLeaseEvidence());
      return response;
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account gameplay admission lease acquisition failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence(
          "Account returned invalid gameplay admission lease evidence", malformed);
    }
  }

  /** Finalizes one unchanged original lease against its exact Game Session decision UUID. */
  public OperationEvidence finalizeLease(
      String presentedInitialGsACompactJwt,
      byte[] originalLeaseEvidenceUtf8,
      UUID bindingDecisionId) {
    requireNoAmbientSql("Gameplay admission lease finalization requires no ambient SQL");
    var wireRequest =
        AccountGameplayAdmissionLeaseGrpcCodec.toFinalizeRequest(
            presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8, bindingDecisionId);
    OriginalLeaseRequest expected =
        AccountGameplayAdmissionLeaseGrpcCodec.parseFinalizeRequest(wireRequest);
    requireLeaseCorrelation(expected.originalLeaseEvidence());
    try {
      OperationEvidence response =
          AccountGameplayAdmissionLeaseGrpcCodec.parseFinalizeResponse(
              expected,
              requireInitializedStub("Account lease service is not initialized")
                  .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                  .finalizeGameplayAdmissionLease(wireRequest));
      requireLeaseCorrelation(response.originalLeaseEvidence());
      return response;
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account gameplay admission lease finalization failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence(
          "Account returned invalid gameplay admission lease evidence", malformed);
    }
  }

  /** Reads exact-operation recovery state without renewing or recreating the original lease. */
  public OperationEvidence read(
      String presentedInitialGsACompactJwt, byte[] originalLeaseEvidenceUtf8) {
    requireNoAmbientSql("Gameplay admission lease read requires no ambient SQL");
    var wireRequest =
        AccountGameplayAdmissionLeaseGrpcCodec.toReadRequest(
            presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8);
    OriginalLeaseRequest expected =
        AccountGameplayAdmissionLeaseGrpcCodec.parseReadRequest(wireRequest);
    requireLeaseCorrelation(expected.originalLeaseEvidence());
    try {
      OperationEvidence response =
          AccountGameplayAdmissionLeaseGrpcCodec.parseReadResponse(
              expected,
              requireInitializedStub("Account lease service is not initialized")
                  .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                  .readGameplayAdmissionLease(wireRequest));
      requireLeaseCorrelation(response.originalLeaseEvidence());
      return response;
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account gameplay admission lease read failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence(
          "Account returned invalid gameplay admission lease evidence", malformed);
    }
  }

  /** Distinct negative-purpose abort; no positive PROVISIONAL decision is inferred or supplied. */
  public AccountGameplayAdmissionNeverAdmittedGrpcCodec.AbortEvidence abortNeverAdmitted(
      String presentedInitialGsACompactJwt,
      AccountGameplayAdmissionLeaseEvidence originalLease,
      UUID transitionId,
      UUID abandonmentId) {
    requireNoAmbientSql("Never-admitted Account abort requires no ambient SQL");
    requireLeaseCorrelation(originalLease);
    var wireRequest =
        AccountGameplayAdmissionNeverAdmittedGrpcCodec.toRequest(
            presentedInitialGsACompactJwt, originalLease, transitionId, abandonmentId);
    var expected = AccountGameplayAdmissionNeverAdmittedGrpcCodec.parseRequest(wireRequest);
    try {
      var response =
          AccountGameplayAdmissionNeverAdmittedGrpcCodec.parseResponse(
              expected,
              requireInitializedStub("Account lease service is not initialized")
                  .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                  .abortNeverAdmittedGameplayAdmissionLease(wireRequest));
      requireLeaseCorrelation(response.originalLeaseEvidence());
      return response;
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account never-admitted abort failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence("Account returned invalid never-admitted evidence", malformed);
    }
  }

  /**
   * Has Account settle this exact expired attempt. Only this workload's identity authorizes it. A
   * return means Account durably excludes the attempt; any failure leaves the outcome unknown and
   * the same settlement is asked again.
   */
  public void settleExpired(
      AccountGameplayAdmissionLeaseEvidence originalLease, UUID transitionId, UUID settlementId) {
    requireNoAmbientSql("Expired admission settlement requires no ambient SQL");
    requireLeaseCorrelation(originalLease);
    var settlement =
        new AccountGameplayAdmissionExpirySettlementGrpcCodec.Settlement(
            originalLease, transitionId, settlementId);
    var wireRequest = AccountGameplayAdmissionExpirySettlementGrpcCodec.toRequest(settlement);
    try {
      AccountGameplayAdmissionExpirySettlementGrpcCodec.requireResponse(
          settlement,
          requireInitializedStub("Account lease service is not initialized")
              .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
              .settleExpiredGameplayAdmissionLease(wireRequest));
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account expired admission settlement failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence("Account returned invalid settlement evidence", malformed);
    }
  }

  /** Aborts the exact lease; a null decision UUID retains the protocol's UNKNOWN meaning. */
  public OperationEvidence abort(
      String presentedInitialGsACompactJwt,
      byte[] originalLeaseEvidenceUtf8,
      UUID bindingDecisionId) {
    requireNoAmbientSql("Gameplay admission lease abort requires no ambient SQL");
    var wireRequest =
        AccountGameplayAdmissionLeaseGrpcCodec.toAbortRequest(
            presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8, bindingDecisionId);
    OriginalLeaseRequest expected =
        AccountGameplayAdmissionLeaseGrpcCodec.parseAbortRequest(wireRequest);
    requireLeaseCorrelation(expected.originalLeaseEvidence());
    try {
      OperationEvidence response =
          AccountGameplayAdmissionLeaseGrpcCodec.parseAbortResponse(
              expected,
              requireInitializedStub("Account lease service is not initialized")
                  .withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                  .abortGameplayAdmissionLease(wireRequest));
      requireLeaseCorrelation(response.originalLeaseEvidence());
      return response;
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account gameplay admission lease abort failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence(
          "Account returned invalid gameplay admission lease evidence", malformed);
    }
  }

  /**
   * Requests the first bound ORIGINAL-NEW credential after Account's actual COMMITTED lease/ACK
   * readback. The returned handle is an internal opaque value; callers must not log it or forward
   * it to any player-facing response.
   */
  public OriginalNewCredential issueOriginalNewBoundGameplayCredential(
      String presentedInitialGsACompactJwt, byte[] originalLeaseEvidenceUtf8) {
    return issueOriginalNewBoundGameplayCredential(
        presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8, null);
  }

  /**
   * Requests the first bound credential within both the supplied operation bound and client cap.
   */
  public OriginalNewCredential issueOriginalNewBoundGameplayCredential(
      String presentedInitialGsACompactJwt,
      byte[] originalLeaseEvidenceUtf8,
      Deadline operationDeadline) {
    requireNoAmbientSql("Original-new credential issuance requires no ambient SQL");
    var wireRequest =
        AccountGameplayAdmissionLeaseGrpcCodec.toIssueOriginalNewCredentialRequest(
            presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8);
    OriginalNewCredentialRequest expected =
        AccountGameplayAdmissionLeaseGrpcCodec.parseIssueOriginalNewCredentialRequest(wireRequest);
    requireLeaseCorrelation(expected.originalLeaseEvidence());
    try {
      OriginalNewCredential credential =
          AccountGameplayAdmissionLeaseGrpcCodec.parseIssueOriginalNewCredentialResponse(
              expected,
              withPublishedInitializedStub(
                  "Account lease service is not initialized",
                  stub ->
                      stub.withDeadline(boundedAdmissionDeadline(operationDeadline))
                          .issueOriginalNewGameplayCredential(wireRequest)));
      if (!credential
              .originalLeaseId()
              .equals(
                  UUID.fromString(
                      (String) expected.originalLeaseEvidence().carrier().get("leaseId")))
          || credential.originalLeaseFence()
              != expected.originalLeaseEvidence().leaseFence().longValueExact()) {
        credential.close();
        throw new IllegalArgumentException("Account credential result changed its original lease");
      }
      return credential;
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account original-new credential issuance failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence("Account returned invalid original-new credential evidence", malformed);
    }
  }

  /**
   * Requests Account's durable confirmation after it fetches the authenticated actual GS result.
   */
  public OriginalFinalAdmissionConfirmation confirmOriginalNewGameplayAdmission(
      String presentedInitialGsACompactJwt, byte[] originalLeaseEvidenceUtf8) {
    return confirmOriginalNewGameplayAdmission(
        presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8, null);
  }

  public OriginalFinalAdmissionConfirmation confirmOriginalNewGameplayAdmission(
      String presentedInitialGsACompactJwt,
      byte[] originalLeaseEvidenceUtf8,
      Deadline operationDeadline) {
    return confirmOriginalNewGameplayAdmission(
        presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8, operationDeadline, null);
  }

  public OriginalFinalAdmissionConfirmation confirmOriginalNewGameplayAdmission(
      String presentedInitialGsACompactJwt,
      byte[] originalLeaseEvidenceUtf8,
      Deadline operationDeadline,
      CommittedCapacityRequest committedCapacityRequest) {
    requireNoAmbientSql("Original-new admission confirmation requires no ambient SQL");
    var wireRequest =
        AccountGameplayAdmissionLeaseGrpcCodec.toConfirmOriginalNewGameplayAdmissionRequest(
            presentedInitialGsACompactJwt, originalLeaseEvidenceUtf8, committedCapacityRequest);
    OriginalFinalAdmissionConfirmationRequest expected =
        AccountGameplayAdmissionLeaseGrpcCodec.parseConfirmOriginalNewGameplayAdmissionRequest(
            wireRequest);
    requireLeaseCorrelation(expected.originalLeaseEvidence());
    try {
      return AccountGameplayAdmissionLeaseGrpcCodec
          .parseConfirmOriginalNewGameplayAdmissionResponse(
              expected,
              withPublishedInitializedStub(
                  "Account lease service is not initialized",
                  stub ->
                      stub.withDeadline(boundedAdmissionDeadline(operationDeadline))
                          .confirmOriginalNewGameplayAdmission(wireRequest)));
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account original-new admission confirmation failed", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence(
          "Account returned invalid original-new admission confirmation", malformed);
    }
  }

  /**
   * Requires Account to report this exact confirmed lineage ACTIVE now. A revoked, superseded,
   * expired, unknown or unreadable lineage throws; callers must refuse the live effect.
   */
  public void requireActiveOriginalNewLineage(OriginalNewLineage lineage) {
    requireNoAmbientSql("Original-new lineage read requires no ambient SQL");
    var wireRequest =
        AccountGameplayAdmissionLeaseGrpcCodec.toReadActiveOriginalNewLineageRequest(lineage);
    Deadline deadline = Deadline.after(LINEAGE_DEADLINE_SECONDS, TimeUnit.SECONDS);
    try {
      AccountGameplayAdmissionLeaseGrpcCodec.requireActiveOriginalNewLineageResponse(
          lineage,
          withPublishedInitializedStub(
              "Account lease service is not initialized",
              stub ->
                  stub.withDeadline(deadline).readActiveOriginalNewGameplayLineage(wireRequest)));
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account original-new lineage is not active", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence("Account returned invalid original-new lineage evidence", malformed);
    }
  }

  /** One stream on the same pinned workload channel as the checks. */
  public void watchAuthorityChanges(Consumer<WatchAuthorityChangesResponse> receive) {
    requireNoAmbientSql("Authority watch requires no ambient SQL");
    requireInitializedStub("Account lease service is not initialized")
        .withMaxInboundMessageSize(8192)
        .watchAuthorityChanges(WatchAuthorityChangesRequest.getDefaultInstance())
        .forEachRemaining(receive);
  }

  /**
   * Asks Account about many admitted lineages at once. A lineage missing from the answer is
   * unknown; a call that fails leaves every one of them unknown.
   */
  public LineageCheck checkOriginalNewLineages(List<OriginalNewLineage> lineages) {
    requireNoAmbientSql("Lineage check requires no ambient SQL");
    var wireRequest = AccountGameplayAdmissionLeaseGrpcCodec.toLineageCheckRequest(lineages);
    Deadline deadline = Deadline.after(LINEAGE_CHECK_DEADLINE_SECONDS, TimeUnit.SECONDS);
    try {
      return AccountGameplayAdmissionLeaseGrpcCodec.parseLineageCheckResponse(
          lineages,
          withPublishedInitializedStub(
              "Account lease service is not initialized",
              stub -> stub.withDeadline(deadline).checkOriginalNewGameplayLineages(wireRequest)));
    } catch (StatusRuntimeException failure) {
      throw statusFailure("Account lineage check is unavailable", failure);
    } catch (IllegalArgumentException malformed) {
      throw invalidEvidence("Account returned an invalid lineage check", malformed);
    }
  }

  private void requireLeaseCorrelation(AccountGameplayAdmissionLeaseEvidence lease) {
    Objects.requireNonNull(lease, "lease");
    Object targetNamespace = lease.carrier().get("targetNamespace");
    Object callerWorkload = lease.carrier().get("callerWorkload");
    String expectedCaller = "spiffe://firemud/ns/" + workloadNamespace + "/sa/game-session-service";
    if (!workloadNamespace.equals(targetNamespace) || !expectedCaller.equals(callerWorkload)) {
      throw new IllegalArgumentException(
          "Account lease scope does not correlate to this Game Session workload");
    }
  }

  private static Deadline boundedAdmissionDeadline(Deadline operationDeadline) {
    Deadline rpcDeadline = Deadline.after(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS);
    return operationDeadline == null ? rpcDeadline : operationDeadline.minimum(rpcDeadline);
  }

  private static IllegalStateException statusFailure(
      String message, StatusRuntimeException failure) {
    StatusRuntimeException sanitizedStatus =
        Status.fromCode(failure.getStatus().getCode()).asRuntimeException();
    return new IllegalStateException(message, sanitizedStatus);
  }

  private static IllegalStateException invalidEvidence(
      String message, IllegalArgumentException malformed) {
    return new IllegalStateException(message, malformed);
  }
}
