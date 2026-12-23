package net.firedevops.firemud.gamedesign.service.impl;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateEvidence;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.CommittedReceipt;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.IntakeRequest;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec.ReadRequest;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository.DeliveryClaim;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamedesign.v1.VersionLifecycleState;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class OrdinaryDevAuthoredSourceDeliveryTest {
  private static final String NS = "playable-dev";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private final DevInitialDraftCreationService drafts = mock(DevInitialDraftCreationService.class);
  private final GameAuthoredWorldSourceRepository sources = mock(GameAuthoredWorldSourceRepository.class);
  private final GameAuthoredWorldSourceDeliveryRepository deliveries = mock(GameAuthoredWorldSourceDeliveryRepository.class);
  private final WorldAuthoredSourceIntakeClient world = mock(WorldAuthoredSourceIntakeClient.class);
  private final WorldAuthoredVersionIdentityClient versions = mock(WorldAuthoredVersionIdentityClient.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

  @Test
  void factoryRefusesDisabledFixtureOrImplicitWorldEndpointBeforeOwnerAccess() {
    assertThrows(IllegalArgumentException.class,
        () -> OrdinaryDevAuthoredSourceDeliveryFactory.open(false, NS, null, null, null, null, null));
    assertThrows(IllegalArgumentException.class,
        () -> OrdinaryDevAuthoredSourceDeliveryFactory.open(true, "dev", null, null, null, null, null));
    assertThrows(IllegalArgumentException.class,
        () -> OrdinaryDevAuthoredSourceDeliveryFactory.open(true, NS, null, null, null, null, null));
  }

  @Test
  void refusesChangedDurableOutboxIdentityBeforeDispatch() {
    var s = scenario();
    var alteredIntake = new IntakeRequest(1, NS, UUID.randomUUID(), s.source.canonicalTenantId(),
        s.source.worldSlug(), s.source.operationId(), s.source.evidenceDigest());
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    when(sources.read(s.source.operationId(), s.source.canonicalTenantId(), s.source.worldSlug(), NS))
        .thenReturn(Optional.of(s.source));
    when(deliveries.read(s.source.operationId())).thenReturn(Optional.of(
        new DeliveryClaim(s.source, alteredIntake, Optional.empty())));
    assertThrows(IllegalStateException.class, () -> deliver(s));
    verifyNoInteractions(world, versions, transactions);
  }

  @Test
  void refusesAbsentSourceWithoutDispatch() {
    var s = scenario();
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    assertThrows(IllegalStateException.class, () -> deliver(s));
    verifyNoInteractions(deliveries, world, versions, transactions);
  }

  @Test
  void confirmsReadBeforeDurableAckThenAssociatesExactVersionAndReplaysWithoutWrite() {
    var s = scenario();
    var pending = new DeliveryClaim(s.source, s.intake, Optional.empty());
    var ack = new DeliveryClaim(s.source, s.intake, Optional.of(s.receipt));
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    when(sources.read(s.source.operationId(), s.source.canonicalTenantId(), s.source.worldSlug(), NS))
        .thenReturn(Optional.of(s.source));
    when(deliveries.read(s.source.operationId())).thenReturn(Optional.of(pending), Optional.of(ack), Optional.of(ack), Optional.of(ack));
    when(world.intake(s.intake)).thenReturn(s.receipt);
    when(world.read(new ReadRequest(s.intake, s.sourceReadId))).thenReturn(s.receipt);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(deliveries.acknowledge(pending, s.receipt)).thenReturn(ack);
    when(versions.associate(s.association)).thenReturn(s.associated);
    assertSame(s.associated, deliver(s));
    var order = org.mockito.Mockito.inOrder(world, deliveries, transactions, versions);
    order.verify(world).intake(s.intake);
    order.verify(world).read(new ReadRequest(s.intake, s.sourceReadId));
    order.verify(deliveries).acknowledge(pending, s.receipt);
    order.verify(transactions).commit(any());
    order.verify(deliveries).read(s.source.operationId());
    order.verify(versions).associate(s.association);
    assertSame(s.associated, deliver(s));
    verify(world).intake(s.intake);
    verify(deliveries).acknowledge(pending, s.receipt);
  }

  @Test
  void conflictingWorldReceiptNeverAcknowledgesOrAssociates() {
    var s = scenario();
    var pending = new DeliveryClaim(s.source, s.intake, Optional.empty());
    when(drafts.readCommitted(s.initial.request())).thenReturn(Optional.of(s.initial));
    when(sources.read(s.source.operationId(), s.source.canonicalTenantId(), s.source.worldSlug(), NS))
        .thenReturn(Optional.of(s.source));
    when(deliveries.read(s.source.operationId())).thenReturn(Optional.of(pending));
    when(world.intake(s.intake)).thenReturn(s.receipt);
    when(world.read(new ReadRequest(s.intake, s.sourceReadId))).thenReturn(receipt(s.intake));
    assertThrows(IllegalStateException.class, () -> deliver(s));
    verify(deliveries, never()).acknowledge(any(), any());
    verifyNoInteractions(versions, transactions);
  }

  private WorldAuthoredVersionIdentityEvidence.Result deliver(Scenario s) {
    return new OrdinaryDevAuthoredSourceDelivery(true, NS, drafts, sources, deliveries, world, versions, transactions)
        .deliver(s.initial.request(), s.sourceReadId, s.association.readRequestId());
  }

  private static CommittedReceipt receipt(IntakeRequest request) {
    return new CommittedReceipt(
        1, NS, request.intakeRequestId(), UUID.randomUUID(), request.canonicalTenantId(),
        request.worldSlug(), request.sourceOperationId(), request.expectedSourceEvidenceDigest(),
        WorldAuthoredSourceIntakeGrpcCodec.requestDigest(request), DIGEST);
  }

  private static Scenario scenario() {
    UUID tenant = UUID.randomUUID(), birthRequest = UUID.randomUUID(), birthOperation = UUID.randomUUID();
    UUID registration = UUID.randomUUID(), sourceOperation = UUID.randomUUID();
    var initial = new DevInitialDraftCreationRequest(
        UUID.randomUUID(), UUID.randomUUID(),
        new Binding(NS, birthRequest, UUID.randomUUID(), UUID.randomUUID(), DIGEST, DIGEST),
        new FreshTenantCreationEvidence(1, NS, birthRequest, birthOperation, DIGEST, tenant, 2L,
            "tenant-key", "NEW_GAME_ROW", GameTenantCreationDigest.evidenceDigest(NS, birthRequest,
                birthOperation, DIGEST, tenant, 2L, "tenant-key", "NEW_GAME_ROW")), DIGEST, "Initial Draft", registration, "tenant", "two-room", "Two Room");
    var target = new DraftCommitBinding.TargetProof(tenant, UUID.randomUUID(), 1L, "tenant-key",
        2L, "tenant-key", "NEW_GAME_ROW");
    String sourceRequestDigest = AuthoredWorldSourceDigest.requestDigest(NS, registration, tenant,
        "tenant", "two-room", "Two Room");
    var source = new AuthoredWorldSourceEvidence(1, NS, registration, sourceOperation,
        sourceRequestDigest, tenant, "tenant", "two-room", "Two Room", 2L, "tenant-key", "NEW_GAME_ROW",
        AuthoredWorldSourceDigest.evidenceDigest(NS, registration, sourceOperation, sourceRequestDigest,
            tenant, "tenant", "two-room", "Two Room", 2L, "tenant-key", "NEW_GAME_ROW"));
    var intake = new IntakeRequest(1, NS, UUID.randomUUID(), tenant, source.worldSlug(),
        sourceOperation, source.evidenceDigest());
    var created = new DevInitialDraftCreationReceipt(initial, target, UUID.randomUUID(), DIGEST, DIGEST, source, intake.intakeRequestId());
    var receipt = receipt(intake);
    var association = new WorldAuthoredVersionIdentityEvidence.Request(
        1, NS, tenant, source.worldSlug(), sourceOperation, source.evidenceDigest(),
        target.canonicalVersionId(), target.gameDesignVersionRowId(), UUID.randomUUID());
    var associated = new WorldAuthoredVersionIdentityEvidence.Result(
        association, UUID.randomUUID(), receipt, AuthoredWorldVersionStateEvidence.create(
            association.versionReadRequest(), source, target.canonicalVersionId(),
            VersionLifecycleState.VERSION_LIFECYCLE_STATE_DRAFT, 1L));
    return new Scenario(created, source, intake, receipt, association, associated, UUID.randomUUID());
  }

  private record Scenario(DevInitialDraftCreationReceipt initial, AuthoredWorldSourceEvidence source,
      IntakeRequest intake, CommittedReceipt receipt, WorldAuthoredVersionIdentityEvidence.Request association,
      WorldAuthoredVersionIdentityEvidence.Result associated, UUID sourceReadId) {}
}
