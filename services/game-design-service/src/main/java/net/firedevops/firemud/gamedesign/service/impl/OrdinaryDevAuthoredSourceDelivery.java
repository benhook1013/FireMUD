package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.authoring.WorldMountedAuthoringTargetClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.ReadRequest;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Delivers only an already committed genuine authored source and its original durable outbox. */
final class OrdinaryDevAuthoredSourceDelivery {
  private static final String NAMESPACE = DevOperatorAction.NAMESPACE;
  private final DevInitialDraftCreationService drafts;
  private final GameAuthoredWorldSourceRepository sources;
  private final GameAuthoredWorldSourceDeliveryRepository deliveries;
  private final WorldAuthoredSourceIntakeClient worldSource;
  private final WorldAuthoredVersionIdentityClient worldVersion;
  private final WorldMountedAuthoringTargetClient worldMount;
  private final TransactionTemplate write;

  OrdinaryDevAuthoredSourceDelivery(
      boolean enabled,
      String namespace,
      DevInitialDraftCreationService drafts,
      GameAuthoredWorldSourceRepository sources,
      GameAuthoredWorldSourceDeliveryRepository deliveries,
      WorldAuthoredSourceIntakeClient worldSource,
      WorldAuthoredVersionIdentityClient worldVersion,
      WorldMountedAuthoringTargetClient worldMount,
      PlatformTransactionManager transactions) {
    if (!enabled || !NAMESPACE.equals(namespace)) {
      throw new IllegalArgumentException("Explicit ordinary playable-dev source delivery required");
    }
    this.drafts = Objects.requireNonNull(drafts);
    this.sources = Objects.requireNonNull(sources);
    this.deliveries = Objects.requireNonNull(deliveries);
    this.worldSource = Objects.requireNonNull(worldSource);
    this.worldVersion = Objects.requireNonNull(worldVersion);
    this.worldMount = Objects.requireNonNull(worldMount);
    write = new TransactionTemplate(Objects.requireNonNull(transactions));
    write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    write.setTimeout(15);
  }

  /**
   * No source registration, owner identity allocation or grant interpretation occurs here. A lost
   * acknowledgement is recovered with the original immutable intake request, then independently
   * confirmed by World before ACK. All network calls are outside SQL.
   */
  WorldAuthoredVersionIdentityEvidence.Result deliver(
      DevInitialDraftCreationRequest original, UUID sourceReadId, UUID versionReadId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Independent authored source delivery required");
    }
    var initial =
        drafts
            .readCommitted(Objects.requireNonNull(original))
            .orElseThrow(() -> new IllegalStateException("Committed initial Draft unavailable"));
    if (!original.equals(initial.request())
        || initial.source() == null
        || initial.worldIntakeRequestId() == null) {
      throw new IllegalStateException("Initial Draft receipt differs from original request");
    }
    var target = initial.target();
    var retainedSource = initial.source();
    var source =
        sources
            .read(
                retainedSource.operationId(),
                target.canonicalTenantId(),
                retainedSource.worldSlug(),
                NAMESPACE)
            .orElseThrow(() -> new IllegalStateException("Committed authored source unavailable"));
    if (!NAMESPACE.equals(source.targetNamespace())
        || !retainedSource.equals(source)
        || !original.registrationRequestId().equals(source.registrationRequestId())
        || !original.tenantSlug().equals(source.tenantSlug())
        || !original.worldSlug().equals(source.worldSlug())
        || !original.worldDisplayName().equals(source.worldDisplayName())
        || !target.canonicalTenantId().equals(source.canonicalTenantId())
        || target.sourceGameRowId() != source.sourceGameRowId()
        || !target.sourceGameTenantKey().equals(source.sourceGameTenantKey())
        || !"NEW_GAME_ROW".equals(source.provenanceKind())
        || !target.sourceProvenanceKind().equals(source.provenanceKind())) {
      throw new IllegalStateException("Authored source differs from exact genuine Draft owner");
    }
    var claim =
        deliveries
            .read(source.operationId())
            .orElseThrow(() -> new IllegalStateException("Committed source delivery unavailable"));
    if (!source.equals(claim.source())
        || !initial.worldIntakeRequestId().equals(claim.request().intakeRequestId())) {
      throw new IllegalStateException(
          "Authored source delivery differs from original owner source");
    }
    if (Objects.equals(sourceReadId, versionReadId)
        || Objects.equals(sourceReadId, source.operationId())
        || Objects.equals(sourceReadId, source.registrationRequestId())
        || Objects.equals(versionReadId, claim.request().intakeRequestId())
        || Objects.equals(versionReadId, source.operationId())
        || Objects.equals(versionReadId, source.registrationRequestId())) {
      throw new IllegalArgumentException("Distinct owner read correlations required");
    }
    var read = new ReadRequest(claim.request(), sourceReadId);
    var association =
        new WorldAuthoredVersionIdentityEvidence.Request(
            1,
            NAMESPACE,
            target.canonicalTenantId(),
            source.worldSlug(),
            source.operationId(),
            source.evidenceDigest(),
            target.canonicalVersionId(),
            target.gameDesignVersionRowId(),
            versionReadId);
    // Authenticate the complete configured World target before any source or ACK effect.
    worldMount.verify(
        original.predecessorVersionId() == null ? initial : drafts.installedDraft(original));
    // First authenticate the exact source scope at its real target. A lost reply may
    // already have committed; recover its original receipt instead of redispatching.
    var priorAck = claim.acknowledgedReceipt();
    net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.CommittedReceipt
        confirmed;
    try {
      confirmed = worldSource.read(read);
    } catch (StatusRuntimeException absent) {
      if (absent.getStatus().getCode() != Status.Code.NOT_FOUND || priorAck.isPresent())
        throw absent;
      var dispatched = worldSource.intake(claim.request());
      confirmed = worldSource.read(read);
      if (!dispatched.equals(confirmed)) {
        throw new IllegalStateException("World source confirmation differs from original intake");
      }
    }
    // Recheck the full immutable owner binding before retaining the acknowledgement.
    WorldAuthoredSourceIntakeGrpcCodec.toIntakeResponse(claim.request(), confirmed);
    var expected = priorAck.orElse(confirmed);
    if (!expected.equals(confirmed)) {
      throw new IllegalStateException("World source confirmation differs from original intake");
    }
    if (claim.acknowledgedReceipt().isEmpty()) {
      var exactConfirmed = confirmed;
      Objects.requireNonNull(
          write.execute(ignored -> deliveries.acknowledge(claim, exactConfirmed)));
    }
    var acknowledged =
        deliveries
            .read(source.operationId())
            .orElseThrow(() -> new IllegalStateException("Committed source delivery unavailable"));
    if (!claim.request().equals(acknowledged.request())
        || !source.equals(acknowledged.source())
        || !confirmed.equals(acknowledged.acknowledgedReceipt().orElseThrow())) {
      throw new IllegalStateException(
          "Committed source ACK differs from exact World owner receipt");
    }
    var result = worldVersion.associate(association);
    if (!association.equals(result.request())
        || !confirmed.equals(result.sourceIntakeReceipt())
        || !source.equals(result.versionStateEvidence().sourceEvidence())) {
      throw new IllegalStateException("World Version identity differs from acknowledged source");
    }
    return result;
  }
}
