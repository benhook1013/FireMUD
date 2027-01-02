package net.firedevops.firemud.gamedesign.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.gamedesign.draft.GameDesignReviewedBaseEvidence;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository.DeliveryClaim;
import org.jooq.DSLContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Owner-local immutable receipt. No public route, caller authorization or genesis fabrication. */
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Shares the live database context and repository, which cannot be copied.")
public final class DevInitialDraftCreationRepository {
  private final DSLContext dsl;
  private final VersionRepository versions;
  private final GameDesignSourceRepository sources;
  private final GameAuthoredWorldSourceDeliveryRepository deliveries;
  private final GameAuthoredWorldSourceRepository worldSources;

  public DevInitialDraftCreationRepository(
      DSLContext dsl, VersionRepository versions, GameDesignSourceRepository sources) {
    this.dsl = Objects.requireNonNull(dsl);
    this.versions = Objects.requireNonNull(versions);
    this.sources = Objects.requireNonNull(sources);
    this.deliveries = new GameAuthoredWorldSourceDeliveryRepository(dsl);
    this.worldSources = new GameAuthoredWorldSourceRepository(dsl, deliveries);
  }

  public Optional<DevInitialDraftCreationReceipt> read(DevInitialDraftCreationRequest request) {
    var row =
        request.predecessorVersionId() != null
            ? dsl.fetchOne(
                "SELECT * FROM game_design_dev_successor_draft WHERE target_operation_id=? OR operator_operation_id=?",
                request.targetOperationId(),
                request.operatorOperationId())
            : dsl.fetchOne(
                "SELECT * FROM game_design_dev_initial_draft_creation WHERE canonical_tenant_id = ?",
                request.tenantReceipt().canonicalTenantId());
    if (row == null) return Optional.empty();
    if (!request.targetOperationId().equals(row.get("target_operation_id", UUID.class))
        || !request.operatorOperationId().equals(row.get("operator_operation_id", UUID.class))
        || !request.digest().equals(row.get("request_digest", String.class))
        || !Arrays.equals(request.canonicalBytes(), row.get("request_bytes", byte[].class))) {
      throw new OriginalDraftConflictException();
    }
    var version =
        versions
            .findByCanonicalTenantIdAndCanonicalVersionId(
                request.tenantReceipt().canonicalTenantId(),
                row.get("canonical_version_id", UUID.class))
            .orElseThrow(() -> new IllegalStateException("Original Version identity unavailable"));
    var target = target(version);
    if (target.gameDesignVersionRowId() != row.get("version_id", Long.class)) {
      throw new IllegalStateException("Original Version owner row differs");
    }
    var grantBytes = row.get("grant_bytes", byte[].class);
    var grantDigest = row.get("grant_digest", String.class);
    if (!DraftAuthorizationFenceBinding.digest(grantBytes).equals(grantDigest)) {
      throw new IllegalStateException("Original Account grant digest differs");
    }
    var claim =
        request.predecessorVersionId() == null
            ? readSourceBinding(request, row.get("receipt_digest", String.class))
            : installedSource(request);
    var result = actualReceipt(request, target, grantDigest, claim);
    if (!result.genesisReceiptId().equals(row.get("genesis_receipt_id", UUID.class))
        || !result.reviewedBaseDigest().equals(row.get("reviewed_base_digest", String.class))
        || !result.digest().equals(row.get("receipt_digest", String.class))
        || !Arrays.equals(result.canonicalBytes(), row.get("receipt_bytes", byte[].class))) {
      throw new IllegalStateException("Original initial Draft receipt differs from owner readback");
    }
    return Optional.of(result);
  }

  /**
   * The caller must hold the exact Game row for this request. A different winner is evidence of
   * non-application only for an independently authenticated, expired, disjoint original. The
   * refusal insert guard independently serializes with creation and rejects either ID alias.
   */
  public Optional<DevInitialDraftCreationReceipt> readForExpiredResolution(
      DevInitialDraftCreationRequest request) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException(
          "Initial Draft resolution requires its Game owner transaction");
    }
    try {
      return read(request);
    } catch (OriginalDraftConflictException conflict) {
      if (request.predecessorVersionId() != null) throw conflict;
      var winner =
          dsl.fetchOne(
              "SELECT target_operation_id, operator_operation_id"
                  + " FROM game_design_dev_initial_draft_creation WHERE canonical_tenant_id = ?",
              request.tenantReceipt().canonicalTenantId());
      if (winner == null) throw conflict;
      UUID target = winner.get("target_operation_id", UUID.class);
      UUID operator = winner.get("operator_operation_id", UUID.class);
      if (target == null
          || operator == null
          || request.targetOperationId().equals(target)
          || request.operatorOperationId().equals(operator)
          || !dsl.fetch(
                  "SELECT 1 FROM game_design_dev_initial_draft_creation"
                      + " WHERE target_operation_id = ? OR operator_operation_id = ? LIMIT 1",
                  request.targetOperationId(),
                  request.operatorOperationId())
              .isEmpty()) {
        throw conflict;
      }
      return Optional.empty();
    }
  }

  /**
   * Always re-read the installed receipt, even when the immediate predecessor is itself a
   * successor.
   */
  public DevInitialDraftCreationReceipt installedDraft(DevInitialDraftCreationRequest request) {
    var row =
        Objects.requireNonNull(
            dsl.fetchOne(
                "SELECT request_bytes FROM game_design_dev_initial_draft_creation WHERE canonical_tenant_id=?",
                request.tenantReceipt().canonicalTenantId()));
    var birth = DevInitialDraftCreationGrpcCodec.decodeRequest(row.get(0, byte[].class));
    if (birth.predecessorVersionId() != null
        || !birth.tenantOriginal().equals(request.tenantOriginal())
        || !birth.tenantReceipt().equals(request.tenantReceipt())
        || !birth
            .accountTenantCreationReceiptDigest()
            .equals(request.accountTenantCreationReceiptDigest())
        || !birth.registrationRequestId().equals(request.registrationRequestId())
        || !birth.tenantSlug().equals(request.tenantSlug())
        || !birth.worldSlug().equals(request.worldSlug())
        || !birth.worldDisplayName().equals(request.worldDisplayName())) {
      throw new IllegalStateException("Successor differs from the installed world");
    }
    return read(birth).orElseThrow();
  }

  private DeliveryClaim installedSource(DevInitialDraftCreationRequest request) {
    var installed = installedDraft(request);
    var claim = readSourceBinding(request, installed.digest());
    if (claim.acknowledgedReceipt().isEmpty()) {
      throw new IllegalStateException("Installed World source was never acknowledged");
    }
    return claim;
  }

  public DevInitialDraftCreationReceipt retainSuccessor(
      DevInitialDraftCreationRequest request, DevOperatorGrant grant, Version version) {
    requireFreshWrite(request, grant);
    var receipt = actualReceipt(request, target(version), grant.digest(), installedSource(request));
    dsl.execute(
        """
        INSERT INTO game_design_dev_successor_draft (
            canonical_tenant_id, predecessor_version_id, canonical_version_id, version_id,
            target_operation_id, operator_operation_id, request_digest, request_bytes,
            grant_digest, grant_bytes, valid_before_epoch_millis, genesis_receipt_id,
            reviewed_base_digest, receipt_digest, receipt_bytes)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        version.getCanonicalTenantId(),
        request.predecessorVersionId(),
        version.getCanonicalVersionId(),
        version.getId(),
        request.targetOperationId(),
        request.operatorOperationId(),
        request.digest(),
        request.canonicalBytes(),
        grant.digest(),
        grant.canonicalBytes(),
        grant.validBeforeEpochMillis(),
        receipt.genesisReceiptId(),
        receipt.reviewedBaseDigest(),
        receipt.digest(),
        receipt.canonicalBytes());
    return read(request).orElseThrow();
  }

  /** Only the selected tenant's different immutable original, not a storage/readback failure. */
  public static final class OriginalDraftConflictException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private OriginalDraftConflictException() {
      super("Initial Draft request conflicts with immutable original");
    }
  }

  /** Reads the retained refusal of this exact request. */
  public Optional<DevInitialDraftOutcome.Refused> readRefusal(
      DevInitialDraftCreationRequest request) {
    var row =
        dsl.fetchOne(
            "SELECT * FROM game_design_dev_initial_draft_refusal"
                + " WHERE target_operation_id = ? OR operator_operation_id = ?",
            request.targetOperationId(),
            request.operatorOperationId());
    if (row == null) return Optional.empty();
    var refusal =
        new DevInitialDraftOutcome.Refused(
            request,
            row.get("grant_digest", String.class),
            row.get("valid_before_epoch_millis", Long.class));
    if (!request.targetOperationId().equals(row.get("target_operation_id", UUID.class))
        || !request.operatorOperationId().equals(row.get("operator_operation_id", UUID.class))
        || !Arrays.equals(request.canonicalBytes(), row.get("request_bytes", byte[].class))
        || !Arrays.equals(refusal.canonicalBytes(), row.get("refusal_bytes", byte[].class))) {
      throw new IllegalStateException("Initial Draft request conflicts with its retained refusal");
    }
    return Optional.of(refusal);
  }

  /** Permanently refuses an unapplied request. The caller holds its Game row. */
  public DevInitialDraftOutcome.Refused refuse(
      DevInitialDraftCreationRequest request, DevOperatorGrant expired) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
        || !request.action().equals(expired.action())
        || current(expired)) {
      throw new IllegalStateException("Exact expired initial Draft grant required");
    }
    var refusal =
        new DevInitialDraftOutcome.Refused(
            request, expired.digest(), expired.validBeforeEpochMillis());
    dsl.execute(
        """
        INSERT INTO game_design_dev_initial_draft_refusal (
          target_operation_id, operator_operation_id, canonical_tenant_id, request_digest,
          request_bytes, grant_digest, grant_bytes, valid_before_epoch_millis, refusal_digest,
          refusal_bytes)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        request.targetOperationId(),
        request.operatorOperationId(),
        request.tenantReceipt().canonicalTenantId(),
        request.digest(),
        request.canonicalBytes(),
        expired.digest(),
        expired.canonicalBytes(),
        expired.validBeforeEpochMillis(),
        refusal.digest(),
        refusal.canonicalBytes());
    return readRefusal(request)
        .orElseThrow(() -> new IllegalStateException("Initial Draft refusal not retained"));
  }

  public boolean current(DevOperatorGrant grant) {
    return Boolean.TRUE.equals(
        Objects.requireNonNull(
                dsl.fetchOne(
                    "SELECT clock_timestamp() < to_timestamp(? / 1000.0) AS current_grant",
                    grant.validBeforeEpochMillis()))
            .get("current_grant", Boolean.class));
  }

  /**
   * Registers a genuinely new World source and stable delivery claim within the held Draft order.
   */
  public DeliveryClaim registerSource(
      DevInitialDraftCreationRequest request, DevOperatorGrant grant) {
    requireFreshWrite(request, grant);
    var tenant = request.tenantReceipt();
    // The service already holds the exact Game row lock. Never adopt a prior selector or
    // registration into a new initial-Draft receipt, even if the original request matches.
    if (dsl.fetchOne(
                "SELECT 1 FROM game_design_authored_world_source_operations WHERE target_namespace=?"
                    + " AND (canonical_tenant_id=? OR registration_request_id=?) LIMIT 1",
                tenant.targetNamespace(),
                tenant.canonicalTenantId(),
                request.registrationRequestId())
            != null
        || dsl.fetchOne(
                "SELECT 1 FROM game_design_tenant_slug_binding WHERE target_namespace=?"
                    + " AND canonical_tenant_id=?",
                tenant.targetNamespace(),
                tenant.canonicalTenantId())
            != null) {
      throw new IllegalStateException("Existing authored World source cannot be adopted");
    }
    var source =
        worldSources.register(
            tenant.targetNamespace(),
            request.registrationRequestId(),
            tenant.canonicalTenantId(),
            request.tenantSlug(),
            request.worldSlug(),
            request.worldDisplayName());
    var claim =
        deliveries
            .readInOwnerTransaction(source.operationId())
            .orElseThrow(
                () -> new IllegalStateException("Initial Draft World delivery claim unavailable"));
    if (!source.equals(claim.source()) || claim.acknowledgedReceipt().isPresent()) {
      throw new IllegalStateException(
          "Initial Draft requires its new exact pending delivery claim");
    }
    return claim;
  }

  private void requireFreshWrite(DevInitialDraftCreationRequest request, DevOperatorGrant grant) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
        || !Integer.valueOf(TransactionDefinition.ISOLATION_READ_COMMITTED)
            .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
        || !request.action().equals(grant.action())
        || !current(grant)) {
      throw new IllegalStateException("Current exact initial Draft owner transaction required");
    }
  }

  /**
   * Called only after the actual source, delivery and new Version/genesis inserts in this
   * transaction.
   */
  public DevInitialDraftCreationReceipt retain(
      DevInitialDraftCreationRequest request,
      DevOperatorGrant grant,
      Version version,
      DeliveryClaim claim) {
    requireFreshWrite(request, grant);
    Objects.requireNonNull(claim);
    var exactClaim =
        deliveries
            .readInOwnerTransaction(claim.source().operationId())
            .orElseThrow(
                () -> new IllegalStateException("Initial Draft delivery claim unavailable"));
    if (!claim.equals(exactClaim) || claim.acknowledgedReceipt().isPresent()) {
      throw new IllegalStateException(
          "Initial Draft delivery differs from its exact fresh owner claim");
    }
    var target = target(version);
    var receipt = actualReceipt(request, target, grant.digest(), exactClaim);
    var tenant = request.tenantReceipt();
    var original = request.tenantOriginal();
    int inserted =
        dsl.execute(
            """
            INSERT INTO game_design_dev_initial_draft_creation (
              canonical_tenant_id, canonical_version_id, version_id, target_operation_id,
              operator_operation_id, tenant_creation_request_id, tenant_account_operation_id,
              tenant_creation_operation_id, creator_account_id, tenant_creation_evidence_digest,
              account_completion_receipt_digest, request_digest, request_bytes, grant_digest,
              grant_bytes, valid_before_epoch_millis, notes, genesis_receipt_id, reviewed_base_digest,
              receipt_digest, receipt_bytes)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            tenant.canonicalTenantId(),
            target.canonicalVersionId(),
            target.gameDesignVersionRowId(),
            request.targetOperationId(),
            request.operatorOperationId(),
            tenant.creationRequestId(),
            original.accountAuthorizationOperationId(),
            tenant.operationId(),
            original.initiatingAccountId(),
            tenant.evidenceDigest(),
            request.accountTenantCreationReceiptDigest(),
            request.digest(),
            request.canonicalBytes(),
            grant.digest(),
            grant.canonicalBytes(),
            grant.validBeforeEpochMillis(),
            request.notes(),
            receipt.genesisReceiptId(),
            receipt.reviewedBaseDigest(),
            receipt.digest(),
            receipt.canonicalBytes());
    if (inserted != 1)
      throw new IllegalStateException("Initial Draft original receipt not retained");
    var source = exactClaim.source();
    if (dsl.execute(
            """
            INSERT INTO game_design_dev_initial_draft_source (
              canonical_tenant_id, initial_receipt_digest, source_operation_id, registration_request_id,
              source_evidence_digest, world_intake_request_id, world_intake_request_digest)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            tenant.canonicalTenantId(),
            receipt.digest(),
            source.operationId(),
            source.registrationRequestId(),
            source.evidenceDigest(),
            exactClaim.request().intakeRequestId(),
            WorldAuthoredSourceIntakeGrpcCodec.requestDigest(exactClaim.request()))
        != 1) {
      throw new IllegalStateException("Initial Draft source-bound receipt unavailable");
    }
    return read(request)
        .orElseThrow(() -> new IllegalStateException("Initial Draft readback unavailable"));
  }

  /** Read only the immutable original source and claim, never create or repair missing history. */
  private DeliveryClaim readSourceBinding(
      DevInitialDraftCreationRequest request, String receiptDigest) {
    var row =
        dsl.fetchOne(
            "SELECT * FROM game_design_dev_initial_draft_source WHERE canonical_tenant_id=?",
            request.tenantReceipt().canonicalTenantId());
    if (row == null
        || !receiptDigest.equals(row.get("initial_receipt_digest", String.class))
        || !request
            .registrationRequestId()
            .equals(row.get("registration_request_id", UUID.class))) {
      throw new IllegalStateException("Exact original initial Draft source binding unavailable");
    }
    UUID sourceId = row.get("source_operation_id", UUID.class);
    var actual =
        (TransactionSynchronizationManager.isActualTransactionActive()
                ? deliveries.readInOwnerTransaction(sourceId)
                : deliveries.read(sourceId))
            .orElseThrow(
                () -> new IllegalStateException("Exact original World delivery unavailable"));
    if (!actual.source().evidenceDigest().equals(row.get("source_evidence_digest", String.class))
        || !actual
            .request()
            .intakeRequestId()
            .equals(row.get("world_intake_request_id", UUID.class))
        || !WorldAuthoredSourceIntakeGrpcCodec.requestDigest(actual.request())
            .equals(row.get("world_intake_request_digest", String.class))) {
      throw new IllegalStateException("Original World delivery source binding differs");
    }
    return actual;
  }

  private DevInitialDraftCreationReceipt actualReceipt(
      DevInitialDraftCreationRequest request,
      TargetProof target,
      String grantDigest,
      DeliveryClaim claim) {
    var genesis =
        sources
            .readGenesis(target)
            .orElseThrow(
                () -> new IllegalStateException("Actual new full Draft genesis unavailable"));
    if (genesis.assetEvidence().isEmpty()
        || genesis.gameplayEvidence().isEmpty()
        || genesis.brandingEvidence().isEmpty()
        || genesis.templateConfig().isEmpty()) {
      throw new IllegalStateException("Complete actual new Draft genesis required");
    }
    var reviewed = GameDesignReviewedBaseEvidence.genesis(genesis);
    Objects.requireNonNull(claim, "Exact original World source delivery required");
    return new DevInitialDraftCreationReceipt(
        request,
        target,
        genesis.policy().receiptId(),
        reviewed.digest(),
        grantDigest,
        claim.source(),
        claim.request().intakeRequestId());
  }

  private static TargetProof target(Version version) {
    return new TargetProof(
        version.getCanonicalTenantId(),
        version.getCanonicalVersionId(),
        version.getId(),
        version.getTenantId(),
        version.getIdentitySourceGameRowId(),
        version.getIdentitySourceGameTenantKey(),
        version.getIdentitySourceProvenanceKind());
  }
}
